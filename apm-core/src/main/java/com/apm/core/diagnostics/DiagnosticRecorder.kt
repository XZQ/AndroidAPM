package com.apm.core.diagnostics

import android.util.Log
import com.apm.core.ApmClock
import com.apm.core.ApmExecutors
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Non-blocking diagnostic recorder backed by a memory ring and an independent file writer.
 */
internal class DiagnosticRecorder(
    /** Validated resource and privacy configuration. */
    private val config: DiagnosticsConfig,
    /** Android process identity included in every record. */
    private val processName: String,
    /** SDK session identity included in every record. */
    private val sessionId: String,
    /** Independent persistent store. */
    private val store: DiagnosticStore,
    /** Monotonic time source used by retry scheduling. */
    private val clockMs: () -> Long = ApmClock::monotonicTimeMillis,
    /** Interruptible wait used during file-sink cooldown. */
    private val retryWait: (Long) -> Unit = Thread::sleep
) {

    /** Monotonic record sequence. */
    private val sequence = AtomicLong(0L)
    /** Bounded persistence queue. */
    private val queue = ArrayBlockingQueue<SizedEntry>(config.writerQueueCapacity)
    /** Short lock protecting queue admission, byte accounting, and idle-writer wakeups. */
    private val queueLock = ReentrantLock()
    /** Signalled when an entry enters [queue] or [running] transitions to false. */
    private val queueAvailable = queueLock.newCondition()
    /** Encoded bytes currently waiting in [queue]. */
    private val queueBytes = AtomicLong(0L)
    /** In-memory newest-record ring. */
    private val memory = ArrayDeque<SizedEntry>(config.memoryRecordLimit)
    /** Encoded bytes currently retained in [memory]. */
    private var memoryBytes = 0L
    /** Short memory-ring lock. */
    private val memoryLock = Any()
    /** Lock guarding settled-write signalling for bounded flush calls. */
    private val pendingLock = ReentrantLock()
    /** Signalled whenever an accepted record settles; awaits happen under [pendingLock]. */
    private val pendingSettled = pendingLock.newCondition()
    /** Records accepted into the queue but not settled by the writer. */
    private val pendingWrites = AtomicLong(0L)
    /** Whether new records may enter the file queue. */
    private val accepting = AtomicBoolean(true)
    /** Whether the writer loop should continue. */
    private val running = AtomicBoolean(true)
    /** Queue-pressure or closed-writer record losses. */
    private val droppedRecords = AtomicLong(0L)
    /** File-sink failures. */
    private val writeFailures = AtomicLong(0L)
    /** Persisted-journal read failures. */
    private val readFailures = AtomicLong(0L)
    /** Current corrupt persisted-line count observed during a read. */
    private val corruptRecords = AtomicLong(0L)
    /** Current file-sink health. */
    private val fileSinkHealthy = AtomicBoolean(true)
    /** Last sanitized file-sink failure. */
    private val lastFailure = AtomicReference<String?>(null)
    /** Earliest monotonic time at which file writes may be retried. */
    private val nextFileRetryAtMs = AtomicLong(0L)
    /** Cached retained disk bytes; status reads never traverse the filesystem. */
    private val retainedBytes = AtomicLong(0L)

    init {
        try {
            retainedBytes.set(store.retainedBytes())
        } catch (error: Exception) {
            // Construction remains available in memory when existing journals cannot be inspected.
            noteReadFailure(error)
        }
    }

    /** Dedicated low-priority diagnostics writer. */
    private val writerThread = ApmExecutors.startThread(
        name = WRITER_THREAD_NAME,
        priority = ApmExecutors.PRIORITY_BACKGROUND,
        block = Runnable(::writerLoop)
    )

    /**
     * Records one diagnostic without waiting for file IO or queue capacity.
     *
     * @param level diagnostic severity
     * @param component SDK component
     * @param code stable error code when available
     * @param message controlled SDK message
     * @param error optional throwable
     */
    fun record(
        level: DiagnosticLevel,
        component: String,
        code: String?,
        message: String,
        error: Throwable?
    ) {
        val throwable = DiagnosticSanitizer.sanitizeThrowable(error, config.includeStackTraces)
        val entry = DiagnosticEntry(
            sequence = sequence.incrementAndGet(),
            timestampMs = ApmClock.wallTimeMillis(),
            sessionId = sessionId,
            level = level,
            component = DiagnosticSanitizer.sanitizeMessage(component),
            code = code?.let(DiagnosticSanitizer::sanitizeMessage),
            message = DiagnosticSanitizer.sanitizeMessage(message),
            processName = processName,
            threadName = Thread.currentThread().name,
            exceptionClass = throwable.className,
            exceptionMessage = throwable.message,
            stackTrace = throwable.stackTrace,
            stackHash = throwable.stackHash
        )
        // Encode once: the same JSONL line feeds both byte accounting and the file sink.
        val encodedLine = DiagnosticJsonCodec.encode(entry) + NEWLINE
        val sizedEntry = SizedEntry(entry, encodedLine, encodedLine.toByteArray(Charsets.UTF_8).size.toLong())
        addToMemory(sizedEntry)
        if (!accepting.get()) {
            // A stopped runtime preserves memory evidence but cannot promise persistence.
            droppedRecords.incrementAndGet()
            return
        }
        enqueue(sizedEntry)
    }

    /** Returns a newest-first snapshot merged from persisted and in-memory evidence. */
    fun snapshot(limit: Int): List<DiagnosticEntry> {
        val boundedLimit = limit.coerceIn(1, config.memoryRecordLimit)
        val memorySnapshot = memorySnapshot()
        val persisted = try {
            store.readAll().also { read -> corruptRecords.set(read.corruptRecords) }.entries
        } catch (error: Exception) {
            // Snapshot remains useful from memory when persisted reads are unavailable.
            noteReadFailure(error)
            emptyList()
        }
        return (persisted + memorySnapshot)
            .distinctBy { entry -> Triple(entry.processName, entry.sessionId, entry.sequence) }
            .sortedWith(compareBy<DiagnosticEntry> { entry -> entry.timestampMs }.thenBy { entry -> entry.sequence })
            .takeLast(boundedLimit)
            .asReversed()
    }

    /** Returns a stable oldest-first copy of current memory evidence. */
    internal fun memorySnapshot(): List<DiagnosticEntry> {
        return synchronized(memoryLock) { memory.map(SizedEntry::entry) }
    }

    /** Reads persisted entries through this recorder's synchronized store handle. */
    internal fun readPersisted(): DiagnosticReadResult = store.readAll()

    /** Returns current diagnostics health without throwing into the host application. */
    fun status(): DiagnosticStatus {
        val currentMemoryBytes = synchronized(memoryLock) { memoryBytes }
        return DiagnosticStatus(
            enabled = true,
            fileSinkHealthy = fileSinkHealthy.get(),
            queueDepth = queue.size,
            queueBytes = queueBytes.get(),
            memoryBytes = currentMemoryBytes,
            retainedBytes = retainedBytes.get(),
            droppedRecords = droppedRecords.get(),
            writeFailures = writeFailures.get(),
            readFailures = readFailures.get(),
            corruptRecords = corruptRecords.get(),
            lastFailure = lastFailure.get()
        )
    }

    /**
     * Waits for accepted records to settle, bounded by [timeoutMs].
     * Never throws: an interrupted caller gets `false` with the interrupt flag restored, so a
     * stopping thread cannot abort [shutdown] or an explicit export halfway.
     */
    fun flush(timeoutMs: Long): Boolean {
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        val deadline = ApmClock.monotonicTimeNanos() + timeoutNanos
        return try {
            pendingLock.withLock {
                while (pendingWrites.get() > 0L) {
                    val remainingNanos = deadline - ApmClock.monotonicTimeNanos()
                    if (remainingNanos <= 0L) {
                        return false
                    }
                    pendingSettled.awaitNanos(remainingNanos.coerceAtLeast(1L))
                }
            }
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Flushes accepted records and exports a controlled ZIP package. */
    fun exportTo(target: File): DiagnosticExportResult {
        flush(EXPLICIT_OPERATION_FLUSH_TIMEOUT_MS)
        return try {
            store.exportTo(target, status())
        } catch (error: Exception) {
            // Custom stores must follow the same failure-as-data contract as DiagnosticFileStore.
            noteWriteFailure(error)
            DiagnosticExportResult(
                success = false,
                file = null,
                exportedRecords = 0,
                errorMessage = DiagnosticSanitizer.sanitizeMessage(error.message ?: error.javaClass.name)
            )
        }
    }

    /** Clears persisted and in-memory records after a bounded writer flush. */
    fun clear(): Boolean {
        flush(EXPLICIT_OPERATION_FLUSH_TIMEOUT_MS)
        // Drain any remaining queued records (for example while the writer is in disk-error cooldown)
        // so pre-clear entries cannot resurrect on disk after cooldown expires.
        val drainedCount = drainQueuedLocked()
        if (drainedCount > 0) {
            settlePendingWrites(drainedCount)
        }
        val cleared = try {
            store.clear()
        } catch (error: Exception) {
            handleWriteFailure(error)
            false
        }
        if (cleared) {
            synchronized(memoryLock) {
                memory.clear()
                memoryBytes = 0L
            }
            retainedBytes.set(0L)
            corruptRecords.set(0L)
        }
        return cleared
    }

    /** Stops file acceptance and drains the writer within a fixed host-safe bound. */
    fun shutdown() {
        // Flip accepting under queueLock so no concurrent producer can slip into queue after flush().
        val shouldShutdown = queueLock.withLock {
            accepting.getAndSet(false)
        }
        if (!shouldShutdown) {
            return
        }
        flush(SHUTDOWN_TIMEOUT_MS)
        running.set(false)
        // Wake idle condition waiters cleanly and interrupt any active file-retry cooldown sleep.
        queueLock.withLock { queueAvailable.signalAll() }
        writerThread.interrupt()
        try {
            writerThread.join(SHUTDOWN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            // Restore interruption for callers while keeping shutdown non-throwing.
            Thread.currentThread().interrupt()
        }
    }

    /** Adds an entry to the bounded memory ring. */
    private fun addToMemory(entry: SizedEntry) {
        synchronized(memoryLock) {
            if (entry.encodedBytes > config.memoryByteLimit) {
                return
            }
            while (memory.isNotEmpty() &&
                (memory.size >= config.memoryRecordLimit || memoryBytes + entry.encodedBytes > config.memoryByteLimit)
            ) {
                // Evict oldest evidence until both independent bounds admit the new record.
                memoryBytes -= memory.removeFirst().encodedBytes
            }
            memory.addLast(entry)
            memoryBytes += entry.encodedBytes
        }
    }

    /** Offers one entry to the bounded writer queue with atomic ERROR preference. */
    private fun enqueue(entry: SizedEntry) {
        if (entry.encodedBytes > config.maxFileBytes || entry.encodedBytes > config.writerQueueByteLimit) {
            // A single record larger than one segment or the writer queue budget can never be admitted;
            // reject before touching existing queued entries.
            droppedRecords.incrementAndGet()
            return
        }
        var evictedCount = 0
        val admitted = queueLock.withLock {
            if (!accepting.get()) {
                false
            } else if (offerLocked(entry)) {
                true
            } else if (entry.entry.level == DiagnosticLevel.ERROR) {
                evictedCount = evictNonErrorForLocked(entry)
                evictedCount > 0 && offerLocked(entry)
            } else {
                false
            }
        }
        if (evictedCount > 0) {
            // Evicted queued records had already contributed to pendingWrites.
            droppedRecords.addAndGet(evictedCount.toLong())
            settlePendingWrites(evictedCount)
        }
        if (!admitted) {
            droppedRecords.incrementAndGet()
        }
    }

    /** Offers a sized record under [queueLock] only when both count and byte bounds admit it. */
    private fun offerLocked(entry: SizedEntry): Boolean {
        if (queueBytes.get() + entry.encodedBytes > config.writerQueueByteLimit) {
            return false
        }
        if (!queue.offer(entry)) {
            return false
        }
        queueBytes.addAndGet(entry.encodedBytes)
        pendingWrites.incrementAndGet()
        // Wake the background writer immediately without periodic idle polling.
        queueAvailable.signal()
        return true
    }

    /**
     * Evicts the minimum oldest non-ERROR entries needed to admit [incoming] under [queueLock].
     * Leaves the queue untouched if insufficient non-ERROR capacity exists.
     */
    private fun evictNonErrorForLocked(incoming: SizedEntry): Int {
        val needSlot = queue.remainingCapacity() == 0
        val bytesNeeded = (queueBytes.get() + incoming.encodedBytes - config.writerQueueByteLimit)
            .coerceAtLeast(0L)
        if (!needSlot && bytesNeeded == 0L) {
            return 0
        }
        val victims = ArrayList<SizedEntry>()
        var freedBytes = 0L
        for (queued in queue) {
            if (queued.entry.level == DiagnosticLevel.ERROR) {
                continue
            }
            victims += queued
            freedBytes += queued.encodedBytes
            if ((!needSlot || victims.isNotEmpty()) && freedBytes >= bytesNeeded) {
                break
            }
        }
        if ((needSlot && victims.isEmpty()) || freedBytes < bytesNeeded) {
            return 0
        }
        var removed = 0
        for (victim in victims) {
            if (queue.remove(victim)) {
                queueBytes.addAndGet(-victim.encodedBytes)
                removed++
            }
        }
        return removed
    }

    /** Removes all currently queued entries under [queueLock] and resets queued byte accounting. */
    private fun drainQueuedLocked(): Int {
        return queueLock.withLock {
            var count = 0
            while (queue.poll() != null) {
                count++
            }
            queueBytes.set(0L)
            count
        }
    }

    /** Runs file persistence until shutdown and queue drain complete. */
    private fun writerLoop() {
        while (running.get() || queue.isNotEmpty()) {
            waitForFileRetry()
            // Do not hammer a failing filesystem during shutdown cooldown; drop remaining queue cleanly.
            if (!running.get() && nextFileRetryAtMs.get() > clockMs()) {
                val dropped = drainQueuedLocked()
                if (dropped > 0) {
                    droppedRecords.addAndGet(dropped.toLong())
                    settlePendingWrites(dropped)
                }
                break
            }
            val sizedEntry = pollQueued()
            if (sizedEntry == null) {
                continue
            }
            persist(sizedEntry)
            settlePendingWrite()
        }
    }

    /** Polls queue state and byte accounting atomically, awaiting condition wakeup when idle. */
    private fun pollQueued(): SizedEntry? {
        queueLock.withLock {
            while (true) {
                val entry = queue.poll()
                if (entry != null) {
                    queueBytes.addAndGet(-entry.encodedBytes)
                    return entry
                }
                if (!running.get()) {
                    return null
                }
                try {
                    // Park with zero periodic wakeups until offerQueued() or shutdown() signals.
                    queueAvailable.await()
                } catch (_: InterruptedException) {
                    // Shutdown interruption wakes the idle writer; recheck queue/running on next iteration.
                    if (!running.get() && queue.isEmpty()) {
                        return null
                    }
                }
            }
        }
    }

    /** Waits before dequeueing so cooldown never silently consumes accepted records. */
    private fun waitForFileRetry() {
        while (running.get()) {
            val remainingMs = nextFileRetryAtMs.get() - clockMs()
            if (remainingMs <= 0L) {
                return
            }
            try {
                retryWait(remainingMs.coerceAtMost(RETRY_WAIT_SLICE_MS))
            } catch (_: InterruptedException) {
                // Shutdown interruption wakes the cooldown wait without consuming queued evidence.
                return
            }
        }
    }

    /** Persists one dequeued entry and updates the disk-byte cache. */
    private fun persist(sizedEntry: SizedEntry) {
        val now = clockMs()
        try {
            store.appendEncoded(sizedEntry.entry, sizedEntry.encodedLine)
            fileSinkHealthy.set(true)
            nextFileRetryAtMs.set(0L)
            try {
                retainedBytes.set(store.retainedBytes())
            } catch (error: Exception) {
                // A successful append remains healthy even if the follow-up byte snapshot is unavailable.
                noteReadFailure(error)
            }
        } catch (error: Exception) {
            // File failures are isolated here and never re-enter ApmLogger or record().
            handleWriteFailure(error)
            nextFileRetryAtMs.set(now + FILE_RETRY_COOLDOWN_MS)
        }
    }

    /** Updates local sink health and reports through raw Logcat without recursion. */
    private fun handleWriteFailure(error: Exception) {
        writeFailures.incrementAndGet()
        fileSinkHealthy.set(false)
        reportRawFailure(error, "write")
    }

    /** Records a mutation failure initiated by a process-aware facade operation. */
    internal fun noteWriteFailure(error: Exception) {
        handleWriteFailure(error)
    }

    /** Counts one persisted-journal read failure without mislabeling it as a write failure. */
    internal fun noteReadFailure(error: Exception) {
        readFailures.incrementAndGet()
        reportRawFailure(error, "read")
    }

    /** Stores and emits one sanitized non-recursive raw failure summary. */
    private fun reportRawFailure(error: Exception, operation: String) {
        val summary = DiagnosticSanitizer.sanitizeMessage(error.message ?: error.javaClass.name)
        lastFailure.set(summary)
        try {
            Log.e(RAW_LOG_TAG, "Diagnostic file $operation failed: $summary")
        } catch (_: RuntimeException) {
            // Plain JVM environments may not provide an Android Log implementation.
        }
    }

    /** Marks one accepted queue record as written, failed, skipped, or evicted. */
    private fun settlePendingWrite() {
        settlePendingWrites(1)
    }

    /** Marks [count] accepted queue records as settled and wakes flush waiters. */
    private fun settlePendingWrites(count: Int) {
        if (count <= 0) {
            return
        }
        pendingWrites.addAndGet(-count.toLong())
        pendingLock.withLock { pendingSettled.signalAll() }
    }

    private companion object {
        /** Diagnostics writer thread name without the shared prefix. */
        private const val WRITER_THREAD_NAME = "diagnostics-writer"
        /** Maximum wait slice during file-sink retry cooldown. */
        private const val RETRY_WAIT_SLICE_MS = 100L
        /** File-sink retry cooldown after an exception. */
        private const val FILE_RETRY_COOLDOWN_MS = 60_000L
        /** Flush bound for explicit support operations. */
        private const val EXPLICIT_OPERATION_FLUSH_TIMEOUT_MS = 1_000L
        /** Shutdown flush and join bound. */
        private const val SHUTDOWN_TIMEOUT_MS = 1_000L
        /** Raw non-recursive Android Log tag. */
        private const val RAW_LOG_TAG = "AndroidAPM"
        /** JSONL delimiter included in buffer byte accounting. */
        private const val NEWLINE = "\n"
    }

    /** Entry paired with its immutable encoded JSONL line and footprint. */
    private data class SizedEntry(
        /** Structured diagnostic evidence. */
        val entry: DiagnosticEntry,
        /** Already encoded JSONL line including the trailing newline. */
        val encodedLine: String,
        /** UTF-8 JSONL bytes consumed by the entry. */
        val encodedBytes: Long
    )
}
