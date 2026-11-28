package dev.cinematic.p0

import android.content.ContentResolver
import android.net.Uri
import java.time.Instant

// Keep the original indentation across interpolated lines until the full snapshot is trimmed.
internal fun buildProbeReportSnapshot(
    diagnosticLines: String,
    cameraXReports: String,
    camera2Reports: String,
): String = """
            applicationId=${BuildConfig.APPLICATION_ID} version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE}$diagnosticLines
            CameraX capabilities:
            $cameraXReports
            Camera2 capabilities:
            $camera2Reports
        """.trimIndent()

internal fun writeProbeReport(
    resolver: ContentResolver,
    uri: Uri,
    snapshotAt: Instant,
    snapshot: String,
    log: ProbeLog,
): Long {
    val text = VerificationReport.render(snapshotAt, log.deviceInfo, snapshot, log.tail())
    return VerificationReport.write({ resolver.openOutputStream(uri, "w") }, text)
}
