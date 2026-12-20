package dev.cinematic.p0

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.camera.view.PreviewView
import kotlin.math.floor

internal data class FinderPreviewState(
    val look: FinderLook?,
    val zebra: FinderZebra?,
)

internal data class FinderPreviewPlan(
    val lookSupported: Boolean,
    val zebraSupported: Boolean,
    val strength: Float,
    val zebra: Boolean,
    val needsShader: Boolean,
) {
    fun state(look: FinderLook, zebraChoice: FinderZebra, shaderReady: Boolean): FinderPreviewState {
        if (needsShader && !shaderReady) return FinderPreviewState(look = null, zebra = null)
        return FinderPreviewState(
            look = look.takeIf { lookSupported },
            zebra = zebraChoice.takeIf { zebraSupported },
        )
    }
}

internal object StageClearCapturePreview {
    // Set to zero for the unprocessed baseline, with no RenderEffect pass.
    const val STRENGTH = 0.25f
    // Display sRGB 0.95 (~242/255) corresponds to linear sRGB luminance 0.8900.
    const val ZEBRA_THRESHOLD_DISPLAY = 0.95f
    const val ZEBRA_THRESHOLD_LINEAR = 0.89f
    const val ZEBRA_PERIOD_DP = 8f
    private const val ZEBRA_DUTY = 0.5f
    const val ZEBRA_STRIPE_LINEAR = 0.02f
    private const val MIDTONE = 0.16f
    private const val SHOULDER = 0.10f
    private const val SATURATION = 0.12f
    private const val RED = 0.2126f
    private const val GREEN = 0.7152f
    private const val BLUE = 0.0722f

    fun strength(still: Boolean, sdr: Boolean, hardware: Boolean, requested: Float): Float =
        if (still && sdr && hardware && requested.isFinite()) requested.coerceIn(0f, 1f)
        else 0f

    fun zebraAvailable(sdr: Boolean, hardware: Boolean): Boolean = sdr && hardware

    fun zebraPeriodPx(density: Float): Float =
        if (density.isFinite() && density > 0f) (ZEBRA_PERIOD_DP * density).coerceAtLeast(2f)
        else ZEBRA_PERIOD_DP

    fun isZebraClipped(rgb: FloatArray): Boolean {
        if (rgb.size < 3 || rgb.any { it !in 0f..1f }) return false
        val luma = rgb[0] * RED + rgb[1] * GREEN + rgb[2] * BLUE
        return luma >= ZEBRA_THRESHOLD_LINEAR
    }

    fun isZebraStripe(x: Float, y: Float, periodPx: Float): Boolean {
        if (!x.isFinite() || !y.isFinite() || !periodPx.isFinite() || periodPx <= 0f) return false
        val scaled = (x + y) / periodPx
        val phase = scaled - floor(scaled)
        return phase < ZEBRA_DUTY
    }

    fun plan(
        still: Boolean,
        sdr: Boolean,
        hardware: Boolean,
        look: FinderLook,
        zebra: FinderZebra,
    ): FinderPreviewPlan {
        val lookSupported = strength(still, sdr, hardware, STRENGTH) > 0f
        val zebraSupported = zebraAvailable(sdr, hardware)
        val appliedStrength = if (lookSupported) look.strength else 0f
        val appliedZebra = zebraSupported && zebra.enabled
        return FinderPreviewPlan(
            lookSupported = lookSupported,
            zebraSupported = zebraSupported,
            strength = appliedStrength,
            zebra = appliedZebra,
            needsShader = appliedStrength > 0f || appliedZebra,
        )
    }

    // JVM reference in linear sRGB, sharing the shader's coefficients.
    fun transform(rgb: FloatArray, strength: Float): FloatArray {
        if (strength == 0f || rgb.any { it !in 0f..1f }) return rgb
        val tone = rgb.map { x ->
            x + strength * x * (MIDTONE * (1f - x) - SHOULDER * x * x)
        }
        val gray = tone[0] * RED + tone[1] * GREEN + tone[2] * BLUE
        return FloatArray(3) { (tone[it] + strength * SATURATION * (tone[it] - gray)).coerceIn(0f, 1f) }
    }

    // Combined JVM reference matching the production AGSL shader:
    // highlight clipping is evaluated on the input preview pixel before Stage Clear's shoulder.
    fun transform(
        rgb: FloatArray,
        strength: Float,
        zebra: Boolean,
        x: Float,
        y: Float,
        zebraPeriodPx: Float,
    ): FloatArray {
        if ((strength == 0f && !zebra) || rgb.any { it !in 0f..1f }) return rgb
        if (zebra && isZebraClipped(rgb) && isZebraStripe(x, y, zebraPeriodPx)) {
            return floatArrayOf(ZEBRA_STRIPE_LINEAR, ZEBRA_STRIPE_LINEAR, ZEBRA_STRIPE_LINEAR)
        }
        return transform(rgb, strength)
    }

    fun clear(view: PreviewView) {
        view.setRenderEffect(null)
    }

    // null fields mean the corresponding preview switch is unavailable.
    @RequiresApi(33)
    fun apply(
        view: PreviewView,
        still: Boolean,
        sdr: Boolean,
        look: FinderLook,
        zebra: FinderZebra = FinderZebra.OFF,
    ): FinderPreviewState {
        val hardware = view.isHardwareAccelerated &&
            view.implementationMode == PreviewView.ImplementationMode.COMPATIBLE
        val planned = plan(still, sdr, hardware, look, zebra)
        if (!planned.needsShader) {
            clear(view)
            return planned.state(look, zebra, shaderReady = true)
        }
        val effect = try {
            val shader = RuntimeShader(source)
            shader.setFloatUniform("strength", planned.strength)
            shader.setFloatUniform("zebra", if (planned.zebra) 1f else 0f)
            shader.setFloatUniform("zebraPeriod", zebraPeriodPx(view.resources.displayMetrics.density))
            RenderEffect.createRuntimeShaderEffect(shader, "preview")
        } catch (failure: IllegalArgumentException) {
            Log.w("StageClearPreview", "Preview shader unavailable", failure)
            null
        }
        view.setRenderEffect(effect)
        return planned.state(look, zebra, shaderReady = effect != null)
    }

    // Only the composed PreviewView is sampled. Transparent letterboxing and black stay intact.
    // A point transform cannot reproduce spatial bloom, halation, or mist.
    // Coefficients are for post-ISP display input. Android converts the working space to/from linear sRGB.
    internal val source = """
        uniform shader preview;
        uniform float strength;
        uniform float zebra;
        uniform float zebraPeriod;

        half4 main(float2 position) {
            half4 pixel = preview.eval(position);
            if (pixel.a == 0.0 || (strength == 0.0 && zebra == 0.0)) return pixel;
            float3 rgb = toLinearSrgb(pixel.rgb / pixel.a);
            if (!all(greaterThanEqual(rgb, float3(0.0))) || !all(lessThanEqual(rgb, float3(1.0)))) return pixel;

            if (zebra > 0.0 && zebraPeriod > 0.0) {
                float sourceLuma = dot(rgb, float3($RED, $GREEN, $BLUE));
                if (sourceLuma >= $ZEBRA_THRESHOLD_LINEAR) {
                    float phase = fract((position.x + position.y) / zebraPeriod);
                    if (phase < $ZEBRA_DUTY) {
                        return half4(fromLinearSrgb(float3($ZEBRA_STRIPE_LINEAR)) * pixel.a, pixel.a);
                    }
                }
            }
            if (strength == 0.0) return pixel;

            float3 tone = rgb + strength * rgb * ($MIDTONE * (1.0 - rgb) - $SHOULDER * rgb * rgb);
            float gray = dot(tone, float3($RED, $GREEN, $BLUE));
            float3 adjusted = clamp(tone + strength * $SATURATION * (tone - gray), 0.0, 1.0);
            return half4(fromLinearSrgb(adjusted) * pixel.a, pixel.a);
        }
    """.trimIndent()
}
