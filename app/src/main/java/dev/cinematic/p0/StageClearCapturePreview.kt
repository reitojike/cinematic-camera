package dev.cinematic.p0

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.camera.core.DynamicRange
import androidx.camera.view.PreviewView

internal object StageClearCapturePreview {
    // Set to zero for the unprocessed baseline, with no RenderEffect pass.
    const val STRENGTH = 0.25f
    private const val MIDTONE = 0.16f
    private const val SHOULDER = 0.10f
    private const val SATURATION = 0.12f
    private const val RED = 0.2126f
    private const val GREEN = 0.7152f
    private const val BLUE = 0.0722f

    fun strength(api: Int, still: Boolean, sdr: Boolean, hardware: Boolean, requested: Float): Float =
        if (api >= 33 && still && sdr && hardware && requested.isFinite()) requested.coerceIn(0f, 1f)
        else 0f

    // JVM reference in linear sRGB, sharing the shader's coefficients.
    fun transform(rgb: FloatArray, strength: Float): FloatArray {
        if (strength == 0f || rgb.any { it !in 0f..1f }) return rgb
        val tone = rgb.map { x ->
            x + strength * x * (MIDTONE * (1f - x) - SHOULDER * x * x)
        }
        val gray = tone[0] * RED + tone[1] * GREEN + tone[2] * BLUE
        return FloatArray(3) { (tone[it] + strength * SATURATION * (tone[it] - gray)).coerceIn(0f, 1f) }
    }

    fun clear(view: PreviewView) {
        if (Build.VERSION.SDK_INT >= 33) view.setRenderEffect(null)
    }

    fun apply(view: PreviewView, still: Boolean, range: DynamicRange) {
        if (Build.VERSION.SDK_INT >= 33) {
            val strength = strength(
                Build.VERSION.SDK_INT, still, range == DynamicRange.SDR,
                view.isHardwareAccelerated && view.implementationMode == PreviewView.ImplementationMode.COMPATIBLE,
                STRENGTH,
            )
            applyEffect(view, strength)
        }
    }

    @RequiresApi(33)
    private fun applyEffect(view: PreviewView, strength: Float) {
        val effect = if (strength == 0f) null else try {
            val shader = RuntimeShader(source)
            shader.setFloatUniform("strength", strength)
            RenderEffect.createRuntimeShaderEffect(shader, "preview")
        } catch (failure: IllegalArgumentException) {
            Log.w("StageClearPreview", "Preview shader unavailable", failure)
            null
        }
        view.setRenderEffect(effect)
    }

    // Only the composed PreviewView is sampled. Transparent letterboxing and black stay intact.
    // A point transform cannot reproduce spatial bloom, halation, or mist.
    // Coefficients are for post-ISP display input. Android converts the working space to/from linear sRGB.
    internal val source = """
        uniform shader preview;
        uniform float strength;

        half4 main(float2 position) {
            half4 pixel = preview.eval(position);
            if (pixel.a == 0 || strength == 0) return pixel;
            float3 rgb = toLinearSrgb(pixel.rgb / pixel.a);
            if (!all(greaterThanEqual(rgb, float3(0.0))) || !all(lessThanEqual(rgb, float3(1.0)))) return pixel;

            float3 tone = rgb + strength * rgb * ($MIDTONE * (1.0 - rgb) - $SHOULDER * rgb * rgb);
            float gray = dot(tone, float3($RED, $GREEN, $BLUE));
            float3 adjusted = clamp(tone + strength * $SATURATION * (tone - gray), 0.0, 1.0);
            return half4(fromLinearSrgb(adjusted) * pixel.a, pixel.a);
        }
    """.trimIndent()
}
