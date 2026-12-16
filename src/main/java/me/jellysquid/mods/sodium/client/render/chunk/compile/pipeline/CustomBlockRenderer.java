package me.jellysquid.mods.sodium.client.render.chunk.compile.pipeline;

import me.jellysquid.mods.sodium.client.SodiumClientMod;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers;
import me.jellysquid.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.DefaultMaterials;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.Material;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import me.jellysquid.mods.sodium.client.world.WorldSlice;
import net.caffeinemc.mods.sodium.api.util.NormI8;

import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.client.ForgeHooksClient;

import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Meshes blocks whose {@link EnumBlockRenderType} is a mod-added one — blocks that draw imperatively into a vanilla
 * {@code BufferBuilder} instead of publishing {@code BakedQuad}s.
 *
 * <p>The motivating case is CodeChickenLib: {@code BlockRenderingRegistry.createRenderType} adds a render type, and
 * {@code CCBlockRendererDispatcher} (which replaces Minecraft's {@code BlockRendererDispatcher}) routes that type to an
 * {@code ICCBlockRenderer}. GregTech registers every machine, hatch and pipe that way, so without this path they mesh
 * to nothing and the blocks are invisible. See {@code reference/gregtech-compat-analysis.md} (fix C).
 *
 * <p>We deliberately go through the <em>vanilla</em> {@code BlockRendererDispatcher#renderBlock} signature rather than
 * touching CodeChickenLib directly: the dispatcher is already replaced by whatever mod hooked it, so this needs no
 * compile-time dependency, no reflection, and works for any mod using the same technique.
 *
 * <p>One instance per chunk-build worker thread — the scratch {@code BufferBuilder} is not shared. That is safe on the
 * callee side too: {@code CCRenderState.instance()} is backed by a {@code ThreadLocal}.
 */
public class CustomBlockRenderer {

    /**
     * Vanilla's four layers, in the order vanilla chunk rebuilds visit them, plus the mod-added BLOOM layer when a pass
     * backs it. Built explicitly rather than from {@code BlockRenderLayer.values()}: a mod can append a layer we have
     * no pass for, and {@code DefaultMaterials.forRenderLayer} would throw on it.
     */
    private static final BlockRenderLayer[] LAYERS = buildLayers();

    private static BlockRenderLayer[] buildLayers() {
        List<BlockRenderLayer> layers = new ArrayList<>(List.of(
                BlockRenderLayer.SOLID,
                BlockRenderLayer.CUTOUT_MIPPED,
                BlockRenderLayer.CUTOUT,
                BlockRenderLayer.TRANSLUCENT));

        // The mod-added BLOOM layer carries GregTech's emissive machine overlay. Included only when a render pass
        // actually backs it, so an unmapped mod layer can never reach DefaultMaterials.forRenderLayer.
        BlockRenderLayer bloom = DefaultTerrainRenderPasses.BLOOM_LAYER;
        if (bloom != null && DefaultMaterials.isMapped(bloom)) {
            layers.add(bloom);
        }
        return layers.toArray(new BlockRenderLayer[0]);
    }

    /** {@code DefaultVertexFormats.BLOCK}: POSITION_3F, COLOR_4UB, TEX_2F, TEX_2S(lightmap). */
    private static final int STRIDE = 28;
    private static final int OFF_POS = 0;
    private static final int OFF_COLOR = 12;
    private static final int OFF_UV = 16;
    private static final int OFF_LIGHT = 24;

    /** Blocks whose custom renderer threw; reported once each so a broken mod does not spam every rebuild. */
    private static final Set<String> FAILED = ConcurrentHashMap.newKeySet();

    /**
     * Set while a custom renderer is drawing into {@link #scratch}. CodeChickenLib's {@code LightMatrix} consults this
     * (see {@code mixin.ccl.MixinLightMatrix}) so the vertex colour it produces follows the same convention as the rest
     * of our terrain; nothing else about CCL rendering is affected.
     */
    private static final ThreadLocal<Boolean> CAPTURING = new ThreadLocal<>();

    public static boolean isCapturing() {
        return CAPTURING.get() != null;
    }

    private final BufferBuilder scratch = new BufferBuilder(0x4000);
    private final ChunkVertexEncoder.Vertex[] quad = ChunkVertexEncoder.Vertex.uninitializedQuad();

    /**
     * @return true if this render type is neither vanilla's nor something we already handle elsewhere. INVISIBLE and
     *         ENTITYBLOCK_ANIMATED are excluded deliberately: the former draws nothing, the latter is drawn by a TESR
     *         which the meshing task registers separately. LIQUID belongs to {@link FluidRenderer}, MODEL to
     *         {@link BlockRenderer}.
     */
    public static boolean handles(EnumBlockRenderType type) {
        return type != EnumBlockRenderType.MODEL
                && type != EnumBlockRenderType.INVISIBLE
                && type != EnumBlockRenderType.LIQUID
                && type != EnumBlockRenderType.ENTITYBLOCK_ANIMATED;
    }

    /**
     * Draws {@code state} through the (mod-replaced) block renderer dispatcher once per render layer it claims, and
     * appends the resulting geometry to the section mesh.
     *
     * @param originX section origin in world space; the scratch buffer is translated by its negation so the custom
     *                renderer's absolute world coordinates come out section-local, exactly as vanilla's chunk rebuild
     *                arranges it.
     */
    public void render(BlockRendererDispatcher dispatcher, WorldSlice slice, IBlockState state, BlockPos pos,
                       int originX, int originY, int originZ, ChunkBuildBuffers buffers) {
        for (BlockRenderLayer layer : LAYERS) {
            if (!canRenderInLayer(state, layer)) {
                continue;
            }

            int vertexCount = draw(dispatcher, slice, state, pos, originX, originY, originZ, layer);

            if (vertexCount >= 4) {
                emit(buffers, layer, vertexCount, state);
            }

            this.scratch.reset();
        }

        // The meshing task sets the layer per block for the MODEL path; leave the thread-local as we found it.
        ForgeHooksClient.setRenderLayer(null);
    }

    /** @return the number of vertices the custom renderer produced, or 0 if it drew nothing or failed. */
    private int draw(BlockRendererDispatcher dispatcher, WorldSlice slice, IBlockState state, BlockPos pos,
                     int originX, int originY, int originZ, BlockRenderLayer layer) {
        ForgeHooksClient.setRenderLayer(layer);

        this.scratch.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
        this.scratch.setTranslation(-originX, -originY, -originZ);

        boolean drew;
        CAPTURING.set(Boolean.TRUE);
        try {
            drew = dispatcher.renderBlock(state, pos, slice, this.scratch);
        } catch (Throwable t) {
            // A custom renderer that throws must not take the whole chunk build with it — the rest of the section is
            // still worth showing. Report the offending block once.
            if (FAILED.add(String.valueOf(state))) {
                SodiumClientMod.logger().error("Custom block renderer failed for " + state
                        + " at " + pos + " (layer " + layer + ") — block will not be rendered", t);
            }
            drew = false;
        } finally {
            CAPTURING.remove();
        }

        this.scratch.setTranslation(0.0D, 0.0D, 0.0D);
        this.scratch.finishDrawing();

        return drew ? this.scratch.getVertexCount() : 0;
    }

    /** Converts the vanilla-format vertices sitting in the scratch buffer into our chunk vertex format. */
    private void emit(ChunkBuildBuffers buffers, BlockRenderLayer layer, int vertexCount, IBlockState state) {
        Material material = DefaultMaterials.forRenderLayer(layer);
        ChunkModelBuilder builder = buffers.get(material);

        // Custom renderers emit arbitrary geometry, so no quad is claimed for a specific cube face. UNASSIGNED keeps it
        // out of Sodium's per-face visibility culling — always correct, just not the cheapest.
        var vertexBuffer = builder.getVertexBuffer(ModelQuadFacing.UNASSIGNED);

        // No builder.addSprite() call: the raw vertex data carries UVs but not the TextureAtlasSprite they came from,
        // so we cannot register these blocks' sprites for animation ticking. Animated machine textures will sit on
        // their first frame until we recover the sprite from the UV bounds.


        ByteBuffer data = this.scratch.getByteBuffer();
        // BufferBuilder allocates through GLAllocation (native order); the COLOR_4UB bytes then read back as a
        // little-endian int in exactly ColorABGR's layout, which is what the chunk vertex encoder stores verbatim.
        ByteOrder order = data.order();
        data.order(ByteOrder.LITTLE_ENDIAN);

        // The pack identifies blocks by mc_Entity.x. Use the shared classifier rather than the raw table lookup: it
        // carries the fallbacks (notably the pack's generic-solid id for unmapped opaque blocks), without which every
        // GregTech machine would reach the pack as id 0 — which it reads as air, not as a solid material.
        int bid = BlockRenderer.blockId(state);

        try {
            for (int base = 0; base + 4 <= vertexCount; base += 4) {
                for (int i = 0; i < 4; i++) {
                    int at = (base + i) * STRIDE;
                    ChunkVertexEncoder.Vertex out = this.quad[i];

                    out.x = data.getFloat(at + OFF_POS);
                    out.y = data.getFloat(at + OFF_POS + 4);
                    out.z = data.getFloat(at + OFF_POS + 8);

                    out.color = data.getInt(at + OFF_COLOR);

                    out.u = data.getFloat(at + OFF_UV);
                    out.v = data.getFloat(at + OFF_UV + 4);

                    out.light = data.getInt(at + OFF_LIGHT);

                    out.blockId = bid;
                }

                // The vanilla BLOCK format carries no normal, so derive the geometric one from the quad plane the same
                // way BlockRenderer does for baked quads (diagonals cross product). Leaving it at zero makes the pack
                // compute NdotL against a null normal, which renders the whole block pure black.
                int packedNormal = calculateNormal(this.quad);

                // mc_midTexCoord — the quad's centre UV, identical on all four vertices.
                float midU = 0.25f * (this.quad[0].u + this.quad[1].u + this.quad[2].u + this.quad[3].u);
                float midV = 0.25f * (this.quad[0].v + this.quad[1].v + this.quad[2].v + this.quad[3].v);

                int packedTangent = calculateTangent(this.quad, packedNormal);

                for (int i = 0; i < 4; i++) {
                    ChunkVertexEncoder.Vertex out = this.quad[i];
                    out.normal = packedNormal;
                    out.midU = midU;
                    out.midV = midV;
                    out.tangent = packedTangent;

                    // at_midBlock: offset from this vertex to its block centre, x64 as signed bytes. Positions here are
                    // section-local, so the block centre is floor(coord) + 0.5.
                    out.midBlock = packMidBlock(out.x, out.y, out.z);
                }

                vertexBuffer.push(this.quad, material);
            }
        } finally {
            data.order(order);
        }
    }

    /** Geometric quad normal from the two diagonals, packed NormI8 — the raw-vertex twin of {@code ModelQuadUtil#calculateNormal}. */
    private static int calculateNormal(ChunkVertexEncoder.Vertex[] q) {
        float dx0 = q[2].x - q[0].x, dy0 = q[2].y - q[0].y, dz0 = q[2].z - q[0].z;
        float dx1 = q[3].x - q[1].x, dy1 = q[3].y - q[1].y, dz1 = q[3].z - q[1].z;

        float nx = dy0 * dz1 - dz0 * dy1;
        float ny = dz0 * dx1 - dx0 * dz1;
        float nz = dx0 * dy1 - dy0 * dx1;

        float l = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (l != 0.0f) {
            nx /= l;
            ny /= l;
            nz /= l;
        }
        return NormI8.pack(nx, ny, nz);
    }

    /** UV-aligned tangent (+ handedness in W) for the pack's TBN basis; falls back to a normal-derived axis on degenerate UVs. */
    private static int calculateTangent(ChunkVertexEncoder.Vertex[] q, int packedNormal) {
        float e1x = q[1].x - q[0].x, e1y = q[1].y - q[0].y, e1z = q[1].z - q[0].z;
        float e2x = q[2].x - q[0].x, e2y = q[2].y - q[0].y, e2z = q[2].z - q[0].z;

        float du1 = q[1].u - q[0].u, dv1 = q[1].v - q[0].v;
        float du2 = q[2].u - q[0].u, dv2 = q[2].v - q[0].v;

        float det = du1 * dv2 - du2 * dv1;
        float tx, ty, tz;

        if (Math.abs(det) < 1.0e-12f) {
            // Degenerate UVs: any axis orthogonal to the normal will do.
            float nx = NormI8.unpackX(packedNormal), ny = NormI8.unpackY(packedNormal);
            if (Math.abs(ny) > 0.9f) {
                tx = 1.0f; ty = 0.0f; tz = 0.0f;
            } else {
                tx = -ny; ty = nx; tz = 0.0f;
            }
        } else {
            float r = 1.0f / det;
            tx = (dv2 * e1x - dv1 * e2x) * r;
            ty = (dv2 * e1y - dv1 * e2y) * r;
            tz = (dv2 * e1z - dv1 * e2z) * r;
        }

        float l = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (l != 0.0f) {
            tx /= l; ty /= l; tz /= l;
        }

        int w = det < 0.0f ? -127 : 127;
        return (packByte(tx) & 0xFF) | ((packByte(ty) & 0xFF) << 8) | ((packByte(tz) & 0xFF) << 16) | ((w & 0xFF) << 24);
    }

    private static int packMidBlock(float x, float y, float z) {
        int mbx = clampByte(Math.round(((float) Math.floor(x) + 0.5f - x) * 64.0f));
        int mby = clampByte(Math.round(((float) Math.floor(y) + 0.5f - y) * 64.0f));
        int mbz = clampByte(Math.round(((float) Math.floor(z) + 0.5f - z) * 64.0f));
        return (mbx & 0xFF) | ((mby & 0xFF) << 8) | ((mbz & 0xFF) << 16);
    }

    private static int packByte(float v) {
        return clampByte(Math.round(v * 127.0f));
    }

    private static int clampByte(int v) {
        return v < -127 ? -127 : Math.min(v, 127);
    }

    private static boolean canRenderInLayer(IBlockState state, BlockRenderLayer layer) {
        try {
            return state.getBlock().canRenderInLayer(state, layer);
        } catch (Throwable t) {
            return layer == BlockRenderLayer.SOLID;
        }
    }
}
