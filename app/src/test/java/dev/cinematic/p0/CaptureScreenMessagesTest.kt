package dev.cinematic.p0

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class CaptureScreenMessagesTest {
    @Test fun recoveryPrecedesFailureAndActionEligibilityIsPreserved() {
        val result = captureMessages(captureRecovery = true, controlRecovery = true,
            captureFailed = true, thermalWarning = true, notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED))
        assertEquals("capture.recovery", result.center!!.fact)
        assertEquals(MessageAction.STOP_AND_RECOVER, result.center.primary!!.action)
        assertNull(result.banner)
        assertNull(result.toast)
        assertNull(captureMessages(controlRecovery = true).center!!.primary)
        assertEquals(MessageAction.RECONNECT,
            captureMessages(controlRecovery = true, canReconnect = true).center!!.primary!!.action)
    }

    @Test fun processingPrecedesWarningAndWarningsPrecedeToast() {
        assertEquals("capture.processing", captureMessages(phase = "処理中", thermalWarning = true).banner!!.fact)
        assertEquals("recording.thermal", captureMessages(thermalWarning = true,
            microphoneWarning = true, notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED)).banner!!.fact)
        assertNull(captureMessages(microphoneWarning = true, notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED)).toast)
    }

    @Test fun noticesRetainLifetimeOwnershipAndTone() {
        assertEquals(CaptureChromeTone.ACCEPTED, captureMessages(notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED)).toast!!.tone)
        for (hasDiagnostics in listOf(true, false)) {
            val accepted = completeEditorReceipt(CaptureEditor(epoch = 2).select(CaptureKey.FOCUS).sent(7),
                ControlReceipt(epoch = 2, sequence = 7, phase = ControlPhase.ACCEPTED), hasDiagnostics).notice!!
            assertEquals(CaptureChromeTone.ACCEPTED, captureMessages(notice = accepted).toast!!.tone)
        }
        assertEquals(CaptureChromeTone.NORMAL, captureMessages(notice = captureRotationNotice(false)).toast!!.tone)
    }

    @Test fun connectionCenterCanCoexistWithSeparateWarning() {
        val result = captureMessages(waitingForConnection = true, thermalWarning = true)
        assertEquals(MessageSlot.CENTER, result.center!!.slot)
        assertNotNull(result.banner)
    }
    @Test fun settingsNotesAreInlineAndApplyingReplacesBusy() {
        assertEquals("settings.busy", captureSettingsMessages(busy = true).inline.single().fact)
        val applying = captureSettingsMessages(busy = true, applying = "適用中")
        assertEquals("settings.applying", applying.inline.single().fact)
        assertEquals(CaptureChromeTone.WARNING, applying.inline.single().tone)
        assertEquals(ScreenMessages(), captureSettingsMessages())
    }
    @Test fun genericFailureUsesOnlyExistingDiagnosticPermission() {
        for (enabled in listOf(false, true)) {
            val fallback = captureFailureFallback(enabled)
            val banner = captureMessages(captureFailed = true, diagnosticsEnabled = enabled).banner!!
            assertEquals(MessageSlot.PROBLEM, fallback.slot)
            assertNull(fallback.secondary)
            assertEquals(MessageSlot.BANNER, banner.slot)
            if (CAPTURE_DIAGNOSTICS_AVAILABLE) {
                assertEquals(MessageAction.OPEN_DIAGNOSTICS, fallback.primary!!.action)
                assertEquals(enabled, fallback.primary.enabled)
                assertEquals(MessageAction.OPEN_DIAGNOSTICS, banner.primary!!.action)
                assertEquals(enabled, banner.primary.enabled)
            } else {
                assertNull(fallback.primary)
                assertNull(banner.primary)
            }
        }
    }
    @Test fun latestRequestStatusMentionsDiagnosticsOnlyWhenDiagnosticsExist() {
        assertEquals("最新の指定 送信中。API受付値と実測は診断で確認", captureLatestRequestStatus("送信中", hasDiagnostics = true))
        assertEquals("最新の指定 送信中", captureLatestRequestStatus("送信中", hasDiagnostics = false))
        assertEquals(captureLatestRequestStatus("送信中", CAPTURE_DIAGNOSTICS_AVAILABLE), captureLatestRequestStatus("送信中"))
    }
    @Test fun toneComesFromEventAndNotTheWording() {
        assertEquals(CaptureChromeTone.NORMAL, captureMessages(notice = CaptureNotice("保存しました")).toast!!.tone)
        assertEquals(CaptureChromeTone.ACCEPTED,
            captureMessages(notice = CaptureNotice("別の完了文", CaptureChromeTone.ACCEPTED)).toast!!.tone)
    }

    @Test fun permissionUsesWarningProblemAndOnlyExistingPermissionAction() {
        val message = captureMessages(cameraPermissionMissing = true).center!!
        assertEquals(MessageSlot.PROBLEM, message.slot)
        assertEquals(CaptureChromeTone.WARNING, message.tone)
        assertEquals("カメラを使えません", message.title)
        assertEquals("カメラの許可が必要です。", message.body)
        assertEquals(MessageAction.GRANT_ACCESS, message.primary!!.action)
        assertEquals("カメラを許可", message.primary.label)
        assertNull(message.secondary)
    }

    @Test fun thermalFailureIsOnlyTheRecentRejectedPresentation() {
        val recent = captureMessages(thermalWarning = true, thermalRejected = true).banner!!
        assertEquals(CaptureChromeTone.FAILURE, recent.tone)
        assertEquals("端末が熱いため録画を開始できませんでした。温度が下がるまでお待ちください。", recent.body)
        assertEquals(CaptureChromeTone.WARNING, captureMessages(thermalWarning = true).banner!!.tone)
        assertNull(captureMessages().banner)
        assertNull(captureMessages(captureRecovery = true, thermalRejected = true).banner)
    }

    @Test fun failureAndWarningUseTheirDistinctDesignTokens() {
        assertEquals(CaptureDesign.Failed, captureChromeColor(CaptureChromeTone.FAILURE))
        assertEquals(CaptureDesign.Amber, captureChromeColor(CaptureChromeTone.WARNING))
        assertNotEquals(captureChromeColor(CaptureChromeTone.WARNING), captureChromeColor(CaptureChromeTone.FAILURE))
    }

    @Test fun rotationWaitingAndChangingTextAreNaturalAndNormal() {
        assertEquals("画面の向きに合わせて文字だけ回転します。", captureRotationNotice(false).text)
        assertEquals("画面の向きに合わせて文字だけ回転します。録画は続いています。", captureRotationNotice(true).text)
        for (recording in listOf(false, true)) assertEquals(CaptureChromeTone.NORMAL, captureRotationNotice(recording).tone)
        assertNull(captureWaitingNotice(true))
        assertEquals("撮影とプレビューの復帰を待っています。完了後に操作できます。", captureWaitingNotice(false)!!.text)
        assertEquals(CaptureChromeTone.NORMAL, captureWaitingNotice(false)!!.tone)
        assertEquals("設定を変更しています。", captureChangingMessage(emptyList()))
        assertEquals("ISO を変更しています。", captureChangingMessage(listOf("ISO")))
        assertEquals("ISO と SHUTTER を変更しています。", captureChangingMessage(listOf("ISO", "SHUTTER")))
        assertEquals("ISO、SHUTTER と WB を変更しています。", captureChangingMessage(listOf("ISO", "SHUTTER", "WB")))
    }
    @Test fun permissionRetainsProblemPriorityButDoesNotReplaceRecovery() {
        val permission = captureMessages(cameraPermissionMissing = true, captureFailed = true,
            phase = "処理中", notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED))
        assertEquals("camera.permission", permission.center!!.fact)
        assertNull(permission.banner)
        assertNull(permission.toast)
        assertEquals("capture.recovery", captureMessages(cameraPermissionMissing = true,
            captureRecovery = true).center!!.fact)
        assertEquals("controls.recovery", captureMessages(cameraPermissionMissing = true,
            controlRecovery = true).center!!.fact)
    }

    @Test fun recordingIsFilledWhileFailuresIncludingUnknownModeAreOutlined() {
        assertEquals(CaptureDesign.Recording, captureChipBackground(CaptureChromeTone.RECORDING))
        assertEquals(CaptureDesign.Ink, captureChipTextColor(
            CaptureStatusChip("recording", "REC", tone = CaptureChromeTone.RECORDING)))
        for (mode in listOf(false, true)) {
            val failed = CaptureStatusChip("failure", "不明", tone = CaptureChromeTone.FAILURE, mode = mode)
            assertEquals(androidx.compose.ui.graphics.Color.Transparent, captureChipBackground(failed.tone))
            assertEquals(CaptureDesign.Failed, captureChipTextColor(failed))
        }
    }

    @Test fun captureToastBottomPaddingTracksExposureLineAndDialHeightWithClearance() {
        assertEquals(1.dp, CaptureToastDialClearance)
        assertEquals(ExposureLineSpec.Height + ArcDialSpec.Height + 1.dp, captureToastBottomPadding())
        assertEquals(194.dp, captureToastBottomPadding())
        assertEquals(180.dp, captureToastBottomPadding(dialHeight = 115.dp))
        assertEquals(205.dp, captureToastBottomPadding(dialHeight = 140.dp))
        assertEquals(202.dp, captureToastBottomPadding(exposureLineHeight = 72.dp, dialHeight = 129.dp))
    }
}
