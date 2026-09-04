package com.yumelium.yumelium.mixin.ccl;

import me.jellysquid.mods.sodium.client.render.chunk.compile.pipeline.CustomBlockRenderer;

import org.embeddedt.embeddium.render.ShaderModBridge;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Puts CodeChickenLib's per-vertex lighting on the same vertex-colour convention as the rest of our terrain.
 *
 * <p>{@code LightMatrix} is the {@code IVertexOperation} every CCL block renderer installs (GregTech's machines,
 * hatches and pipes among them). It does two things that only match Sodium's <em>unshaded</em> conventions:
 *
 * <pre>
 * interp():  ao[side][corner] = interpAO(...) * sideao[side];   // face shade folded into the AO table
 * operate(): state.colour     = multiplyC(state.colour, ao);    // AO multiplied into the colour's RGB
 * </pre>
 *
 * <p>With our Iris pipeline running, Sodium switches to the LEGACY/OptiFine convention — RGB carries the biome tint
 * only, alpha carries ambient occlusion, and the pack derives face shading from the normal (see
 * {@link ShaderModBridge#emulateLegacyColorBrightnessFormat()}). CCL knows nothing of that, so its geometry was shaded
 * twice: a GregTech machine came out darker than the casing beside it, and carried no ambient occlusion at all,
 * because the pack reads that from alpha.
 *
 * <p>Both redirects are gated on being inside a {@link CustomBlockRenderer} capture <em>and</em> the pipeline being
 * active, so item models, TESRs and the whole no-shader path behave exactly as before.
 *
 * <p>The target is named as a string so this mod needs no compile-time dependency on CodeChickenLib; the config
 * carrying it is queued only when that mod is loaded.
 */
@Mixin(targets = "codechicken.lib.lighting.LightMatrix", remap = false)
public class MixinLightMatrix {

    /** CCL's per-face shading factors (top 1.0, bottom 0.5, sides 0.8/0.6). */
    @Shadow(remap = false)
    private static float[] sideao;

    /**
     * All-ones stand-in for {@link #sideao}, sized to match it. Built lazily rather than written out: CCL indexes this
     * table by more than the six cube faces (pipes and other connected geometry use higher side indices), so hardcoding
     * a length of 6 threw {@code ArrayIndexOutOfBoundsException} inside {@code interp} — which CodeChickenLib catches
     * itself and turns into "renderer drew nothing", i.e. an invisible block rather than a crash.
     */
    private static volatile float[] yumelium$noFaceShade;

    /** @return whether this vertex is being meshed for us with a shader pack in charge of lighting. */
    private static boolean yumelium$rewriteLighting() {
        return CustomBlockRenderer.isCapturing() && ShaderModBridge.emulateLegacyColorBrightnessFormat();
    }

    /**
     * Keeps the face-shade factor out of the AO table, since the pack applies its own from the normal. Leaving it in
     * shaded these blocks twice — invisible on the brightest face, where the factor is 1.0, and progressively darker
     * on the others. {@code sideao} is read nowhere else.
     */
    @Redirect(method = "interp",
              at = @At(value = "FIELD",
                       target = "Lcodechicken/lib/lighting/LightMatrix;sideao:[F",
                       opcode = Opcodes.GETSTATIC),
              remap = false)
    private float[] yumelium$faceShade() {
        if (!yumelium$rewriteLighting()) {
            return sideao;
        }
        float[] ones = yumelium$noFaceShade;
        if (ones == null || ones.length != sideao.length) {
            ones = new float[sideao.length];
            java.util.Arrays.fill(ones, 1.0F);
            yumelium$noFaceShade = ones; // idempotent; a race just rebuilds an identical array
        }
        return ones;
    }

    /** Writes ambient occlusion into the alpha channel instead of multiplying it into RGB. */
    @Redirect(method = "operate",
              at = @At(value = "INVOKE", target = "Lcodechicken/lib/colour/ColourRGBA;multiplyC(IF)I"),
              remap = false)
    private int yumelium$aoToAlpha(int colour, float ao) {
        if (yumelium$rewriteLighting()) {
            return (colour & 0xFFFFFF00) | Math.max(0, Math.min(255, Math.round(ao * 255.0F)));
        }

        // Verbatim ColourRGBA.multiplyC, reproduced rather than called so this class needs no CCL on the classpath.
        // Layout is 0xRRGGBBAA; alpha is preserved.
        int r = (int) ((colour >>> 24) * ao);
        int g = (int) (((colour >> 16) & 255) * ao);
        int b = (int) (((colour >> 8) & 255) * ao);
        return (r << 24) | (g << 16) | (b << 8) | (colour & 255);
    }
}
