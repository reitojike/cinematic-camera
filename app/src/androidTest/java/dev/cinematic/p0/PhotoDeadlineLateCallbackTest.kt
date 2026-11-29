package dev.cinematic.p0

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 写真の終端コールバックが controlBudgetMs の期限（最低 3,002ms）より後に届くケースの
 * 専用計装（v6）。計装引数 -e photoDeadlineCase true が必須で、通常の androidTest 実行では
 * 実行されない。
 *
 * v6 での変更（v5 のコンパイル失敗を受けたもの）:
 * v5 は存在しないファサード dev.cinematic.p0.testing.PhotoRollProbeAccess と
 * selectModeForTest / selectFormatForTest のような *ForTest メソッドを前提に書かれて
 * おり、:app:compileDebugAndroidTestKotlin が未解決シンボルで失敗した。v6 では方式
 * （cameraserver 停止・READY/GO ハンドシェイク・最長シャッター・合格条件）は v5 の
 * ままに、アクセス層だけを v4 の実績パターンに戻す: MainActivity の private field
 * "probe" をリフレクションで取得して CameraProbe の実在メソッド
 * （capture / selectMode / selectFormat / selectExposure）と実在プロパティ
 * （stillExposure / exposureChoices 等）を直接使う。shell() も v4 と同じく
 * UiAutomation 経由にする。
 * 駆動の回復手順も v5 のクラス説明に書かれていたとおり（UNKNOWN へ遷移したら
 * モード往復で経路を作り直して再駆動する、v4 の実績手順）にコードを合わせた。
 *
 * v1〜v4 がアプリのプロセスを SIGSTOP したのに対し、v5 以降はアプリを一切止めない。
 * アプリは動き続け、期限タイマー（CameraProbe の DeadlineSlot、アプリ内 Main の
 * コルーチン）も通常どおり進む。遅延させるのはカメラ側だけ: ホスト
 * （run-photo-deadline-case-v6.ps1）が adb root で cameraserver を SIGSTOP/SIGCONT する。
 * これが本番の「アプリは動いていてカメラ結果だけが遅れる」状況に相当する。
 *
 * 合流手順:
 *  1. このテストが UI と同じ入口で still 経路を起動し、手動露光 target を作る
 *     （シャッターは最長側＝製品ポリシーの上限 1 秒を選ぶ。理由は後述）。
 *  2. 撮影可能（canCapture）になったら PHOTO_DEADLINE_CASE_READY を出し、期限予算の
 *     下限（budgetFloorMs）を添える。
 *  3. ホストが root シェルの準備と ACK 監視の態勢を整えたら getprop
 *     debug.p0.deadline.go=1 を立てる。このテストはそれを見てから capture() する。
 *  4. ホストは CAPTURE_PREPARATION_ACK（撮影設定の受付完了＝armPhotoDeadline と
 *     takePicture の直前）を見た瞬間に cameraserver を SIGSTOP する。停止は単発要求が
 *     カメラ側で処理される間ずっと効いており、期限はアプリ側で通常どおり発火する。
 *  5. ホストは予算下限＋余裕の後に SIGCONT し、遅延した結果が配送されて保存が完走する
 *     ことを期待する。
 *
 * 停止のトリガーが「capture() の前」ではなく CAPTURE_PREPARATION_ACK である理由:
 * capture() は takePicture の前に撮影設定の受付（requestSnapshot の ACK）を必要とし、
 * その待ちは制御側の期限（同じ controlBudgetMs）が守っている。capture() より前に
 * カメラを止めると、保持時間が予算未満なら受付は間に合うが再開直後に結果が返って
 * 写真期限には届かず、予算以上なら CAPTURE_PREPARATION_FAILED で撮影自体が発行
 * されない。どちらの保持時間でも写真期限のケースにはならない（README v6 に証明の
 * 詳細）。ACK は arm の直前にある最後の観測可能点であり、ここから止めれば単発要求の
 * 処理時間全体が停止の内側に入る。
 *
 * シャッターを最長（1 秒）にする理由: 単発要求の処理時間（フライト）が約 425ms
 * （GPU-A 実測、既定設定）では、ホストの検知→停止がフライトに間に合う保証が弱い。
 * 露光 1 秒ではフライトが約 1 秒以上になり、期限予算も製品の式どおり 5,002ms に
 * なるため、停止の着地に十分な余裕が生まれる。期限の対象経路（通常 JPEG 撮影の
 * photoDeadline）は変わらない。
 *
 * ホストスクリプトなしでこの計装だけを実行すると GO が立たず失敗する（設計どおり。
 * 誤って通常実行されても合格にはならない）。
 */
@RunWith(AndroidJUnit4::class)
class PhotoDeadlineLateCallbackTest {

    @Test
    fun lateTerminalCallbackAfterDeadlineStillPublishes() {
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("photoDeadlineCase") != "true") {
            Log.i("CinematicP0", "PHOTO_DEADLINE_CASE_SKIPPED instrumentation argument photoDeadlineCase=true is required")
            return
        }
        shell("pm grant dev.cinematic.p0 android.permission.CAMERA")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            enterStillJpeg(scenario)
            if (!driveUntilCanCapture(scenario)) {
                throw AssertionError("Still path did not reach canCapture within the drive budget.\n" + diagnostics(scenario))
            }
            val captureExposureNs = readCaptureExposureNs(scenario)
            val captureMs = (captureExposureNs + 999_999L) / 1_000_000L
            val budgetFloorMs = 2_000L + 3L * maxOf(captureMs, 334L)
            Log.i(
                "CinematicP0",
                "PHOTO_DEADLINE_CASE_READY budgetFloorMs=" + budgetFloorMs +
                    " captureExposureMs=" + captureMs
            )
            if (!waitForGo(180_000)) {
                throw AssertionError(
                    "Host did not arm the camera-side stop (getprop debug.p0.deadline.go was not set to 1 within 180s). " +
                        "Run via run-photo-deadline-case-v6.ps1.\n" + diagnostics(scenario)
                )
            }
            shell("logcat -c")
            val captureStartMs = SystemClock.elapsedRealtime()
            scenario.onActivity { probeOf(it).capture() }
            waitUntil(180_000, 500, "CAPTURE_COMPLETE") { logcatText().contains("CAPTURE_COMPLETE") }
            val captureElapsedMs = SystemClock.elapsedRealtime() - captureStartMs
            val text = logcatText()
            val unknownCount = text.split("CAPTURE_RESULT_UNKNOWN").size - 1
            val issuedAt = text.indexOf("CAPTURE_SINGLE_ISSUED")
            val unknownAt = text.indexOf("CAPTURE_RESULT_UNKNOWN")
            val fileCallbackAt = text.indexOf("CAPTURE_FILE_CALLBACK")
            val completeAt = text.indexOf("CAPTURE_COMPLETE")
            assertTrue(
                "Expected the terminal callback to be delayed past the deadline budget floor (" + budgetFloorMs +
                    "ms) but the capture completed in " + captureElapsedMs + "ms.\n" + diagnostics(scenario) + "\n--- logcat ---\n" + text,
                captureElapsedMs >= budgetFloorMs
            )
            assertTrue(
                "Expected CAPTURE_RESULT_UNKNOWN exactly once but found " + unknownCount +
                    ".\n" + diagnostics(scenario) + "\n--- logcat ---\n" + text,
                unknownCount == 1
            )
            assertTrue(
                "Expected CAPTURE_RESULT_UNKNOWN to carry the deadline-transition marker.\n" + diagnostics(scenario) +
                    "\n--- logcat ---\n" + text,
                text.contains("CAPTURE_RESULT_UNKNOWN; no terminal callback")
            )
            assertTrue(
                "Expected order CAPTURE_SINGLE_ISSUED < CAPTURE_RESULT_UNKNOWN < CAPTURE_FILE_CALLBACK < CAPTURE_COMPLETE.\n" +
                    diagnostics(scenario) + "\n--- logcat ---\n" + text,
                issuedAt >= 0 && issuedAt < unknownAt && unknownAt < fileCallbackAt && fileCallbackAt < completeAt
            )
            assertTrue(
                "Expected the late terminal callback to publish a file (SAVED with uri=).\n" + diagnostics(scenario) +
                    "\n--- logcat ---\n" + text,
                text.lines().any { it.contains("SAVED") && it.contains("uri=") }
            )
            assertTrue(
                "Did not expect late-callback error handling after the deadline transition.\n" + diagnostics(scenario) +
                    "\n--- logcat ---\n" + text,
                !text.contains("CAPTURE_LATE_ERROR") && !text.contains("CAPTURE_LATE_CALLBACK_ERROR")
            )
        }
    }

    private fun probeOf(activity: MainActivity): CameraProbe {
        val field = MainActivity::class.java.getDeclaredField("probe")
        field.isAccessible = true
        return field.get(activity) as CameraProbe
    }

    /** STILL モードへ入り、JPEG を選び、bind の完了（busy でないこと）を待つ（v4 の実績手順）。 */
    private fun enterStillJpeg(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { probeOf(it).selectMode(CaptureMode.STILL) }
        waitUntil(30_000, 500, "STILL mode to become idle") {
            var still = false
            var busy = true
            var bound = false
            scenario.onActivity {
                val probe = probeOf(it)
                still = probe.mode == CaptureMode.STILL
                busy = probe.busy
                bound = probe.bound
            }
            still && !busy && bound
        }
        scenario.onActivity { probeOf(it).selectFormat(ImageCapture.OUTPUT_FORMAT_JPEG) }
        waitUntil(30_000, 500, "rebind after format selection") {
            var busy = true
            var bound = false
            scenario.onActivity {
                val probe = probeOf(it)
                busy = probe.busy
                bound = probe.bound
            }
            !busy && bound
        }
    }

    /**
     * UI と同じ入口（onCaptureClicked 相当のライブ制御）で still 経路を能動的に起動する。
     * stillExposure は手動露光 target が適用されたときにだけ生成されるため、ISO と
     * シャッターを選択して target を作る。あわせてシャッターは最長側を選ぶ（フライトと
     * 期限予算を製品の式の範囲で最大化するため）。canCapture は状態機械が「プレビュー
     * 受付・実測が新しく、単発が未発行」であることを要求するので、UNKNOWN へ遷移して
     * 固定されてしまった場合はモード往復で経路を作り直して再駆動する（v4 の実績手順）。
     */
    private fun driveUntilCanCapture(scenario: ActivityScenario<MainActivity>): Boolean {
        val driveStartMs = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - driveStartMs < 120_000) {
            ensureManualTarget(scenario)
            val windowStartMs = SystemClock.elapsedRealtime()
            var latched = false
            var ready = false
            while (SystemClock.elapsedRealtime() - windowStartMs < 30_000) {
                var canCapture = false
                var phase: StillExposurePhase? = null
                scenario.onActivity {
                    val state = probeOf(it).stillExposure
                    canCapture = state?.canCapture == true
                    phase = state?.phase
                }
                if (canCapture) {
                    ready = true
                    break
                }
                if (phase == StillExposurePhase.UNKNOWN) {
                    latched = true
                    break
                }
                Thread.sleep(500)
            }
            if (ready) return true
            Log.i(
                "CinematicP0",
                "PHOTO_DEADLINE_CASE_DRIVE_RETRY latchedUnknown=" + latched + "\n" + diagnostics(scenario)
            )
            resetStillPath(scenario)
        }
        return false
    }

    /** モードを CINE へ切り替えて戻すことで still 状態（UNKNOWN の固定を含む）を初期化する（v4 の実績手順）。 */
    private fun resetStillPath(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { probeOf(it).selectMode(CaptureMode.CINE) }
        waitUntil(30_000, 500, "CINE mode to become idle") {
            var cine = false
            var busy = true
            scenario.onActivity {
                val probe = probeOf(it)
                cine = probe.mode == CaptureMode.CINE
                busy = probe.busy
            }
            cine && !busy
        }
        enterStillJpeg(scenario)
    }

    private fun ensureManualTarget(scenario: ActivityScenario<MainActivity>) {
        val startMs = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startMs < 10_000) {
            var hasTarget = false
            var appliedCaptureNs = -1L
            var shutterIndex = -1
            var chosenShutterNs = -1L
            var isoIndex = -1
            scenario.onActivity {
                val probe = probeOf(it)
                val state = probe.stillExposure
                hasTarget = state != null
                appliedCaptureNs = state?.target?.plan?.capture?.exposureNs ?: -1L
                val shutters = probe.exposureChoices.shutter
                if (shutters.isNotEmpty()) {
                    shutterIndex = shutters.indices.maxByOrNull { i -> shutters[i].exposureNs } ?: -1
                    if (shutterIndex >= 0) chosenShutterNs = shutters[shutterIndex].exposureNs
                }
                val isoChoices = probe.exposureChoices.iso
                isoIndex = if (isoChoices.isEmpty()) -1 else isoChoices.size / 2
            }
            if (hasTarget && chosenShutterNs > 0 && appliedCaptureNs == chosenShutterNs) return
            if (shutterIndex >= 0) scenario.onActivity { probeOf(it).selectExposure(CaptureKey.SHUTTER, shutterIndex) }
            if (isoIndex >= 0) scenario.onActivity { probeOf(it).selectExposure(CaptureKey.ISO, isoIndex) }
            Thread.sleep(1_000)
        }
    }

    private fun readCaptureExposureNs(scenario: ActivityScenario<MainActivity>): Long {
        var captureNs = -1L
        scenario.onActivity {
            captureNs = probeOf(it).stillExposure?.target?.plan?.capture?.exposureNs ?: -1L
        }
        return captureNs
    }

    private fun waitForGo(timeoutMs: Long): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startMs < timeoutMs) {
            if (shell("getprop debug.p0.deadline.go").trim() == "1") return true
            Thread.sleep(200)
        }
        return false
    }

    private fun diagnostics(scenario: ActivityScenario<MainActivity>): String {
        val lines = mutableListOf<String>()
        scenario.onActivity {
            val probe = probeOf(it)
            lines += "manualBlockReason=" + probe.selectedReport?.manualBlockReason
            lines += "bound=" + probe.bound + " busy=" + probe.busy + " controlReady=" + probe.controlReady +
                " recordingBusy=" + probe.recordingBusy + " sharedSaveSupported=" + probe.sharedSaveSupported
            lines += "lastFailure=" + probe.lastFailure
            val state = probe.stillExposure
            if (state == null) {
                lines += "stillExposure=null (マニュアル露光の target が生成されていない)"
            } else {
                lines += "phase=" + state.phase + " detail=" + state.detail
                lines += "canCapture=" + state.canCapture + " canIssueCapture=" + state.canIssueCapture +
                    " ownsCapture=" + state.ownsCapture + " filesSaved=" + state.filesSaved
                lines += "target.plan.preview=" + state.target.plan.preview +
                    " target.plan.capture=" + state.target.plan.capture
                lines += "previewReceipt.phase=" + state.previewReceipt.phase +
                    " accepted=" + state.previewReceipt.accepted + " acceptedAtMs=" + state.previewReceipt.acceptedAtMs
                lines += "captureReceipt.phase=" + state.captureReceipt.phase +
                    " accepted=" + state.captureReceipt.accepted + " acceptedAtMs=" + state.captureReceipt.acceptedAtMs
                val frame = state.previewFrame
                lines += if (frame == null) "previewFrame=null"
                    else "previewFrame.requested=" + frame.requested + " actual=" + frame.actual +
                        " frame=" + frame.frame + " receivedAtMs=" + frame.receivedAtMs
            }
        }
        return lines.joinToString("\n")
    }

    private fun waitUntil(timeoutMs: Long, pollMs: Long, label: String, condition: () -> Boolean): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startMs < timeoutMs) {
            if (condition()) return true
            Thread.sleep(pollMs)
        }
        if (!condition()) Log.i("CinematicP0", "PHOTO_DEADLINE_CASE_WAIT_TIMEOUT label=" + label)
        return condition()
    }

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use {
            String(it.readBytes(), Charsets.UTF_8)
        }
    }

    private fun logcatText(): String = shell("logcat -d -s CinematicP0")
}
