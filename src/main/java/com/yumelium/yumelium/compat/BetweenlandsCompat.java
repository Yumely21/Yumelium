package com.yumelium.yumelium.compat;

import com.yumelium.yumelium.YumeliumMod;
import com.yumelium.yumelium.shaders.pipeline.IrisPipeline;
import me.jellysquid.mods.sodium.client.SodiumClientMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The Betweenlands compat — yield its shader system to ours, dynamically.
 *
 * <p>In its dimension the mod runs an FBO post-processing chain (WorldShader: geometry buffer, god rays, ground
 * fog, own tonemapper) that blits over the frame — on top of our composite output, which reads as "shaders turned
 * off" the moment you enter. Every entry point funnels through {@code ShaderHelper.canUseShaders()}, which
 * re-reads {@code BetweenlandsConfig.RENDERING.useShader} on every call (verified in 3.9.6 bytecode) — so keeping
 * that field {@code false} while OUR pipeline is enabled switches the mod to its supported non-shader fallback,
 * and restoring the user's own value when our shaders go off (K) brings The Betweenlands' effects back
 * automatically.</p>
 *
 * <p>WHY REFLECTION, NOT A MIXIN (2026-07-28): a {@code @Pseudo} mixin on ShaderHelper crashed the game — our
 * mixin configs are processed at coremod time, BEFORE mod jars are on the classpath, and Cleanroom Foundation's
 * ActualClassLoader negative-caches the failed target probe, so BTL's later legitimate load of ShaderHelper threw
 * ClassNotFoundException from the cache. Early mixin configs must never target other MODS' classes on Foundation.
 * This ticker re-asserts the field each client tick instead, which also survives BTL's own config re-syncs.</p>
 *
 * <p>Registered from ClientProxy only when the mod is loaded; the reflection handles resolve once and the
 * per-tick cost is a boolean field read.</p>
 */
public final class BetweenlandsCompat {
    private Object rendering;      // BetweenlandsConfig.RENDERING instance
    private Field useShader;       // Rendering.useShader
    private boolean broken;        // a future BTL fork changed the layout — stand down permanently
    private Boolean savedUseShader; // the user's own value while we force false; null = not forcing

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || this.broken) {
            return;
        }
        try {
            if (this.useShader == null && !resolve()) {
                return;
            }
            boolean current = this.useShader.getBoolean(this.rendering);
            if (IrisPipeline.instance().isEnabled()) {
                if (current) { // re-asserted every tick, so BTL's own config re-sync can't undo the yield
                    this.savedUseShader = true;
                    this.useShader.setBoolean(this.rendering, false);
                    resetBlShaderChain(); // free the now-dormant chain's FBOs (VRAM + no half-state to resume into)
                    YumeliumMod.LOGGER.info("[compat] Betweenlands WorldShader yielded (Yumelium shaders ON)");
                }
            } else if (this.savedUseShader != null) {
                this.useShader.setBoolean(this.rendering, this.savedUseShader);
                this.savedUseShader = null;
                // THE IMPORTANT reset: re-engaging the mod's post chain mid-session on its STALE framebuffers
                // composited a faint frozen copy of the last shaders-ON frame over the whole screen in its dimension
                // (user-verified 2026-08-05: BL-only, screen-fixed, cured by a window resize = a buffer recreation).
                // Deleting here makes the chain lazily rebuild from scratch on the next frame it runs.
                resetBlShaderChain();
                YumeliumMod.LOGGER.info("[compat] Betweenlands WorldShader restored (Yumelium shaders OFF)");
            }
        } catch (Throwable t) {
            this.broken = true;
            YumeliumMod.LOGGER.warn("[compat] Betweenlands shader yield disabled", t);
        }
    }

    /**
     * Hands BL's config field back to its owner for the duration of a config SAVE.
     *
     * <p>{@code BetweenlandsConfig} is a Forge <b>annotation</b> config: the field IS the persisted value. When any
     * config GUI closes, Forge posts this event and BL's {@code ConfigHelper} answers it with
     * {@code ConfigManager.sync(...)}, which — for a property the user did NOT edit — copies FIELD → FILE and saves.
     * Our forced {@code false} would therefore be written into the user's {@code config/thebetweenlands/config.cfg}
     * and persist for good: after that, K would never restore BL's WorldShader, the heat-haze port would stand down
     * at its {@code savedUseShader == null} gate, and uninstalling Yumelium would leave BL's shaders silently off.
     * The trigger is ordinary — Mods → The Betweenlands → Config → Done, from the main menu Forge auto-generates.</p>
     *
     * <p>HIGHEST priority so the field is honest before BL's own handler syncs. Nulling {@code savedUseShader} makes
     * the next client tick re-read the field and force again, which also settles the other direction correctly: if
     * the user DID edit the shader option in that GUI, {@code prop.hasChanged()} makes Forge take FILE → FIELD, so
     * their new choice wins and we record THAT as their preference instead of writing our stale one back.</p>
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onConfigChanged(net.minecraftforge.fml.client.event.ConfigChangedEvent.OnConfigChangedEvent event) {
        if (this.broken || this.savedUseShader == null || !"thebetweenlands".equals(event.getModID())) {
            return;
        }
        try {
            this.useShader.setBoolean(this.rendering, this.savedUseShader);
            this.savedUseShader = null; // next tick re-forces from whatever the save settled on
        } catch (Throwable t) {
            this.broken = true;
            YumeliumMod.LOGGER.warn("[compat] Betweenlands shader yield disabled (config-save handback failed)", t);
        }
    }

    private boolean resolve() throws Exception {
        Class<?> cfg = Class.forName("thebetweenlands.common.config.BetweenlandsConfig");
        Object renderingInstance = cfg.getField("RENDERING").get(null);
        if (renderingInstance == null) {
            return false; // config not populated yet — try again next tick
        }
        this.useShader = renderingInstance.getClass().getField("useShader");
        this.rendering = renderingInstance;
        return true;
    }

    // --- WorldShader-chain reset (the toggle-OFF afterimage fix) ----------------------------------------------------

    private java.lang.reflect.Method deleteShaders; // ShaderHelper.INSTANCE.deleteShaders()
    private Object shaderHelper;
    private boolean resetBroken; // reflection failed once — stand down permanently (the main yield keeps working)

    /**
     * Forces The Betweenlands to rebuild its WorldShader post chain from scratch, via the mod's OWN reset —
     * {@code ShaderHelper.deleteShaders()} is its IResourceManagerReloadListener cleanup, so it is designed to be
     * called at any time and the chain lazily re-initializes on the next frame {@code canUseShaders()} holds.
     * Runs on the client tick thread (GL context current — the same thread resource reloads use).
     */
    private void resetBlShaderChain() {
        if (this.resetBroken) {
            return;
        }
        try {
            if (this.deleteShaders == null) {
                Class<?> helper = Class.forName("thebetweenlands.client.render.shader.ShaderHelper");
                this.shaderHelper = helper.getField("INSTANCE").get(null);
                this.deleteShaders = helper.getMethod("deleteShaders");
            }
            this.deleteShaders.invoke(this.shaderHelper);
        } catch (Throwable t) {
            this.resetBroken = true;
            YumeliumMod.LOGGER.warn("[compat] Betweenlands shader-chain reset unavailable (a stale-frame ghost may"
                    + " appear when toggling Yumelium shaders off inside its dimension)", t);
        }
    }

    // --- Gas heat-haze port (task #16, 2026-08-06) ------------------------------------------------------------------

    /** Kill switch for the heat-haze reimplementation (the GUI toggle is {@code yumelium_plus.bl_heat_haze}). */
    public static final boolean BL_HEAT_HAZE_PORT = true;

    private boolean hazeBroken;      // reflection failed once — stand down permanently (everything else keeps working)
    private Object hazeBatch;        // DefaultParticleBatches.GAS_CLOUDS_HEAT_HAZE (public static final)
    private Object hazeRenderer;     // BatchedParticleRenderer.INSTANCE (public static final)
    private Method hazeIsEmpty;      // ParticleBatch.isEmpty()
    private Method hazeRenderBatch;  // BatchedParticleRenderer.renderBatch(ParticleBatch, Entity, float)
    private final ResourceLocation gasCloudTexture =
            new ResourceLocation("thebetweenlands", "textures/particle/gas_cloud.png");

    /**
     * Re-renders The Betweenlands' gas heat-haze DISTORTION while OUR pipeline is on. BL's own effect lives in its
     * WorldShader post chain — exactly what the yield above keeps off — so with Yumelium shaders the visible textured
     * gas still rendered but the shimmer vanished. Bytecode ground truth (3.9.6): every spawner adds its gas particles
     * to {@code GAS_CLOUDS_HEAT_HAZE} UNCONDITIONALLY (no shader check — the decay pit's TileEntityDecayPitControl,
     * EntityGasCloud, Splodeshroom, Sludge Menace...), the batch keeps ticking via BatchedParticleRenderer.update(),
     * and only the DRAW sat inside the {@code isWorldShaderActive()} branch of WorldRenderHandler. So this hook draws
     * that same batch, at the same event (LOWEST = after BL's own WorldRenderHandler), into the pipeline's private
     * mask FBO — the batch object manages its whole GL bracket itself (blend, alpha test, lightmap-format quads, and
     * its depth-stamp second pass, which lands in the mask's PRIVATE scene-depth copy). IrisPipeline#runBlHazeWarp
     * then applies BL's world.fsh warp to the finished frame. The two HEAT_HAZE_*_ATLAS batches (dungeon beam
     * shimmer) are deliberately NOT drawn: their SHADER_FILTER rejects adds while BL's shader is off, so they are
     * empty — reproducing them would mean faking {@code isWorldShaderActive}, which re-engages the whole chain.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        if (!BL_HEAT_HAZE_PORT || this.hazeBroken || this.broken) {
            return;
        }
        if (!SodiumClientMod.options().yumeliumPlus.blHeatHaze) {
            return;
        }
        IrisPipeline pipeline = IrisPipeline.instance();
        if (!pipeline.isEnabled() || this.savedUseShader == null) {
            // isEnabled false → BL's own restored chain draws the haze natively; never double-render.
            // savedUseShader == null → either the user disabled BL shaders THEMSELVES (BL then never draws this
            // effect in any mode — parity: neither do we) or the per-tick yield hasn't engaged yet this session
            // (≤1 tick after enabling, when BL's own earlier handler could still draw natively — skip = no double).
            return;
        }
        try {
            if (this.hazeRenderBatch == null && !resolveHaze()) {
                return;
            }
            if ((Boolean) this.hazeIsEmpty.invoke(this.hazeBatch)) {
                return; // no gas anywhere (the common case, any dimension) — zero GL work
            }
            Minecraft mc = Minecraft.getMinecraft();
            Entity view = mc.getRenderViewEntity();
            if (view == null || !pipeline.blHazeMaskBegin()) {
                return;
            }
            boolean drew = false;
            try {
                // Alpha takes GL_MAX while the mask draws (user request 2026-08-06, multi-cloud strength): the
                // batch's own alpha factors (ONE, ZERO) make the mask "last quad wins", so a weak sprite-EDGE texel
                // drawn last DILUTES a stronger cloud under it — with MAX each pixel keeps its strongest visible
                // gas instead. Single clouds unchanged (MAX of one value), RGB blending unchanged (separate), and
                // GL_MIN/GL_MAX ignore blend factors per spec, so the batch's factor calls stay inert on alpha.
                // Safe to set OUTSIDE the batch bracket: renderBatchType only ever touches the blend FUNC, never
                // the EQUATION, and GlStateManager has no equation cache to desync. Restored in the finally.
                org.lwjgl.opengl.GL20C.glBlendEquationSeparate(
                        org.lwjgl.opengl.GL14C.GL_FUNC_ADD, org.lwjgl.opengl.GL14C.GL_MAX);
                // The batch's own texture is null = "use bound" — BL's WorldRenderHandler binds gas_cloud.png here too.
                GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
                mc.getTextureManager().bindTexture(this.gasCloudTexture);
                int stackDepth = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_MODELVIEW_STACK_DEPTH);
                try {
                    this.hazeRenderBatch.invoke(this.hazeRenderer, this.hazeBatch, view, event.getPartialTicks());
                    drew = true;
                } catch (Throwable inner) {
                    // BL's renderBatchType has NO exception table: a throw mid-loop leaves the SHARED Tessellator
                    // mid-build, the modelview pushed, blend on, alphaFunc 0.004 — and in the depth-stamp window,
                    // colorMask all-false. Swallowing that (the outer latch) without unwinding is exactly the
                    // 34ea52c "Already building!" corruption family: the next shared-Tessellator begin() (hand pass,
                    // or our own drawFullscreenQuad — whose catch would then disable the whole pipeline) crashes at
                    // an unrelated site. Reproduce the bracket's own restores before latching. All through
                    // GlStateManager (BL set the leaked values through it too — caches stay coherent); the drain's
                    // finishDrawing throws when NOT mid-build, which is fine on this failure-only path.
                    try {
                        Tessellator.getInstance().getBuffer().finishDrawing();
                    } catch (Throwable ignored) {
                    }
                    while (org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_MODELVIEW_STACK_DEPTH) > stackDepth) {
                        GlStateManager.popMatrix();
                    }
                    GlStateManager.colorMask(true, true, true, true);
                    GlStateManager.depthMask(true);
                    GlStateManager.disableBlend();
                    GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                            GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
                    GlStateManager.alphaFunc(org.lwjgl.opengl.GL11.GL_GREATER, 0.1F);
                    GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                    GlStateManager.enableCull();
                    GlStateManager.enableDepth();
                    throw inner; // the outer catch latches hazeBroken + logs
                }
            } finally {
                org.lwjgl.opengl.GL20C.glBlendEquationSeparate(
                        org.lwjgl.opengl.GL14C.GL_FUNC_ADD, org.lwjgl.opengl.GL14C.GL_FUNC_ADD);
                pipeline.blHazeMaskEnd(drew);
            }
        } catch (Throwable t) {
            this.hazeBroken = true;
            YumeliumMod.LOGGER.warn("[compat] Betweenlands heat-haze port disabled", t);
        }
    }

    private boolean resolveHaze() throws Exception {
        Class<?> batches = Class.forName("thebetweenlands.client.render.particle.DefaultParticleBatches");
        this.hazeBatch = batches.getField("GAS_CLOUDS_HEAT_HAZE").get(null);
        Class<?> rendererCls = Class.forName("thebetweenlands.client.render.particle.BatchedParticleRenderer");
        this.hazeRenderer = rendererCls.getField("INSTANCE").get(null);
        this.hazeIsEmpty = this.hazeBatch.getClass().getMethod("isEmpty");
        this.hazeRenderBatch = rendererCls.getMethod("renderBatch",
                this.hazeBatch.getClass(), Entity.class, float.class);
        if (SodiumClientMod.debugLogs()) {
            YumeliumMod.LOGGER.info("[compat] Betweenlands heat-haze port armed (GAS_CLOUDS_HEAT_HAZE resolved)");
        }
        return true;
    }

    // --- Sludge Menace dummy-dispatch skip (task #15, 2026-08-04) -------------------------------------------------

    /** Kill switch for {@link #isSludgeMenaceDummy}. /ylbench measured ~0.2 ms/boss/frame of pure dispatch
     * overhead, ~linear to N (camEnt 0.34→3.34 ms, shadowEnt 0.60→3.70 ms across N=1→32). */
    public static final boolean SKIP_SLUDGE_DUMMY_DISPATCH = true;

    private static volatile Class<?> sludgeDummyClass;

    /**
     * True for the Sludge Menace's 17 {@code EntitySludgeMenace$DummyPart} entities — skipped in OUR camera entity
     * loop and shadow caster loop. Safety argument (bytecode-verified 2026-08-04): the PARENT boss keeps
     * {@code renderBoundingBox} = the union of all 17 part AABBs (client side), so it passes every camera
     * visibility gate whenever ANY part is on screen; in the shadow loop the parent sits in the same
     * loadedEntityList under the same distance cull; and the pass-salted {@code renderedFrame} guard already
     * dedups the body draw to once per pass. Each dummy dispatch is therefore pure overhead: our per-entity
     * bracket (x2 with the nested parent re-dispatch), BL delegateRender's {@code new Frustum()} (TWO glGetFloat
     * matrix readbacks), shouldRender, and — in the shadow pass — the full per-caster re-assert bracket.
     * Deliberately NARROW: the generic {@code EntityMultipartDummy} (other BL multipart mobs) is NOT skipped,
     * because only the Sludge Menace's union-BB override is verified. Known edge: at the shadow-radius boundary a
     * boss whose origin is just outside the cull while a part is inside loses its shadow up to ~12 blocks early —
     * negligible at pack shadow distances. Lazy Class cache: one reference compare per entity once resolved.
     */
    public static boolean isSludgeMenaceDummy(net.minecraft.entity.Entity entity) {
        if (!SKIP_SLUDGE_DUMMY_DISPATCH) {
            return false;
        }
        Class<?> c = entity.getClass();
        Class<?> cached = sludgeDummyClass;
        if (cached != null) {
            return c == cached;
        }
        if ("thebetweenlands.common.entity.mobs.EntitySludgeMenace$DummyPart".equals(c.getName())) {
            sludgeDummyClass = c;
            return true;
        }
        return false;
    }
}
