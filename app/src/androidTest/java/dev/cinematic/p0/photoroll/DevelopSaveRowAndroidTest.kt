package dev.cinematic.p0.photoroll

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.CaptureTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DevelopSaveRowAndroidTest {
    @get:Rule val fixture = SyntheticFixtureRule()

    @Test fun compressedSaveRowChangesLayoutWhenSwitchNoLongerFits() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        for (shortfallPx in 0..1) {
            val savePositioned = CountDownLatch(1)
            val switchPositioned = CountDownLatch(1)
            var saveBounds = Rect.Zero
            var switchBounds = Rect.Zero
            var rowWidthPx = 0
            var inlineWidthPx = 0
            fixture.content = {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    CaptureTheme {
                        inlineWidthPx = 96 - shortfallPx
                        rowWidthPx = 18 * 2 + 76 + 96 * 2 - shortfallPx
                        Box(Modifier.width(rowWidthPx.dp)) {
                            DevelopSaveRow(
                                cancelButton = { Box(Modifier.width(48.dp).height(48.dp)) },
                                saveButton = {
                                    Box(Modifier.width(76.dp).height(76.dp).onGloballyPositioned {
                                        saveBounds = it.boundsInRoot()
                                        savePositioned.countDown()
                                    })
                                },
                                displayCompareSwitch = { width ->
                                    Box(Modifier.width(width).height(48.dp).onGloballyPositioned {
                                        switchBounds = it.boundsInRoot()
                                        switchPositioned.countDown()
                                    })
                                },
                            )
                        }
                    }
                }
            }
            ActivityScenario.launch(PhotoRollActivity::class.java).use {
                assertTrue("保存ボタンが配置される", savePositioned.await(5, TimeUnit.SECONDS))
                assertTrue("スイッチが配置される", switchPositioned.await(5, TimeUnit.SECONDS))
                if (shortfallPx == 0) {
                    assertEquals(inlineWidthPx.toFloat(), switchBounds.width, 0f)
                    assertEquals(saveBounds.center.y, switchBounds.center.y, 0f)
                } else {
                    assertEquals((rowWidthPx - 36).toFloat(), switchBounds.width, 0f)
                    assertTrue("スイッチは保存ボタンより下に配置される", switchBounds.top >= saveBounds.bottom)
                }
            }
        }
    }
}
