package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualDevelopBlocker
import dev.cinematic.p0.rawcapture.ManualDevelopConditions
import dev.cinematic.p0.rawcapture.ManualDevelopPolicy

/** Explain the actual admission blockers without changing the shared fail-closed policy. */
internal fun photoRollAdmissionFailure(observed: ManualDevelopConditions, preview: Boolean = false): String? {
    val conditions = if (preview) ManualDevelopPolicy.previewConditions(observed) else observed
    val blockers = ManualDevelopPolicy.blockers(conditions)
    if (blockers.isEmpty()) return null
    val reasons = blockers.map { when (it) {
        ManualDevelopBlocker.FOREGROUND -> "編集画面が前面にありません"
        ManualDevelopBlocker.CAMERA_SESSION -> if (conditions.cameraSessionInUse == true)
            "カメラが使用中、または撮影処理が継続中です" else "カメラの解放状態を確認できません"
        ManualDevelopBlocker.RECORDING_OR_FINALIZING -> if (conditions.recordingOrFinalizing == true)
            "録画または終了処理中です" else "録画の終了状態を確認できません"
        ManualDevelopBlocker.REBIND -> if (conditions.rebindInProgress == true)
            "カメラを再接続しています" else "カメラの再接続状態を確認できません"
        ManualDevelopBlocker.THERMAL -> if (conditions.thermalAllowed == false)
            "端末が高温です。冷めるまでお待ちください" else "端末の温度状態を確認できません"
        ManualDevelopBlocker.STORAGE -> if (conditions.storageAllowed == false)
            "作業用の空き容量が不足しています" else "作業用の空き容量を確認できません"
        ManualDevelopBlocker.RENDERER -> "現像処理を利用できません"
        ManualDevelopBlocker.MEMORY -> if (conditions.memoryBudgetConfirmed == false)
            "現像に必要な空きメモリが不足しています" else "現像に必要な空きメモリを確認できません"
    } }
    return "現像を開始できません。" + reasons.joinToString("。") + "。状態を確認して再試行してください"
}
