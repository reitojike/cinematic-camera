package dev.cinematic.p0.photoroll

import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.MessageControl
import dev.cinematic.p0.MessageProgress
import dev.cinematic.p0.MessageSlot
import dev.cinematic.p0.UiMessage
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceModelInstallPhase
import dev.cinematic.p0.face.FaceModelInstallState

/**
 * Guidance for a photo whose face detection is NOT_READY (the Play Services model is not downloaded yet).
 * The save stays blocked by the existing check until a re-detection is verified (design §5.2 rule 4, §9 J2);
 * this only offers the explicit model request and, once it finished, the explicit re-detection
 * (no automatic retry, design §5.2 rule 5). Other statuses (FAILED, NOT_RUN, verified) show nothing here.
 */
internal fun developFaceModelInstallMessage(
    faces: FaceAnalysisResult?,
    install: FaceModelInstallState,
    requestEnabled: Boolean,
    redetectEnabled: Boolean,
): UiMessage? {
    if (faces?.status != FaceAnalysisStatus.NOT_READY) return null
    return when (install.phase) {
        FaceModelInstallPhase.NOT_REQUESTED -> UiMessage(MessageSlot.BANNER, CaptureChromeTone.WARNING,
            "顔検出のモデルが端末にないため、JPEGを保存できません。モデルを取得すると保存できるようになります。",
            FaceModelInstallFact,
            primary = MessageControl(MessageAction.INSTALL_FACE_MODEL, "モデルを取得", requestEnabled,
                description = "顔検出のモデルを取得する（通信が必要です）"))
        FaceModelInstallPhase.INSTALLING -> UiMessage(MessageSlot.BANNER, CaptureChromeTone.WARNING,
            "顔検出のモデルを取得しています。", FaceModelInstallFact, inProgress = true,
            progress = MessageProgress(install.progress))
        FaceModelInstallPhase.INSTALLED -> UiMessage(MessageSlot.BANNER, CaptureChromeTone.WARNING,
            "顔検出のモデルを取得しました。顔を検出し直すと保存できるようになります。",
            FaceModelInstallFact,
            primary = MessageControl(MessageAction.REDETECT_FACES, "顔を検出し直す", redetectEnabled))
        FaceModelInstallPhase.FAILED -> UiMessage(MessageSlot.BANNER, CaptureChromeTone.FAILURE,
            "顔検出のモデルを取得できませんでした。通信できる状態で再試行してください。",
            FaceModelInstallFact,
            primary = MessageControl(MessageAction.INSTALL_FACE_MODEL, "再試行", requestEnabled,
                description = "顔検出のモデルの取得を再試行する"))
    }
}

internal const val FaceModelInstallFact = "faces.model_install"
