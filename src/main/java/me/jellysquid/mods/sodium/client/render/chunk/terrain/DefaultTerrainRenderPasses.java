package me.jellysquid.mods.sodium.client.render.chunk.terrain;

import net.minecraft.util.BlockRenderLayer;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class DefaultTerrainRenderPasses {
    public static final TerrainRenderPass SOLID = new TerrainRenderPass(BlockRenderLayer.SOLID, false, false);
    public static final TerrainRenderPass CUTOUT = new TerrainRenderPass(BlockRenderLayer.CUTOUT_MIPPED, false, true);
    public static final TerrainRenderPass TRANSLUCENT = new TerrainRenderPass(BlockRenderLayer.TRANSLUCENT, true, false);

    /**
     * The mod-added {@code BLOOM} render layer, or null when nothing added it.
     *
     * <p>GregTech appends this constant to {@link BlockRenderLayer} and draws its machine/coil emissive overlays into
     * it. Historically it also ran its own bloom post-processing over that layer, which fights a deferred pipeline for
     * the render target; once GregTech detects Yumelium it hands us the layer and skips its own post-processing, so the
     * glow becomes the shader pack's job — see {@code reference/gregtech-compat-analysis.md} (fix B).
     */
    @Nullable
    public static final BlockRenderLayer BLOOM_LAYER = findLayer("BLOOM");

    /** Pass for {@link #BLOOM_LAYER}, or null when that layer does not exist. */
    @Nullable
    public static final TerrainRenderPass BLOOM =
            BLOOM_LAYER == null ? null : new TerrainRenderPass(BLOOM_LAYER, false, true);

    public static final TerrainRenderPass[] ALL;

    @ApiStatus.Experimental
    public static final Map<BlockRenderLayer, List<TerrainRenderPass>> RENDER_PASS_MAPPINGS;

    static {
        List<TerrainRenderPass> all = new ArrayList<>(List.of(SOLID, CUTOUT, TRANSLUCENT));
        List<TerrainRenderPass> solidPasses = new ArrayList<>(List.of(SOLID, CUTOUT));

        Map<BlockRenderLayer, List<TerrainRenderPass>> mappings = new LinkedHashMap<>();

        if (BLOOM != null) {
            all.add(BLOOM);
            // Who draws this pass depends on the mode, so it is NOT folded into the solid list here:
            //  - shaders OFF: GregTech drives the layer itself, calling renderBlockLayer(BLOOM) inside its own bloom
            //    framebuffer. It must get the pass here, or its bloom post-processing has nothing to work with.
            //  - shaders ON: GregTech's bloom bypass early-returns and never calls renderBlockLayer(BLOOM) at all, so
            //    SodiumWorldRenderer#drawChunkLayer appends this pass to the solid layer instead.
            // Folding it into both would draw the same geometry twice.
            mappings.put(BLOOM_LAYER, List.of(BLOOM));
        }

        mappings.put(BlockRenderLayer.SOLID, List.copyOf(solidPasses));
        mappings.put(BlockRenderLayer.TRANSLUCENT, List.of(TRANSLUCENT));

        ALL = all.toArray(new TerrainRenderPass[0]);
        RENDER_PASS_MAPPINGS = Map.copyOf(mappings);

        if (BLOOM != null) {
            me.jellysquid.mods.sodium.client.SodiumClientMod.logger()
                    .info("Mod-added BLOOM render layer detected — emissive overlay pass enabled");
        }

        if (!RENDER_PASS_MAPPINGS.values().stream().flatMap(Collection::stream).collect(Collectors.toSet())
                .containsAll(Arrays.asList(ALL))) {
            throw new IllegalStateException("Render pass mappings are not complete");
        }
    }

    /**
     * @return the {@link BlockRenderLayer} constant with this name, or null if no mod added one. Looked up by name
     *         because the constant does not exist at compile time — mods append it to the enum at runtime.
     */
    @Nullable
    private static BlockRenderLayer findLayer(String name) {
        for (BlockRenderLayer layer : BlockRenderLayer.values()) {
            if (layer.name().equals(name)) {
                return layer;
            }
        }
        return null;
    }
}
