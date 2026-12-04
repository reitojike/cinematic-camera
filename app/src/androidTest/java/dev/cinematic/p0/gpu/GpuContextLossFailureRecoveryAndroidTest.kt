package dev.cinematic.p0.gpu

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.photoroll.PhotoRollActivity
import org.junit.Assert.*
import org.junit.Test

/** 合成の context 喪失だけを使う。EGL・実カメラ・実写真・共有保存は起動しない。 */
class GpuContextLossFailureRecoveryAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun isolated() = check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var passed = false
            instrumentation.runOnMainSync { passed = condition() }
            if (passed) return
            SystemClock.sleep(25)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Synthetic GPU UI condition did not become true")
    }

    @Test fun contextLossShowsFailureAndRetryRecoversWithoutChangingEngine() {
        isolated()
        var attempts = 0
        lateinit var panel: LinearLayout
        ActivityScenario.launch(PhotoRollActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                fun render() {
                    panel.removeAllViews()
                    try {
                        attempts++
                        if (attempts == 1) throw GpuContextLostException("synthetic context loss")
                        panel.addView(TextView(activity).apply { text = "GPU preview recovered" })
                    } catch (failure: GpuContextLostException) {
                        panel.addView(GpuFailureView(activity, requireNotNull(gpuFailurePolicy(failure)), ::render))
                    }
                }
                render()
                activity.setContentView(panel)
            }
            awaitUi { descendants(panel).filterIsInstance<TextView>().any { it.text == "GPU を使えません" } }
            scenario.onActivity {
                descendants(panel).filterIsInstance<Button>().single { it.text == "再試行" }.performClick()
            }
            awaitUi { descendants(panel).filterIsInstance<TextView>().any { it.text == "GPU preview recovered" } }
            assertEquals(2, attempts)
        }
    }
}
