package dev.cinematic.p0.rawcapture

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal sealed interface RawCaptureNotice {
    data class Prepared(val outputs: Map<RawOutput, OutputStream>) : RawCaptureNotice
    data class Received(val receipt: CaptureReceipt) : RawCaptureNotice
    data class Shared(val record: DngPublicationRecord, val interrupted: Boolean) : RawCaptureNotice
    data class Failed(val stage: String, val failure: Exception) : RawCaptureNotice
}
internal fun interface RawCaptureObserver { fun onNotice(ticket: RawCaptureTicket, notice: RawCaptureNotice) }

internal class RawCaptureTicket internal constructor(
    val id: String,
    internal val queueOwner: Any,
    internal val writer: RawHandoffAdmission.Blocker,
    observer: RawCaptureObserver?,
    internal val recovered: Boolean = false,
) {
    internal val initialRecovery = if (recovered) CompletableDeferred<Unit>() else null
    @Volatile internal var recoveryConfirmed = !recovered
    @Volatile internal var handoffCompletedHere = false
    internal val observer = WeakReference(observer)
    internal val serial = RawCaptureSerial()
    internal val writerReleased = AtomicBoolean(false)
    internal val retryQueued = AtomicBoolean(false)
    internal val unrecoverableRecorded = AtomicBoolean(false)
    @Volatile internal var session: RawCaptureSession? = null
    @Volatile internal var terminal = false
    @Volatile internal var interrupted = false
    @Volatile internal var unrecoverable = false
    @Volatile internal var interruptRetryNeeded = false
    @Volatile internal var retryCapExceeded = false
    internal var retryFailures = 0 // Ticket serial only.
    internal var notifiedRevision: Long? = null // Handoff worker only.

    internal fun shouldRetryInterrupt(): Boolean =
        terminal && interruptRetryNeeded && !retryCapExceeded &&
            (!unrecoverable || session?.hasUnreleasedWriters == true)
}

/** One process owner. No image buffers/Activity references; all file IO uses supplied executors. */
internal class RawCaptureQueue(
    private val root: File,
    private val sessionFactory: (String) -> RawCaptureSession,
    private val prepareIo: Executor,
    private val completionIo: Executor,
    private val handoffIo: Executor,
    private val main: Executor,
    private val report: (String) -> Unit = {},
    private val recoveryIo: Executor = prepareIo,
    private val reportsDirectory: File? = null,
    private val renderCleanup: PublishedRenderCleanup? = null,
    private val unrecoverableStorageFactory: ((String) -> AtomicJournalStorage)? = null,
    private val maxTerminalRetries: Int = DEFAULT_MAX_TERMINAL_RETRIES,
) {
    init {
        require(maxTerminalRetries >= 1) { "maxTerminalRetries must be positive" }
    }
    private val mutableIncompleteStorage = MutableStateFlow<CaptureFolderStats.Incomplete?>(null)
    val incompleteStorage = mutableIncompleteStorage.asStateFlow()
    private val admission = RawHandoffAdmission()
    private val background = admission.newBlocker()
    private val visibleOwners = mutableSetOf<CameraOwner>()
    private val ticketOwner = Any()
    private val tickets = ConcurrentHashMap<String, RawCaptureTicket>()
    // Keep IDs for recovery scans and cleanup, without retaining sessions or output handles.
    private val completedIds = ConcurrentHashMap.newKeySet<String>()
    private val initialScan = CompletableDeferred<Unit>()
    val dngExports = DngExports(root, admission, ::requestWork, awaitRecovery = { id ->
        // スキャンが登録を終えても、個別の復旧はまだ実行待ちの場合がある。
        initialScan.await()
        tickets[id]?.initialRecovery?.await()
    }) { id ->
        val ticket = tickets[id]
        when {
            id in completedIds || ticket?.handoffCompletedHere == true || ticket?.session?.handoffComplete == true -> ExportState.COMPLETE
            ticket == null || !ticket.exportIdle() || AndroidRenderedJpegOperation.hasOwner(root.parentFile!!.canonicalPath, id) -> ExportState.BUSY
            ticket.unrecoverable -> ExportState.UNRECOVERABLE
            else -> ExportState.IDLE
        }
    }
    private val requests = AtomicLong()
    private val scheduled = AtomicBoolean(false)
    private val scanScheduled = AtomicBoolean(false)
    private var held: Pair<RawCaptureTicket, RawHandoffAdmission.Attempt>? = null // Handoff worker only.

    internal class CameraOwner internal constructor(
        private val admission: RawHandoffAdmission,
        private val blocker: RawHandoffAdmission.Blocker,
        private val wake: () -> Unit,
        private val visibility: (CameraOwner, Boolean) -> Unit,
    ) {
        private var closed = false
        private var blockedValue = true
        @Synchronized fun foreground(visible: Boolean) { if (!closed) visibility(this, visible) }
        @Synchronized fun update(blocked: Boolean) {
            if (closed || blockedValue == blocked) return
            blockedValue = blocked
            admission.block(blocker, blocked)
            if (!blocked) wake()
        }
        @Synchronized fun close() {
            if (closed) return
            closed = true
            visibility(this, false)
            admission.remove(blocker)
            wake()
        }
    }
    fun newCameraOwner() = CameraOwner(admission, admission.newBlocker(), ::requestWork, ::visibility)
    private fun visibility(owner: CameraOwner, visible: Boolean) {
        synchronized(visibleOwners) {
            if (visible) visibleOwners.add(owner) else visibleOwners.remove(owner)
            admission.block(background, visibleOwners.isEmpty())
        }
        if (visible) requestWork()
    }

    fun prepare(id: String, expected: Set<RawOutput>, observer: RawCaptureObserver): RawCaptureTicket {
        requireCaptureId(id)
        require(RawOutput.DNG in expected)
        val ticket = RawCaptureTicket(id, ticketOwner, admission.newBlocker(), observer)
        if (!register(ticket)) {
            admission.remove(ticket.writer)
            throw IllegalArgumentException("Capture already owned")
        }
        ticket.serial.execute(prepareIo) {
            try {
                val session = sessionFactory(id).also { ticket.session = it }
                val outputs = session.prepare(expected)
                if (ticket.interrupted) interruptOnIo(ticket)
                else emit(ticket, RawCaptureNotice.Prepared(outputs))
            } catch (failure: Exception) {
                ticket.terminal = true
                ticket.interrupted = true
                val cleanupFailure = failure.suppressed.filterIsInstance<RawCaptureInterruptException>().firstOrNull()
                if (cleanupFailure != null) {
                    handleInterruptFailure(ticket, cleanupFailure, isRetry = false)
                } else if (ticket.session?.hasUnreleasedWriters == true) {
                    ticket.interruptRetryNeeded = true
                }
                releaseWriterIfClosed(ticket)
                emit(ticket, RawCaptureNotice.Failed("prepare", failure))
            }
        }
        return ticket
    }

    fun received(ticket: RawCaptureTicket, format: RawOutput) {
        owned(ticket)
        ticket.serial.execute(completionIo) {
            try {
                val receipt = requireNotNull(ticket.session).received(format)
                if (receipt.receivedBytes.keys == receipt.expectedFormats) {
                    ticket.terminal = true
                    releaseWriterIfClosed(ticket)
                }
                emit(ticket, RawCaptureNotice.Received(receipt))
                requestWork()
            } catch (failure: Exception) {
                ticket.interrupted = true
                ticket.terminal = true
                emit(ticket, RawCaptureNotice.Failed("receipt", failure))
                interruptOnIo(ticket)
            }
        }
    }

    /** UI may report request failure immediately; writer reservations remain until actual close. */
    fun interrupt(ticket: RawCaptureTicket, failure: Exception? = null) {
        owned(ticket)
        ticket.interrupted = true
        ticket.terminal = true
        if (failure != null) emit(ticket, RawCaptureNotice.Failed("capture", failure))
        ticket.serial.execute(completionIo) { interruptOnIo(ticket) }
    }

    fun onForeground() {
        // Retain existing live owners; only retry terminal tickets that still have pending close/recovery work.
        tickets.values.filter { it.shouldRetryInterrupt() }.forEach { ticket ->
            if (ticket.retryQueued.compareAndSet(false, true)) {
                ticket.serial.execute(completionIo) {
                    try { retryTerminalOnIo(ticket) }
                    finally { ticket.retryQueued.set(false) }
                }
            }
        }
        if (!scanScheduled.compareAndSet(false, true)) return
        recoveryIo.execute {
            try {
                val directories = if (Files.notExists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) emptyArray()
                else root.listFiles() ?: throw IOException("Capture root unavailable")
                val scanned = mutableListOf<File>()
                directories.forEach { directory ->
                    if (!directory.name.matches(Regex("[A-Za-z0-9_-]{1,64}")) ||
                        !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
                    scanned.add(directory)
                    val ticket = RawCaptureTicket(directory.name, ticketOwner, admission.newBlocker(), null, recovered = true)
                    if (!register(ticket)) {
                        admission.remove(ticket.writer)
                        return@forEach
                    }
                    ticket.serial.execute(recoveryIo) {
                        try { recoverDirectoryOnIo(ticket, isRetry = false) }
                        finally { ticket.initialRecovery?.complete(Unit) }
                    }
                }
                reportsDirectory?.let { reports ->
                    recoveryIo.execute {
                        renderCleanup?.let { cleanup ->
                            try {
                                report(cleanup.collect(scanned, ::confirmedHandoffComplete, ::captureIdle).logLine())
                            } catch (_: Exception) {
                                report("RAW_RENDER_CLEANUP unavailable=true")
                            }
                        }
                        // Same single-thread recoveryIo: every directory's recovery task above was queued
                        // before this one, so restarted tickets already carry the marker-derived flag.
                        val line = try {
                            val stats = CaptureFolderStats.collect(
                                scanned,
                                reports,
                                handoffComplete = { directory ->
                                    val ticket = tickets[directory.name]
                                    directory.name in completedIds ||
                                        ticket?.handoffCompletedHere == true || ticket?.session?.handoffComplete == true
                                },
                                unrecoverable = ::isUnrecoverableFolder,
                            )
                            mutableIncompleteStorage.value = stats.incomplete()
                            stats.logLine()
                        } catch (_: Exception) {
                            mutableIncompleteStorage.value = null
                            "RAW_FOLDER_STATS unavailable=true"
                        }
                        report(line)
                    }
                }
            } catch (failure: Exception) {
                report("RAW_SCAN_HELD type=${failure.javaClass.simpleName}")
                mutableIncompleteStorage.value = null
                if (reportsDirectory != null) report("RAW_FOLDER_STATS unavailable=true")
            } finally {
                // スキャン失敗でも待機を解除し、所有者不明なら既存の照合で拒否する。
                initialScan.complete(Unit)
                scanScheduled.set(false)
                requestWork()
            }
        }
    }

    /** Read-only: the in-process flag, or a marker file left by an earlier process (even if unreadable now). */
    private fun isUnrecoverableFolder(directory: File): Boolean =
        tickets[directory.name]?.unrecoverable == true ||
            Files.isRegularFile(File(directory, CaptureJournalFile.UNRECOVERABLE.fileName).toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun captureIdle(id: String): Boolean {
        val ticket = tickets[id] ?: return id in completedIds && !isUnrecoverableFolder(File(root, id))
        return ticket.terminal && !ticket.unrecoverable && ticket.writerReleased.get() && ticket.recoveryConfirmed &&
            ticket.session?.hasUnreleasedHandoffResources == false
    }

    private fun confirmedHandoffComplete(id: String): Boolean {
        val ticket = tickets[id]
        if (id !in completedIds && ticket?.handoffCompletedHere != true && ticket?.session?.handoffComplete != true) return false
        if (isUnrecoverableFolder(File(root, id))) return false
        return try {
            DngPublicationJournal(id, ReadOnlyCaptureJournal(root, id, CaptureJournalFile.DNG_PUBLICATION))
                .read()?.phase.isHandoffComplete()
        } catch (_: Exception) {
            false
        }
    }

    private fun recoverDirectoryOnIo(ticket: RawCaptureTicket, isRetry: Boolean) {
        if (isRetry && !ticket.shouldRetryInterrupt()) return
        try {
            val existingUnrecoverable = unrecoverableJournal(ticket.id)?.read()
            if (existingUnrecoverable != null) {
                ticket.unrecoverable = true
                ticket.unrecoverableRecorded.set(true)
                ticket.interruptRetryNeeded = false
                ticket.retryFailures = 0
                ticket.terminal = true
                report(unrecoverableLogLine("RAW_RECOVERY_SKIPPED_UNRECOVERABLE", existingUnrecoverable))
                return
            }
            val session = ticket.session ?: sessionFactory(ticket.id).also { ticket.session = it }
            session.recoverAfterProcessDeath()
            ticket.recoveryConfirmed = true
            ticket.interruptRetryNeeded = false
            ticket.retryFailures = 0
            ticket.terminal = true
        } catch (failure: Exception) {
            ticket.terminal = true
            val failureType = failureTypeName(failure)
            report("RAW_RECOVERY_HELD source=recovery capture=${ticket.id} type=$failureType")
            handleRecoveryFailure(ticket, failure, failureType, isRetry)
        } finally { releaseWriterIfClosed(ticket); requestWork() }
    }

    private fun retryTerminalOnIo(ticket: RawCaptureTicket) {
        if (!ticket.shouldRetryInterrupt()) return
        if (ticket.recovered && ticket.session == null) {
            recoverDirectoryOnIo(ticket, isRetry = true)
            return
        }
        interruptOnIo(ticket, isRetry = true)
    }

    private fun interruptOnIo(ticket: RawCaptureTicket, isRetry: Boolean = false) {
        if (isRetry && !ticket.shouldRetryInterrupt()) return
        try {
            ticket.session?.interruptAndCloseWriters()
            ticket.retryFailures = 0
            ticket.interruptRetryNeeded = false
            if (ticket.recovered) ticket.recoveryConfirmed = true
        } catch (failure: Exception) {
            // Late camera callbacks can still surface journal failures after handoff.
            if (ticket.handoffCompletedHere) tickets.putIfAbsent(ticket.id, ticket)
            handleInterruptFailure(ticket, failure, isRetry)
        } finally { releaseWriterIfClosed(ticket); requestWork() }
    }

    private fun handleRecoveryFailure(
        ticket: RawCaptureTicket,
        failure: Exception,
        failureType: String,
        isRetry: Boolean,
    ) {
        if (failure is UnrecoverableCaptureException) {
            markUnrecoverable(
                ticket,
                UnrecoverableCaptureRecord(
                    captureId = ticket.id,
                    reason = failure.reason,
                    source = UnrecoverableCaptureSource.RECOVERY,
                    side = UnrecoverableCaptureSide.JOURNAL,
                    failureType = failureType,
                    retryCount = ticket.retryFailures,
                ),
            )
            ticket.interruptRetryNeeded = false
            return
        }
        if (isRetry) {
            ticket.retryFailures++
            if (ticket.retryFailures >= maxTerminalRetries) {
                ticket.retryCapExceeded = true
                ticket.interruptRetryNeeded = false
                markUnrecoverable(
                    ticket,
                    UnrecoverableCaptureRecord(
                        captureId = ticket.id,
                        reason = UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED,
                        source = UnrecoverableCaptureSource.RECOVERY,
                        side = UnrecoverableCaptureSide.JOURNAL,
                        failureType = failureType,
                        retryCount = ticket.retryFailures,
                    ),
                )
                return
            }
        }
        ticket.interruptRetryNeeded = true
    }

    private fun handleInterruptFailure(ticket: RawCaptureTicket, failure: Exception, isRetry: Boolean) {
        val interruption = failure as? RawCaptureInterruptException
        val original = interruption?.cause ?: failure
        if (original !is Exception) throw original
        val source = if (ticket.recovered) UnrecoverableCaptureSource.RECOVERY else UnrecoverableCaptureSource.CAPTURE
        val side = when (interruption?.journalSide) {
            true -> UnrecoverableCaptureSide.JOURNAL
            false -> UnrecoverableCaptureSide.WRITER
            null -> UnrecoverableCaptureSide.UNKNOWN
        }
        val failureType = failureTypeName(original)
        report("RAW_WRITER_HELD source=${source.tag} side=${side.tag} capture=${ticket.id} type=$failureType")

        val hasUnreleasedWriters = ticket.session?.hasUnreleasedWriters == true
        if (side == UnrecoverableCaptureSide.JOURNAL && original is UnrecoverableCaptureException) {
            markUnrecoverable(
                ticket,
                UnrecoverableCaptureRecord(
                    captureId = ticket.id,
                    reason = original.reason,
                    source = source,
                    side = side,
                    failureType = failureType,
                    retryCount = ticket.retryFailures,
                ),
            )
            if (!hasUnreleasedWriters) {
                ticket.interruptRetryNeeded = false
                return
            }
        }

        if (isRetry) {
            ticket.retryFailures++
            if (ticket.retryFailures >= maxTerminalRetries) {
                ticket.retryCapExceeded = true
                ticket.interruptRetryNeeded = false
                if (side == UnrecoverableCaptureSide.JOURNAL && !hasUnreleasedWriters) {
                    markUnrecoverable(
                        ticket,
                        UnrecoverableCaptureRecord(
                            captureId = ticket.id,
                            reason = UnrecoverableCaptureReason.RETRY_CAP_EXCEEDED,
                            source = source,
                            side = side,
                            failureType = failureType,
                            retryCount = ticket.retryFailures,
                        ),
                    )
                } else {
                    report(
                        "RAW_WRITER_RETRY_CAP source=${source.tag} side=${side.tag}" +
                            " capture=${ticket.id} type=$failureType retries=${ticket.retryFailures}",
                    )
                }
                return
            }
        }
        ticket.interruptRetryNeeded = true
    }

    private fun markUnrecoverable(ticket: RawCaptureTicket, record: UnrecoverableCaptureRecord) {
        ticket.unrecoverable = true
        if (!ticket.unrecoverableRecorded.compareAndSet(false, true)) return
        val directory = File(root, ticket.id)
        if (Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            unrecoverableJournal(ticket.id)?.let { journal ->
                try {
                    journal.record(record)
                } catch (failure: Exception) {
                    report("RAW_UNRECOVERABLE_RECORD_FAILED capture=${ticket.id} type=${failure.javaClass.simpleName}")
                }
            }
        }
        report(unrecoverableLogLine("RAW_RECOVERY_UNRECOVERABLE", record))
    }

    private fun unrecoverableJournal(id: String): UnrecoverableCaptureJournal? =
        unrecoverableStorageFactory?.let { factory -> UnrecoverableCaptureJournal(id, factory(id)) }

    private fun failureTypeName(failure: Exception): String {
        val target = if (failure is UnrecoverableCaptureException) failure.cause ?: failure else failure
        return UnrecoverableCaptureRecord.sanitizeFailureType(target)
    }

    private fun unrecoverableLogLine(tag: String, record: UnrecoverableCaptureRecord): String =
        "$tag source=${record.source.tag} side=${record.side.tag} capture=${record.captureId}" +
            " reason=${record.reason.tag} type=${record.failureType} retries=${record.retryCount}"
    private fun releaseWriterIfClosed(ticket: RawCaptureTicket) {
        if (ticket.session?.hasUnreleasedWriters != true && ticket.writerReleased.compareAndSet(false, true)) {
            admission.remove(ticket.writer)
        }
    }
    private fun register(ticket: RawCaptureTicket): Boolean =
        tickets.compute(ticket.id) { id, current -> current ?: ticket.takeUnless { id in completedIds } } === ticket

    private fun owned(ticket: RawCaptureTicket) {
        require(ticket.queueOwner === ticketOwner &&
            (ticket.handoffCompletedHere || tickets[ticket.id] === ticket)) { "Foreign capture owner" }
    }

    private fun retireCompleted(ticket: RawCaptureTicket) {
        // Serialize with pending receipt/interrupt work. The main executor owns any queued notice.
        ticket.serial.execute(completionIo) {
            if (ticket.unrecoverable || ticket.interruptRetryNeeded || ticket.session?.hasUnreleasedWriters != false) return@execute
            tickets.computeIfPresent(ticket.id) { id, current ->
                if (current !== ticket) current
                else {
                    completedIds.add(id)
                    null
                }
            }
        }
    }

    private fun emit(ticket: RawCaptureTicket, notice: RawCaptureNotice) {
        main.execute {
            val observer = ticket.observer.get()
            if (observer != null) observer.onNotice(ticket, notice)
            else if (notice is RawCaptureNotice.Prepared) interrupt(ticket)
        }
    }
    private fun requestWork() { requests.incrementAndGet(); scheduleWorker() }
    private fun scheduleWorker() {
        if (!scheduled.compareAndSet(false, true)) return
        handoffIo.execute {
            val requested = requests.get()
            try { runHandoffs() }
            finally {
                scheduled.set(false)
                if (requests.get() != requested) scheduleWorker()
            }
        }
    }
    private fun runHandoffs() {
        held?.let { (ticket, attempt) ->
            val session = requireNotNull(ticket.session)
            try { session.releaseHandoffResources() }
            catch (failure: Exception) { report("RAW_RESOURCE_HELD type=${failure.javaClass.simpleName}") }
            if (session.hasUnreleasedHandoffResources) return
            admission.completeAfterResourcesClosed(attempt)
            held = null
        }
        for (ticket in tickets.values) {
            if (!ticket.terminal || ticket.unrecoverable || !ticket.recoveryConfirmed || !ticket.writerReleased.get()) continue
            val session = ticket.session ?: continue
            if (ticket.handoffCompletedHere || (ticket.recovered && session.handoffComplete)) {
                if (!ticket.interruptRetryNeeded) retireCompleted(ticket)
                continue
            }
            val attempt = admission.tryStart() ?: return
            try {
                val record = session.advanceHandoff { admission.shouldStop(attempt) }
                if (record != null && ticket.notifiedRevision != record.revision) {
                    report("RAW_HANDOFF phase=${record.phase}")
                    emit(ticket, RawCaptureNotice.Shared(record, ticket.interrupted))
                    ticket.notifiedRevision = record.revision
                }
                if (record?.phase.isHandoffComplete()) ticket.handoffCompletedHere = true
            } catch (_: DngVerificationStopped) { /* Latched stop; resume only on a later wake-up. */ }
            catch (failure: Exception) {
                emit(ticket, RawCaptureNotice.Failed("shared", failure))
                if (failure is UnrecoverableCaptureException &&
                    !session.hasUnreleasedHandoffResources && !session.hasUnreleasedWriters
                ) {
                    ticket.unrecoverable = true
                    ticket.interruptRetryNeeded = false
                    val record = UnrecoverableCaptureRecord(
                        captureId = ticket.id,
                        reason = failure.reason,
                        source = UnrecoverableCaptureSource.HANDOFF,
                        side = UnrecoverableCaptureSide.JOURNAL,
                        failureType = failureTypeName(failure),
                        retryCount = 0,
                    )
                    ticket.serial.execute(completionIo) { markUnrecoverable(ticket, record) }
                }
            }
            finally {
                if (session.hasUnreleasedHandoffResources) held = ticket to attempt
                else admission.completeAfterResourcesClosed(attempt)
            }
            if (held != null) return
            if (ticket.handoffCompletedHere) retireCompleted(ticket)
        }
    }

    companion object {
        /**
         * Conservative cap on foreground retries for a terminal ticket whose interruption/recovery
         * keeps failing without a deterministic unrecoverable cause.
         * Each retry corresponds to a distinct foreground transition (not a tight loop), so 5 retries
         * preserve recovery for transient IO or concurrency conflicts while bounding repeated failures.
         */
        const val DEFAULT_MAX_TERMINAL_RETRIES = 5
    }
}

/** Serializes each capture without allowing a blocked close to occupy the preparation executor. */
internal class RawCaptureSerial {
    private data class Work(val executor: Executor, val action: () -> Unit)
    private val queue = ArrayDeque<Work>()
    private var running = false
    fun execute(executor: Executor, action: () -> Unit) {
        val start = synchronized(this) {
            queue.addLast(Work(executor, action))
            if (running) false else { running = true; true }
        }
        if (start) dispatch()
    }
    private fun dispatch() {
        val next = synchronized(this) {
            if (queue.isEmpty()) { running = false; null } else queue.removeFirst()
        } ?: return
        next.executor.execute { try { next.action() } finally { dispatch() } }
    }
}
