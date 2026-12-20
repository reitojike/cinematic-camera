package dev.cinematic.p0

import android.graphics.RuntimeShader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class StageClearCapturePreviewShaderTest {
    @Test
    fun productionShaderCompiles() {
        val shader = RuntimeShader(StageClearCapturePreview.source)
        shader.setFloatUniform("strength", StageClearCapturePreview.STRENGTH)
        shader.setFloatUniform("zebra", 1f)
        shader.setFloatUniform("zebraPeriod", StageClearCapturePreview.zebraPeriodPx(2f))
    }
}
