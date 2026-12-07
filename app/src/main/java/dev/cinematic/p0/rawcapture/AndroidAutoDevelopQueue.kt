package dev.cinematic.p0.rawcapture

import android.content.Context
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture

/** One process owner of the serial develop IO. It runs the cold-process startup task first. */
@RequiresApi(29)
internal object AndroidAutoDevelopQueue {
    private var owner: AutoDevelopQueue? = null
    private lateinit var startup: CompletableFuture<Unit>
    @Synchronized fun get(context: Context): AutoDevelopQueue = owner ?: create(context.applicationContext).also { owner = it }

    /** GPU input waits only for cold recovery, never for later exports on the save queue. */
    @Synchronized fun startupCompletion(context: Context): CompletableFuture<Unit> {
        get(context)
        return startup
    }

    /** Cold-process IO before any other queue work. No develop journal (auto-develop.bin, manual-request.bin of
     * the retired 1024 path) is read or restored; leftover files from removed paths stay untouched on disk. */
    internal fun startupTask(noBackupFilesDir: File) {
        Original24ScratchRecovery.product(noBackupFilesDir)
    }

    private fun create(context: Context): AutoDevelopQueue =
        AutoDevelopQueue(Executors.newSingleThreadExecutor { command ->
            Thread(command, "auto-develop").apply { priority = Thread.MIN_PRIORITY }
        }, DevelopExecution.coordinator).also { queue ->
            // First task on the existing IO owner, ahead of manual-original saves. Failure retains this owner.
            startup = queue.restore { startupTask(context.noBackupFilesDir) }
                .whenComplete { _, failure ->
                    if (failure != null) Log.w("CinematicRaw", "DEVELOP_STARTUP_HELD type=${failure.javaClass.simpleName}")
                }
            DevelopExecution.attach(queue)
        }
}
