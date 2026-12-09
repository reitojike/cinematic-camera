package dev.cinematic.p0

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors

class ProbeLog(context: Context) {
    val file = File(context.filesDir, "reports/p0-${System.currentTimeMillis()}.txt")
    val deviceInfo = "DEVICE manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} Android=${Build.VERSION.RELEASE} SDK=${Build.VERSION.SDK_INT} build=${Build.DISPLAY} fingerprint=${Build.FINGERPRINT} app=${BuildConfig.VERSION_NAME} CameraX=${BuildConfig.CAMERAX_VERSION}"
    @Volatile var onLine: (String) -> Unit = {}

    init {
        executor.execute { prepareReports() }
        write(deviceInfo)
    }

    fun tail(): LogTail = executor.submit<LogTail> {
        VerificationReport.readTail(file)
    }.get()

    @Synchronized fun write(message: String) {
        val line = "${Instant.now()} $message"
        val notify = onLine
        executor.execute {
            Log.i("CinematicP0", line)
            val notification = try {
                file.appendText("$line\n")
                line
            } catch (e: Exception) {
                Log.e("CinematicP0", "Report write failed: ${e.javaClass.simpleName}")
                "ERROR Report write failed: ${e.javaClass.simpleName}\n$line"
            }
            notify(notification)
        }
    }

    private fun prepareReports() {
        val directory = checkNotNull(file.parentFile)
        try {
            directory.mkdirs()
            directory.listFiles()
                .orEmpty()
                .filter { it != file && it.isFile && reportName.matches(it.name) }
                .sortedByDescending { it.name.removePrefix("p0-").removeSuffix(".txt").toLongOrNull() }
                .drop(MAX_REPORTS - 1)
                .forEach {
                    if (!it.delete()) Log.w("CinematicP0", "Old report could not be deleted")
                }
        } catch (e: SecurityException) {
            Log.w("CinematicP0", "Report directory preparation failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val MAX_REPORTS = 10
        val reportName = Regex("""p0-[0-9]+\.txt""")
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "ProbeLog") }
    }
}
