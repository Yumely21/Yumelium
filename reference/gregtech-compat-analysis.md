# GregTech CEu × Yumelium — incompatibility analysis

**Status:** A, B and C all **shipped and verified in game** (2026-09-04). The freeze is gone, machines and
pipes render, and GregTech's emissive overlays glow through the shader pack. One unrelated defect found along
the way is still open — see "block-id mapper races chunk meshing".

**Versions analysed:** `gregtech-2.9.0-beta.jar`, `yumelium-0.1.4.jar`, Cleanroom `0.6.12-alpha`,
Forge `14.23.5.2864`, CodeChickenLib `3.3.8`, ModularUI `3.1.6`, MixinBooter `11.8`, Fugue `0.22.10`,
Scalar `1.0.0`. Mesa `25.2.8`, AMD Radeon RX 570 (radeonsi/polaris10), OpenGL 4.6 compat, Java 25.

**Symptom:** with GregTech enabled the game reaches the world, keeps ticking, keeps playing sound, and
responds to input — but the window is stuck on the last presented frame (the terrain-loading screen).
No crash, no exception in `latest.log` or `debug.log`. Disabling GregTech restores rendering.
Reproduced on a minimal 17-mod set (`minecraft, yumelium, configanytime, kirino_engine, FML, kirino_gl,
modularui, mixinbooter, cleanmix, cleanroom, scalar, forge, codechickenlib, gregtech, kirino_ecs, mcp, fugue`).

---

## 1. GregTech replaces every terrain-layer draw call

`gregtech/mixins/minecraft/EntityRendererMixin` uses MixinExtras `@WrapOperation` on the
`RenderGlobal.renderBlockLayer` call sites inside `EntityRenderer.renderWorldPass(IFJ)V`. The original
operation is **never** invoked:

```java
// gregtech.mixins.minecraft.EntityRendererMixin (decompiled from bytecode)
public int renderBloomBlockLayer(RenderGlobal renderGlobal, BlockRenderLayer layer, double partialTicks,
                                 int pass, Entity entity, Operation<Integer> original) {
    return BloomEffectUtil.renderBloomBlockLayer(renderGlobal, layer, partialTicks, pass, entity);
}
```

Yumelium's `MixinEntityRendererIris` targets the same method (`renderWorldPass(IFJ)V`) to bind the
G-buffer and copy back to Minecraft's main framebuffer. Both mods therefore restructure one render pass,
independently.

## 2. GregTech's shader bypass keys on OptiFine only

`BloomEffectUtil.renderBloomBlockLayer` opens with a clean escape hatch — but only for OptiFine:

```java
mc.profiler.endStartSection("BTLayer");
if (Mods.ShadersMod.isModLoaded()) {
    return renderGlobal.renderBlockLayer(layer, partialTicks, pass, entity);   // vanilla path, no bloom
}
BLOOM_RENDER_LOCK.lock();
try { return renderBloomInternal(renderGlobal, layer, partialTicks, pass, entity); }
finally { BLOOM_RENDER_LOCK.unlock(); }
```

And `Mods.ShadersMod` (anonymous subclass `Mods$2`) is defined as:

```java
public boolean isModLoaded() {
    return Mods.OptiFine.isModLoaded() && net.optifine.shaders.Shaders.shaderPackLoaded;
}
// Mods.OptiFine.isModLoaded()  ->  FMLClientHandler.instance().hasOptifine()
```

Yumelium is not OptiFine, so `hasOptifine()` is false, `ShadersMod.isModLoaded()` is false, and GregTech
concludes no shader pack is active. **This is the root cause**: the one code path in GregTech that would
step aside for a shader pipeline is unreachable for any non-OptiFine implementation.

## 3. GregTech's Sodium compat targets Vintagium (Sodium 0.4 API)

```java
// gregtech.client.utils.BloomEffectVintagiumUtil
public static BlockRenderPass getBloomPass() {
    return Objects.requireNonNull(
        me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass.valueOf("BLOOM"),
        "Bloom effect is not initialized yet");
}
```

That class is the **Sodium 0.4.x / Vintagium** API. Yumelium is an Embeddium 0.5.8 / Sodium 0.5.8 port:

| GregTech expects | Yumelium ships |
| --- | --- |
| `…client/render/chunk/passes/BlockRenderPass` | *package does not exist* |
| — | `…client/render/chunk/terrain/TerrainRenderPass` |
| — | `…client/render/chunk/terrain/DefaultTerrainRenderPasses` |

Verified against both the jar (`unzip -l`) and this source tree (`find src -path "*chunk/passes*"` → empty).
So GregTech's second compat path is dead too, and it falls through to the vanilla `RenderGlobal` /
`RegionRenderCacheBuilder` path that Yumelium has replaced wholesale.

## 4. The fifth BlockRenderLayer is a silent no-op in Sodium

`gregtech/mixins/minecraft/BlockRenderLayerMixin` appends a `BLOOM` constant to the enum,
**unconditionally** — no config guard, in the static initialiser:

```java
BlockRenderLayer BLOOM = create("BLOOM", $VALUES.length, "Bloom");
$VALUES = ArrayUtils.add($VALUES, BLOOM);
```

`RegionRenderCacheBuilderMixin.initBloom` then allocates a 5th `BufferBuilder` at `BLOOM.ordinal()`.

On our side, `SodiumWorldRenderer.drawChunkLayer` (called from the `@Overwrite` in
`mixin/features/chunk_rendering/MixinRenderGlobal.renderBlockLayer`) looks the layer up in an immutable
two-key map:

```java
// client/render/chunk/terrain/DefaultTerrainRenderPasses.java:21
public static final Map<BlockRenderLayer, List<TerrainRenderPass>> RENDER_PASS_MAPPINGS = Map.of(
        BlockRenderLayer.SOLID,       List.of(SOLID, CUTOUT),
        BlockRenderLayer.TRANSLUCENT, List.of(TRANSLUCENT)
);

// client/render/SodiumWorldRenderer.java:271
List<TerrainRenderPass> passes = DefaultTerrainRenderPasses.RENDER_PASS_MAPPINGS.get(renderLayer);
if (passes != null) { … }
```

`get(BLOOM)` returns `null`, so the bloom layer draws **nothing** and throws nothing. This explains the
clean logs: there is no exception to find.

## 5. Two framebuffer stacks interleaved over one render pass

`renderBloomInternal` sizes and rebuilds its own target from **Minecraft's main framebuffer**
(`Minecraft.getMinecraft().getFramebuffer()`, `func_147110_a`), comparing width/height/stencil and
reallocating `bloomFBO = new Framebuffer(w, h, false)` when they diverge — then binds it, clears it, and
issues its extra `renderBlockLayer(BLOOM, …)` draws inside that binding.

Yumelium, meanwhile, has its G-buffer bound for the whole of `renderWorldPass`:

> *Wraps the whole world-render phase so the deferred pipeline can bind its G-buffer framebuffer before any
> world geometry is drawn and copy the result back to Minecraft's main framebuffer afterwards.*
> — `mixin/features/shaders/MixinEntityRendererIris.java:17`

and `IrisPipeline.renderShadowPass` (invoked from inside `drawChunkLayer` on the SOLID layer) rebinds the
world FBO on its way out.

So per frame: Iris binds its G-buffer → GregTech binds `bloomFBO` sized against the *main* framebuffer →
Iris' shadow pass rebinds the world FBO from underneath it → GregTech finishes against a binding it no
longer owns. Neither FBO stack knows about the other.

**Hypothesis (not yet instrumented):** the final composite never lands in framebuffer 0, which matches the
observed frozen-but-live window exactly. Worth confirming with a `glGetIntegerv(GL_FRAMEBUFFER_BINDING)`
trace around the wrapped `renderBlockLayer` calls before committing to a fix.

---

## Non-fixes (ruled out by inspection)

| Attempt | Why it fails |
| --- | --- |
| `hookDepthTexture=false` | Unrelated subsystem; does not touch the layer wrapper. |
| `emissiveTexturesBloom=false` | Per `renderBloomInternal` bytecode this only skips post-processing. `renderBlockLayer(bloom, …)` is issued in **both** branches. |
| `useShader=false`, `machinesEmissiveTextures=false` | Same — the `@WrapOperation` runs per frame regardless of any ticket or config state. |
| Blacklist `mixins.gregtech.minecraft.json` via MixinBooter `blacklistedConfigs` | `BloomEffectUtil.init()` calls `BlockRenderLayer.valueOf("BLOOM")`; without `BlockRenderLayerMixin` GregTech dies at startup. The config also carries unrelated mixins (`ContainerMixin`, `DamageSourceMixin`, `RecipeRepairItemMixin`, …). |

Disabling the FML splash screen (`config/splash.properties` → `enabled=false`) is worth keeping regardless —
it fixed a *separate* hang, a splash-thread/mixin class-loading deadlock during mod loading — but it has no
bearing on this issue.

## Where the fix belongs

GregTech already has a first-class seam for third-party chunk renderers — `GregTechLateMixinLoadingPlugin:35`
gates a compat mixin config per renderer, and **two** are already wired up:

```java
case "mixins.gregtech.vintagium.json" -> Mods.Vintagium.isModLoaded();
case "mixins.gregtech.nothirium.json" -> Mods.Nothirium.isModLoaded();
```

So Yumelium is the third case of a shape GregTech designed for, not an unforeseen one. The bug splits cleanly
in two, and the halves belong in different repos.

### Fix A — the freeze. GregTech only. **Written.**

GregTech's own bypass at `BloomEffectUtil.java:305` already skips all of its framebuffer work when a shader
pipeline is active. It never fires because `Mods.ShadersMod` is hardcoded to OptiFine (`Mods.java:98`):

```java
return OptiFine.isModLoaded() && Shaders.shaderPackLoaded;
```

All 11 call sites of `Mods.ShadersMod` outside `Mods.java` mean exactly one thing — *"an external shader
pipeline owns lighting and post-processing, stand down"*:

| Call site | Behaviour when true |
| --- | --- |
| `BloomEffectUtil` ×4 | hands the layer to the vanilla path, registers no bloom tickets |
| `DepthTextureUtil:43` | skips the depth-texture hook (the `hookDepthTexture` config) |
| `CTMHooks` ×2 | stays out of CTM |
| `VertexLighterFlatSpecial`, `VertexLighterSmoothAoSpecial` ×4 | skips GregTech's own diffuse/AO |

Every one of them should answer `true` under Yumelium-with-a-pack. Generalising the flag is its intended
meaning, not a widening of it — so the blast radius is examined and correct, and it fixes `hookDepthTexture`
as a side effect.

Implemented as `gregtech/api/util/ShaderPipelineCompat.java` plus three lines in `Mods.java`: a `Yumelium`
enum constant, its modid, and

```java
return (OptiFine.isModLoaded() && Shaders.shaderPackLoaded) ||
        ShaderPipelineCompat.isShaderPackActive();
```

`ShaderPipelineCompat` resolves `com.yumelium.yumelium.shaders.ShaderController#isEnabled` reflectively —
GregTech keeps no compile-time dependency, and the class is safe on a dedicated server (it is reachable from
`Mods`, which is not client-only). The result is queried live, never cached, matching the existing
`ShadersMod` contract: the pipeline can be toggled at runtime from its keybind or GUI.

With A in place GregTech's bloom degrades exactly as it does under OptiFine shaders — a path GregTech already
ships and tests.

### Fix A — verified 2026-09-04

Built from `GregTech_MUI2` with the patch and dropped into the instance as `gregtech-2.9.0-beta.jar`
(confirmed patched: the jar contains `gregtech/api/util/ShaderPipelineCompat.class`). With Yumelium 0.1.4,
`ComplementaryUnbound_r5.9.zip`, shaders ON, 26 mods: the world renders, no freeze. `logs/latest.log`
09:01:47 shows the pipeline running normally through
`[Iris] terrain rendered by transformed pack gbuffers_terrain`.

`hookDepthTexture` can go back to its default `true` — `DepthTextureUtil:43` now suppresses the hook by
itself whenever the pipeline is active.

### Fix B — the missing BLOOM layer. Both sides. **Shipped 2026-09-04.**

GregTech's compat for both existing renderers extends that renderer's pass enum:

```java
// mixins/nothirium/ChunkRenderPassMixin
ChunkRenderPass bloom = create("BLOOM", $VALUES.length);
$VALUES = ArrayUtils.add($VALUES, bloom);
ALL = ChunkRenderPass.values();
```

That trick does not transfer here: our `TerrainRenderPass` is a **class, not an enum**, and
`RENDER_PASS_MAPPINGS` is an immutable `Map.of` — `final`, `@ApiStatus.Experimental`, with a completeness
assertion in the static initialiser. A foreign mixin mutating it would be fighting a deliberately closed field.

So the split is:

1. **Yumelium** opens an extension point — a mutable mapping plus a public
   `registerRenderPass(BlockRenderLayer, TerrainRenderPass)`, keeping the completeness assertion for the
   built-in passes.
2. **GregTech** adds `mixins.gregtech.yumelium.json`, gated on `Mods.Yumelium.isModLoaded()` in
   `GregTechLateMixinLoadingPlugin`, that calls it — ~30 lines mirroring the two existing configs.

B is cosmetic (emissive/bloom on machines). A is what unfreezes the game, and A is independent of B.

### Upstreaming

A generalises cleanly and benefits every Iris-class back-port, not just Yumelium — a reasonable PR against
GregTechCEu. B's first half is a Yumelium change; its second half follows the `vintagium`/`nothirium`
precedent already in the tree.

Interim workaround for users without a patched build: run GregTech with OptiFine + ShadersMod instead of
Yumelium (the bypass is live there), or run the two mods separately.

## Fix C — GregTech machines and pipes render as nothing. **Open, not the same as B.**

**This is not caused by the missing BLOOM pass.** B costs you the bloom/emissive glow on machines that are
otherwise drawn; C is why the machine bodies are absent altogether. They are independent — fixing B would
not make a single machine appear.

GregTech does not give its machines a baked model. It registers a CodeChickenLib custom block renderer
(`gregtech/client/renderer/handler/MetaTileEntityRenderer.java:61`, and the same pattern in
`PipeRenderer.java`):

```java
BLOCK_RENDER_TYPE = BlockRenderingRegistry.createRenderType("meta_tile_entity");
BlockRenderingRegistry.registerRenderer(BLOCK_RENDER_TYPE, INSTANCE);
```

and emits geometry imperatively into a vanilla `BufferBuilder` through `CCRenderState`
(`MetaTileEntityRenderer.java:94`):

```java
public boolean renderBlock(IBlockAccess world, BlockPos pos, IBlockState state, BufferBuilder buffer) {
    MetaTileEntity mte = GTUtility.getMetaTileEntity(world, pos);
    ...
    CCRenderState renderState = CCRenderState.instance();
    renderState.reset();
    renderState.bind(buffer);
```

CodeChickenLib delivers this by swapping in `codechicken.lib.render.block.CCBlockRendererDispatcher` for
Minecraft's `BlockRendererDispatcher`, so vanilla chunk meshing reaches `ICCBlockRenderer#renderBlock`.

Our chunk meshing never goes through that call. `BlockRenderCache.java:44` takes only the model shapes off
the dispatcher:

```java
this.blockModels = client.getBlockRendererDispatcher().getBlockModelShapes();
```

and `BlockRenderer` builds sections purely from `IBakedModel#getQuads(IBlockState, EnumFacing, long)`
(see the class comment at `BlockRenderer.java:44`). `CCBlockRendererDispatcher.renderBlock` is never
invoked, `ICCBlockRenderer` never fires, and since GregTech publishes no real quads for those states the
section mesh gets nothing. Result: invisible machines and pipes.

Confirmed by search: this tree contains **no** reference to `ICCBlockRenderer`, `CCRenderState`,
`BlockRenderingRegistry` or `codechicken` anywhere under `src/main/java`.

### Field evidence (2026-09-04) — the split matches exactly

Reported in game, and it maps one-to-one onto the render type each block declares:

| Block | Renders? | Class | Render type |
| --- | --- | --- | --- |
| Coil block | **yes** | `BlockWireCoil extends VariantActiveBlock` | vanilla baked model |
| Heat Proof Invar Machine Casing | **yes** | `BlockMetalCasing extends VariantBlock` | vanilla baked model |
| Output Hatch, Muffler Hatch, … | **no** | `BlockMachine` + MetaTileEntity | `MetaTileEntityRenderer.BLOCK_RENDER_TYPE` |

`BlockMachine.java:484`:

```java
public EnumBlockRenderType getRenderType(@NotNull IBlockState state) {
    return MetaTileEntityRenderer.BLOCK_RENDER_TYPE;   // the CCL custom type
}
```

The user's own heuristic — *"whatever ticks is invisible"* — is precise: every GregTech block with a
MetaTileEntity routes through `BlockMachine`, and therefore through `ICCBlockRenderer`; casings and coils are
plain `VariantBlock`s with real blockstate models and mesh normally. That is exactly the boundary C predicts,
and it rules B out as the cause: B could only ever remove a glow from geometry that already draws.

Corollary worth keeping in mind when C lands: coils are `VariantActiveBlock`, whose active state is drawn
emissive/bloomed. Once C makes machines visible, coils will still be missing their *active glow* until B is
done — that glow is the visible part of what B costs.

### What C needs

A vanilla-fallback path in chunk meshing: for a block state whose dispatcher is a CCL custom renderer, hand
it a real `BufferBuilder`, let it write vanilla-format vertices, then translate the result into Sodium's
vertex format and append it to the section. Upstream Sodium/Embeddium ports carry an equivalent bridge for
mods that render imperatively rather than through baked quads, so there is prior art to follow.

Scope note: C is the largest of the three by a wide margin — A was ~40 lines in GregTech, B is a small API
opening plus a GregTech mixin config, C is new machinery inside the chunk build pipeline. It also pays off
beyond GregTech: every 1.12.2 mod that renders blocks through CodeChickenLib is affected the same way.

### Where C attaches — the insertion point is already exclusive

`ChunkBuilderMeshingTask.java:122` gates the whole model path and has **no `else`**:

```java
if (blockState.getRenderType() == EnumBlockRenderType.MODEL) {
    ...   // getActualState/getExtendedState -> getModelForState -> renderModel per layer
}
// after this: fluids (gated on isLiquid), TESR registration (gated on hasTileEntity), occluder
```

A CCL custom type — created by `BlockRenderingRegistry.createRenderType` and returned from
`BlockMachine.getRenderType` — is not `MODEL`, so those blocks fall past the branch and contribute nothing.
C is therefore an **additive `else if` on a branch that currently drops them on the floor**, which bounds the
blast radius precisely:

- **OptiFine — cannot be affected.** OptiFine and Yumelium both replace the chunk renderer and never load
  together; this code does not exist in an OptiFine install. GregTech's OptiFine bypass (§2) is a different
  branch entirely.
- **Vanilla/Forge without Yumelium — cannot be affected.** `ChunkBuilderMeshingTask` is our class.
- **`MODEL` blocks inside Yumelium — not affected**, provided C is written as `else if` rather than by
  widening the existing condition. Their path stays instruction-for-instruction identical.

Verified safe: `CCRenderState.instance()` is backed by a `ThreadLocal` (CCL 3.3.8), so calling CCL renderers
from the chunk-build worker threads is sound — each worker gets its own state. That was the most expensive
risk to have discovered late.

### The lighting decision C must make up front

**GregTech machines are lit by a different algorithm than every other block, and always have been** — this
is not something Sodium introduces. `MetaTileEntityRenderer.java:110` (and `PipeRenderer.java:204`) light
through CodeChickenLib's own smooth-lighting implementation:

```java
renderState.lightMatrix.locate(world, pos);
IVertexOperation[] pipeline = new IVertexOperation[] { renderState.lightMatrix };
```

`codechicken.lib.lighting.LightMatrix` is an `IVertexOperation` carrying its own `float[][] ao`,
`int[][] brightness`, its own `interpAO`/`interpBrightness` and a hardcoded `sideao` table — structurally
parallel to vanilla's `BlockModelRenderer` lighting but numerically different. Confirmed in the field: the
same mismatch is visible on OptiFine, reported independently by the user before we looked at this code.

So if C simply captures CCL's `BufferBuilder` output verbatim, the mismatch transfers to us unchanged. It
will not resolve itself.

**The better option, available only because C owns the conversion step:** neutralise `LightMatrix` for the
duration of the chunk build and relight the captured quads with our own lighter. Positions and normals are
in hand, so the data is sufficient. Two reasons this is the right call rather than a nicety:

1. **With shaders on it is double AO.** The pack computes its own occlusion (Complementary here:
   `SSAO_QUALI_DEFINE=2`, `VANILLAAO_I=100`). AO already baked into the vertex colour by `LightMatrix` lands
   on top of it as a second term.
2. **It is a CodeChickenLib-level fix, not a GregTech one.** `LightMatrix` lives in CCL, so suppressing it at
   that level benefits every mod that renders blocks through CCL.

Decide this before writing the conversion: it determines whether we must separate CCL's brightness back out
of the vertex colour, or can suppress the operation wholesale.

### Remaining risks inside C

- **Shader attributes.** Packs need per-vertex data CCL never writes — block ID (via `block.properties`),
  mid-coord, tangent. Without them GregTech machines reach the pack unclassified. This is the same failure
  class already documented above for the Betweenlands fluid case ("reaches the pack unclassified (glass
  material)"), and it is likely where most of C's effort lands.
- **Render layers.** A CCL renderer declares its layers through `canRenderInLayer`; those need mapping onto
  our `TerrainRenderPass` set — which is exactly where C meets B, since GregTech wants part of that geometry
  in its BLOOM layer.

### Ordering

C before B. B decorates geometry that C is responsible for producing — bloom on machines that currently do
not draw at all is not observable.

## How B was actually finished — and the regression A introduced

The design GregTech already had for Vintagium/Nothirium was the wrong shape here, because Yumelium's
`TerrainRenderPass` is a class rather than an enum. What worked instead was to split the single question
`Mods.ShadersMod.isModLoaded()` answers into two:

```java
// gregtech/api/util/ShaderPipelineCompat
isShaderPackActive()        // "something else owns lighting + post-processing"  -> true for Yumelium
rendererDrawsBloomLayer()   // "the renderer draws the BLOOM layer itself"       -> true for Yumelium
```

GregTech keeps skipping its own bloom framebuffer and tickets, but now emits the emissive geometry into the
real BLOOM layer instead of folding it into CUTOUT, where it was indistinguishable from ordinary quads.

On our side: a `TerrainRenderPass` for the mod-added layer, a `Material` carrying a new emissive bit (bit 6,
decoded in `chunk_material.glsl`), and a **mode-dependent owner** for the draw — with shaders on GregTech's
bypass never calls `renderBlockLayer(BLOOM)`, so `SodiumWorldRenderer#drawChunkLayer` appends the pass to the
solid layer; with shaders off GregTech drives the layer itself and `RENDER_PASS_MAPPINGS` hands it the pass.
Folding it into both would draw the same geometry twice.

### The regression, and the lesson

Generalising `Mods.ShadersMod` (fix A) was justified by auditing its 11 call sites: ten of them mean "a shader
pipeline owns lighting, stand down". The eleventh does not. `CTMHooks` uses the flag to mean *"perform the
OptiFine layer shuffle"*:

```java
if (Mods.ShadersMod.isModLoaded() && CTMHooks.ENABLE.get() == null) {
    if (layer == BloomEffectUtil.getBloomLayer()) {
        return Collections.emptyList();                       // empty the bloom layer
    } else if (layer == BloomEffectUtil.getEffectiveBloomLayer()) {
        ... move the bloom quads into THIS layer instead ...
    }
}
```

That only works while the two layers differ. Making `getEffectiveBloomLayer()` return the real bloom layer for
Yumelium collapsed both branches onto the same layer: the first matched and returned empty, the second became
unreachable, and the geometry landed nowhere. Both symptoms — no glow *and* the active coil texture never
changing — came from this one spot, because `CustomTextureBakedModel.getQuads` ends in that hook and the
active coil model (unlike the inactive one) is wrapped by GregTech's custom-texture system.

Fixed by guarding both `CTMHooks` methods with `!ShaderPipelineCompat.rendererDrawsBloomLayer()`.

**Lesson worth keeping:** auditing call sites for *what value they want* is not enough — `CTMHooks` wanted
`true` in the sense of "OptiFine is here", not "a shader pipeline is here". A boolean that has accumulated two
meanings will not survive being generalised on the strength of one of them.

### What the emissive path does NOT do

Three mechanisms were added while the geometry was not yet reaching the shader — a fragment brightness boost, a
forced full block lightmap, and substituting a light-source id into `mc_Entity.x`. All three were removed once
the real cause was found; the glow comes from the pack alone. `iris_Emissive` is still passed from the vertex
to the fragment stage as a hook if a tuned boost is ever wanted.

Remaining known gap in the custom-render path (`CustomBlockRenderer`, fix C): no `addSprite` call, so animated
machine textures sit on their first frame. The lighting gap is closed — see below.

## Closing the lighting gap — what actually worked

The sketch above (neutralise `LightMatrix`, relight with our own lighter) turned out to be more than the problem
needed. Two smaller defects were doing the damage, and both were ours.

**Symptom:** with a pack active, GregTech machines and hatches rendered darker than the casing beside them;
with shaders off the two matched exactly. That last fact is what made it tractable — anything that renders the
same in both modes (the lightmap, for instance) could be ruled out immediately, since only the pack consumes
the extra per-vertex attributes.

### 1. `mc_Entity` was left at 0

`CustomBlockRenderer` did a raw table lookup:

```java
int bid = mapper == null ? 0 : mapper.idFor(state);   // 0 for every modded block
```

`BlockRenderer.blockId` does much more — light-source ids, foliage categories, and crucially the pack's own
generic-solid id for unmapped opaque blocks, without which the pack reads them as **air** rather than as a solid
material. Casings got that id; machines got 0. Fixed by extracting `BlockRenderer.blockId(IBlockState)` and
calling it from both paths instead of keeping a half-copy.

### 2. CodeChickenLib bakes face shading the pack applies again

`LightMatrix` is in the vertex pipeline of every CCL renderer, and it does two things Sodium's own path does
differently under a shader pack:

```java
ao[side][corner] = interpAO(samples...) * sideao[side];   // face shade folded into the AO table
state.colour     = ColourRGBA.multiplyC(state.colour, ao); // AO multiplied into RGB
```

Sodium switches to the LEGACY/OptiFine convention when the pipeline runs — RGB carries the tint only, alpha
carries AO, and the pack derives face shading from the normal (`ShaderModBridge.emulateLegacyColorBrightnessFormat`).
CCL knows nothing of that, so its geometry was shaded twice.

`mixin/ccl/MixinLightMatrix` brings it into line with two redirects, both gated on *"we are capturing for a chunk
mesh"* **and** *"the pipeline is active"*, so ordinary CCL rendering and the whole no-shader path are untouched:

- the `sideao` lookup in `interp` returns all ones — face shading belongs to the pack;
- the `multiplyC` call in `operate` writes AO into alpha instead of multiplying it into RGB.

Targeted by name (`@Mixin(targets = ...)`) so no CodeChickenLib dependency is added, in its own late config queued
only when that mod is loaded.

### Two traps in this area, both worth remembering

**A failure inside a CCL renderer does not surface as an exception.**
`CCBlockRendererDispatcher#renderBlock` catches `Throwable` itself (`ProxyClient.catchBlockRenderExceptions`) and
returns `false`. `CustomBlockRenderer` then sees "drew nothing" and emits an empty mesh, so the block simply
vanishes — no crash, and its own `catch` never fires. When a CCL-rendered block goes invisible, assume an
exception inside it before assuming missing geometry, and check the log for the trace CCL prints itself.

**`LightMatrix.sideao` is not six long.**
The obvious reading — one factor per cube face — is wrong; CCL indexes it with extended side ids (connected
geometry such as pipes uses the higher ones), and its static initialiser writes at least index 12. A hardcoded
six-element stand-in threw `ArrayIndexOutOfBoundsException` inside `interp`, which by the trap above showed up as
invisible pipes while machines kept working, since their side ids stay in 0..5. Size any replacement from
`sideao.length` at runtime.

### Why the order of discovery mattered

Fixing only the colour convention produced *no visible change at all* — which looked like a refutation, but was
really the face-shade term still double-applying through the alpha channel instead of RGB. The giveaway was that
the mismatch vanished on the brightest face (`sideao == 1.0`) and grew on the others. A partial fix that changes
nothing visible is not evidence that the diagnosis is wrong.

## Separate defect — block-id mapper races chunk meshing (not GregTech-specific)

Found while instrumenting fix B; **predates this work and is independent of GregTech**. Recorded here because
that is where the evidence is.

`IrisPipeline` installs the pack's `block.properties` table lazily, during pipeline init:

```java
BlockRenderer.setBlockIdMapper(null);                      // reset first
if (blockProps != null) {
    BlockRenderer.setBlockIdMapper(BlockIdMapper.build(BlockProperties.parse(blockProps)));
}
```

Chunk meshing runs on worker threads from the moment the world loads, and `BlockRenderer.blockId` reads that
static field per quad. Observed in `logs/latest.log`:

```
19:18:27  [bloom] custom-rendered gregtech:mte ...
19:18:27  [bloom] MODEL path emitting BLOOM layer for gregtech:wire_coil[...]
19:18:31  [bloom] MODEL path emitting BLOOM layer for gregtech:white_lamp[...]
19:18:55  [bloom] emissive mc_Entity id = 10412          <-- mapper only available here
```

A 24-second window in which sections were meshed with no mapper. Nothing schedules a rebuild when the mapper
arrives — `IrisPipeline` contains no `reloadRenderer`/`scheduleRebuild` call on that path — so those sections
keep their fallback ids until something else happens to rebuild them.

### What it costs

Every consumer of `mc_Entity.x` degrades for the affected sections, not just emissive geometry:

- foliage waving and non-directional foliage shading (grass, leaves)
- light-source voxelisation for the pack's coloured lighting
- IPBR material classification — the gloss/smoothness that drives deferred reflection on obsidian, ice and
  metal, which the code comment at the `setBlockIdMapper` call site explicitly calls out as the reason the
  mapper exists

Switching packs at runtime appears covered: `ShaderController.setEnabled`/`applyOptionChanges` call
`reloadRenderer()`, which rebuilds. It is the **initial** load that races.

### Fix sketch

Schedule a full terrain rebuild when the mapper transitions from null to non-null (or whenever it changes),
the same way a pack switch already does. Cheap, and it makes the id table's arrival a defined event rather
than a race against the meshing threads.

Interim workaround while it is open: moving away and back rebuilds the sections with the ids present.

## Reproduction

Minimal set is the 17 mods listed at the top. Launch, enter any singleplayer world; the window freezes on
the terrain-loading frame while audio and ticking continue. `logs/latest.log` shows the world loading
normally through `[Iris] terrain rendered by transformed pack gbuffers_terrain` and stops producing render
errors — the absence of an exception is itself diagnostic.

Note: the `[Iris shadow] pack shadow shader failed to compile` warning
(`fragment shader input 'signMidCoordPos' has no matching output in the previous stage`) appears with
GregTech **absent** as well, so it is a separate Yumelium × Complementary issue and not part of this bug.
