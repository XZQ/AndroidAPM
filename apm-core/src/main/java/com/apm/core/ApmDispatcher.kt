package com.apm.core

import com.apm.model.ApmEvent
import com.apm.model.ApmPriority
import com.apm.model.ApmSeverity
import com.apm.core.aggregation.EventAggregator
import com.apm.core.privacy.PiiSanitizer
import com.apm.core.selfmonitor.DispatcherStage
import com.apm.core.selfmonitor.SdkDropReason
import com.apm.core.selfmonitor.SdkSelfMonitor
import com.apm.storage.EventStore
import com.apm.storage.EventStoreAppendResult
import com.apm.storage.PendingEventStore
import com.apm.core.throttle.RateLimiter
import com.apm.core.throttle.DynamicEventPolicy
import com.apm.core.throttle.DynamicConfigProvider
import com.apm.uploader.ApmUploader
import com.apm.uploader.RetryPolicy
import com.apm.uploader.RetryingApmUploader
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/** Runs one aggregation-maintenance tick without cancelling future ticks after recoverable failure. */
internal inline fun runAggregationMaintenance(
    flush: () -> List<ApmEvent>,
    enqueueEvent: (ApmEvent) -> Unit,
    onFailure: (Exception) -> Unit
) {
    try {
        for (event in flush()) {
            enqueueEvent(event)
        }
    } catch (error: Exception) {
        onFailure(error)
    }
}

/**
 * Process-local event data removed during consent revocation.
 *
 * @property discardedQueuedEventCount events removed before dispatcher processing
 * @property clearedStoredEventCount pending durable rows observed before clearing, when supported
 * @property storageCleared whether [EventStore.clear] completed successfully
 */
internal data class ConsentStorageCleanupResult(
    val discardedQueuedEventCount: Int,
    val clearedStoredEventCount: Int?,
    val storageCleared: Boolean,
    /** Actual worker termination evidence; unknown for unsupported custom transports. */
    val uploadWorkerStopped: Boolean? = null
)

/**
 * APM 事件分发器。
 * 负责采样 → PII 脱敏/可选聚合 → 限流检查 → 本地存储 → 上传流水线。
 *
 * 线程模型（性能关键设计）：
 * - 调用线程（常为主线程）只做：shutdown 检查 + 发射计数 + 有界队列入队，
 *   聚合、限流、脱敏、序列化、存储全部推迟到 "apm-dispatcher" worker 线程；
 * - worker 每轮从队列批量取出至多 [MAX_BATCH_DRAIN] 条事件，
 *   经 [EventStore.appendBatch] 单事务落盘，摊薄每条事件的写入开销；
 * - 队列容量固定为 [QUEUE_CAPACITY]，并另施加 retained-byte 估算预算；压力下允许
 *   高优先级事件替换足够数量的最低优先级事件，同级保持先到先得，杜绝大事件在
 *   条数有界的外观下造成无界内存积压。
 *
 * 集成 SDK 自监控：在每个关键节点调用 [SdkSelfMonitor] 记录指标。
 */
internal class ApmDispatcher(
    /** 本地事件存储。 */
    private val store: EventStore,
    /** 上传通道。 */
    private val uploader: ApmUploader,
    /** 日志接口。 */
    private val logger: ApmLogger,
    /** 可选限流器，null 表示不限流。 */
    private val rateLimiter: RateLimiter? = null,
    /** Dynamic policy source used for sampling and rate-limit overrides. */
    dynamicConfigProvider: DynamicConfigProvider = DynamicConfigProvider.NOOP,
    /** 可选事件聚合器，null 表示不聚合。 */
    private val aggregator: EventAggregator? = null,
    /** 可选 PII 脱敏器，null 表示不脱敏。 */
    private val piiSanitizer: PiiSanitizer? = null,
    /** 可选 SDK 自监控组件，null 表示不自监控。 */
    var selfMonitor: SdkSelfMonitor? = null,
    /** Retry policy for the persistent upload worker. */
    retryPolicy: RetryPolicy = RetryPolicy(),
    /** Maximum events sent in one durable batch. */
    uploadBatchSize: Int = DEFAULT_UPLOAD_BATCH_SIZE,
    /** Duration for which one durable upload worker owns a claimed batch. */
    uploadLeaseDurationMs: Long = DEFAULT_UPLOAD_LEASE_DURATION_MS,
    /** Bounded ingress capacity; exposed internally for deterministic pressure tests. */
    queueCapacity: Int = QUEUE_CAPACITY,
    /** Retained-byte budget for queued event payloads and lazy-event captures. */
    maxQueuedBytes: Long = DEFAULT_MAX_QUEUED_BYTES,
    /** Whether one noisy NORMAL/LOW module is isolated after the shared queue reaches high water. */
    enableModuleIsolation: Boolean = true,
    /** Queue occupancy percentage that activates per-module isolation. */
    moduleIsolationHighWatermarkPercent: Int = DEFAULT_MODULE_ISOLATION_HIGH_WATERMARK_PERCENT,
    /** Maximum queue-capacity percentage available to one NORMAL/LOW module under pressure. */
    maxModuleQueueSharePercent: Int = DEFAULT_MAX_MODULE_QUEUE_SHARE_PERCENT
) {
    /** Fail-safe resolver for signed sampling and rate-limit configuration. */
    private val dynamicEventPolicy = DynamicEventPolicy(dynamicConfigProvider) { error ->
        Apm.recordInternalError(ERROR_DYNAMIC_EVENT_POLICY, error)
    }

    /**
     * 压力路径 debug 日志守卫：仅当内置 logger 关闭 debug 输出（生产默认）时为 true，
     * 此时丢弃路径的 d() 是可证明的空操作，模板构串可以整体跳过；
     * 自定义 logger 恒为 false，调用行为与历史完全一致。
     */
    private val skipDebugLogs = canSkipDebugLogs(logger)

    /**
     * 队列元素：已构建事件或延迟构建工厂 + 是否已经过聚合处理。
     * 聚合器周期性刷出的聚合结果不能再次进入聚合器，需要打标跳过。
     * 延迟工厂用于把事件构建（上下文 map 合并等）从调用线程搬到 worker 线程。
     */
    private class QueuedEvent(
        /** 已构建事件；为 null 时使用 [eventFactory] 延迟构建。 */
        val event: ApmEvent?,
        /** 延迟构建工厂，在 worker 线程执行。 */
        val eventFactory: (() -> ApmEvent)? = null,
        /** true 表示事件已由聚合器输出，跳过聚合阶段。 */
        val preAggregated: Boolean = false,
        /** Admission priority known before a lazy event is resolved. */
        val priority: ApmPriority,
        /** Source module known before lazy resolution and used for noisy-neighbor isolation. */
        val sourceModule: String,
        /** Conservative retained-byte admission weight reserved while this element is queued. */
        val estimatedBytes: Long
    ) {
        /** 实际占用的计数键；键数达上限时为共享溢出桶，保证占用与释放使用同一键。 */
        var occupancyKey: String = sourceModule

        /**
         * 解析出最终事件（可能触发延迟构建）。
         *
         * @return 待处理事件
         */
        fun resolve(): ApmEvent = event ?: checkNotNull(eventFactory).invoke()
    }

    /** Effective positive ingress capacity shared by the queue and isolation thresholds. */
    private val effectiveQueueCapacity = queueCapacity.coerceAtLeast(1)

    /** Effective positive retained-byte budget applied independently of event count. */
    private val effectiveMaxQueuedBytes = maxQueuedBytes.coerceAtLeast(MIN_QUEUED_BYTES)

    /** Whether per-module queue isolation is enabled. */
    private val moduleIsolationEnabled = enableModuleIsolation

    /** Validated queue percentage at which noisy-neighbor isolation starts. */
    private val effectiveModuleIsolationHighWatermarkPercent =
        moduleIsolationHighWatermarkPercent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** Validated maximum share, never larger than the activation watermark. */
    private val effectiveMaxModuleQueueSharePercent = maxModuleQueueSharePercent.coerceIn(
        MIN_PERCENT,
        effectiveModuleIsolationHighWatermarkPercent
    )

    /** Absolute queue size that activates module isolation. */
    private val moduleIsolationHighWatermarkSize = percentOfCapacity(
        effectiveQueueCapacity,
        effectiveModuleIsolationHighWatermarkPercent
    )

    /** Absolute maximum queued events allowed for one NORMAL/LOW module under pressure. */
    private val maxModuleQueueSize = percentOfCapacity(
        effectiveQueueCapacity,
        effectiveMaxModuleQueueSharePercent
    )

    /** 待处理事件的有界队列（背压保护：满时丢弃并计数，绝不阻塞调用线程）。 */
    private val queue = ArrayBlockingQueue<QueuedEvent>(effectiveQueueCapacity)

    /** Serializes producer admission, pressure isolation checks, and overflow eviction. */
    private val admissionLock = ReentrantLock()

    /** Per-module queued counts incremented under [admissionLock] and released lock-free by worker. */
    private val queuedModuleCounts = ConcurrentHashMap<String, AtomicInteger>()

    /** Total reserved retained bytes incremented under [admissionLock] and released lock-free by worker. */
    private val queuedBytes = AtomicLong(0L)

    /** worker 循环运行标志。 */
    @Volatile
    private var running = true

    /** 分发器是否已关闭（不再接受新事件）。 */
    @Volatile
    private var shutdown = false

    /** Permanent gate for this session; unlike shutdown, graceful draining may precede closure. */
    @Volatile
    private var deliveryClosed = false

    /** Whether denied late transfers are counted as consent drops. */
    @Volatile
    private var consentRevoked = false

    /** Durable outbox worker, present only for a [PendingEventStore]. */
    private val persistentUploadWorker = (store as? PendingEventStore)?.let { pendingStore ->
        PersistentUploadWorker(
            store = pendingStore,
            uploader = uploader,
            retryPolicy = retryPolicy,
            batchSize = uploadBatchSize.coerceAtLeast(1),
            leaseDurationMs = uploadLeaseDurationMs.coerceAtLeast(MIN_UPLOAD_LEASE_DURATION_MS),
            logger = logger,
            selfMonitor = selfMonitor
        )
    }

    /** 分发 worker 线程：批量消费队列并执行完整流水线。 */
    private val workerThread = ApmExecutors.startThread(THREAD_NAME, Thread.NORM_PRIORITY, ::workerLoop)

    /** Periodic executor that flushes expired aggregation windows. */
    private val aggregationExecutor: ScheduledExecutorService? = aggregator?.let { eventAggregator ->
        ApmExecutors.newSingleThreadScheduledExecutor(AGGREGATION_THREAD_NAME).apply {
            val interval = eventAggregator.windowDurationMs
                .coerceAtMost(MAX_AGGREGATION_POLL_MS)
                .coerceAtLeast(MIN_AGGREGATION_POLL_MS)
            scheduleWithFixedDelay(
                {
                    runAggregationMaintenance(
                        flush = eventAggregator::flushExpired,
                        // 聚合结果重新入队（打 preAggregated 标记避免二次聚合）
                        enqueueEvent = { event ->
                            enqueue(
                                QueuedEvent(
                                    event = event,
                                    preAggregated = true,
                                    priority = event.priority,
                                    sourceModule = normalizedModule(event.module),
                                    estimatedBytes = ApmEventSizeEstimator.estimate(event)
                                )
                            )
                        },
                        onFailure = { error ->
                            logger.e("Failed to flush expired aggregation windows", error)
                            Apm.recordInternalError(ERROR_AGGREGATION_MAINTENANCE, error)
                        }
                    )
                },
                interval,
                interval,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /**
     * 分发一个事件。
     * 调用线程只做入队，聚合/限流/脱敏/存储全部在 worker 线程执行。
     */
    fun dispatch(event: ApmEvent) {
        dispatchWithResult(event)
    }

    /**
     * Dispatches one event and reports whether the bounded ingress queue accepted it.
     *
     * This is the ordinary-path equivalent of [dispatchCriticalSync]: an acknowledged IPC
     * consumer must retain its ready file when admission rejected the event, otherwise a
     * queue-full or shutdown drop would delete the only durable copy of the telemetry.
     *
     * @param event event to enqueue
     * @return true when the queue admitted the event; false when it was dropped
     */
    internal fun dispatchWithResult(event: ApmEvent): Boolean {
        selfMonitor?.recordEmit()
        // stop 之后直接拒绝新事件，避免关闭期间出现尾部写入。
        if (shutdown) {
            // 压力路径守卫：内置 logger 关闭 debug 时 d() 是可证明的空操作，跳过模板构串
            if (!skipDebugLogs) {
                logger.d("Dispatcher already shutdown, drop ${event.module}/${event.name}")
            }
            selfMonitor?.recordDrop(event.priority, SdkDropReason.DISPATCHER_SHUTDOWN)
            return false
        }

        // Directly constructed module events may still reference mutable host maps.
        val eventSnapshot = snapshotEvent(event)

        return enqueue(
            QueuedEvent(
                event = eventSnapshot,
                priority = eventSnapshot.priority,
                sourceModule = normalizedModule(eventSnapshot.module),
                estimatedBytes = ApmEventSizeEstimator.estimate(eventSnapshot)
            )
        )
    }

    /**
     * 分发一个延迟构建的事件。
     * 事件构建（上下文 map 合并等分配开销）在 worker 线程执行，
     * 调用线程只承担一次闭包分配 + 入队。
     *
     * @param priority 入队前已知的事件优先级，用于队列压力下的准入决策
     * @param sourceModule 入队前已知的来源模块，用于共享队列的 noisy-neighbor 隔离
     * @param estimatedBytes conservative retained-byte weight captured before lazy construction
     * @param eventFactory 事件构建工厂，须为纯函数（可安全在 worker 线程执行）
     */
    fun dispatchLazy(
        priority: ApmPriority = ApmPriority.NORMAL,
        sourceModule: String = UNKNOWN_SOURCE_MODULE,
        estimatedBytes: Long = DEFAULT_LAZY_EVENT_ESTIMATE_BYTES,
        eventFactory: () -> ApmEvent
    ) {
        selfMonitor?.recordEmit()
        // stop 之后直接拒绝新事件
        if (shutdown) {
            if (!skipDebugLogs) {
                logger.d("Dispatcher already shutdown, drop lazy event")
            }
            selfMonitor?.recordDrop(priority, SdkDropReason.DISPATCHER_SHUTDOWN)
            return
        }

        enqueue(
            QueuedEvent(
                event = null,
                eventFactory = eventFactory,
                priority = priority,
                sourceModule = normalizedModule(sourceModule),
                estimatedBytes = estimatedBytes.coerceAtLeast(MIN_EVENT_ESTIMATE_BYTES)
            )
        )
    }

    /**
     * 入队一个事件；队列满时丢弃并计入自监控。
     *
     * @param queued 待入队元素
     * @return true 表示入队成功，false 表示已被拒绝（丢弃已计入自监控）
     */
    private fun enqueue(queued: QueuedEvent): Boolean {
        // Producer fast path never waits when uncontended; rare micro-overlap waits up to
        // ADMISSION_LOCK_WAIT_MICROS instead of dropping healthy events on an empty queue.
        if (!tryAcquireAdmissionLock()) {
            if (!skipDebugLogs) {
                logger.d("Dispatcher admission busy, drop priority=${queued.priority}")
            }
            selfMonitor?.recordDrop(queued.priority, SdkDropReason.DISPATCHER_ADMISSION_BUSY)
            return false
        }
        try {
            // A producer may have passed the outer check before revocation cleared the queue.
            if (shutdown) {
                selfMonitor?.recordDrop(queued.priority, SdkDropReason.DISPATCHER_SHUTDOWN)
                return false
            }
            // A single event can never fit this queue regardless of priority or evictions.
            if (queued.estimatedBytes > effectiveMaxQueuedBytes) {
                if (!skipDebugLogs) {
                    logger.d(
                        "Dispatcher event exceeds byte budget, drop priority=${queued.priority} " +
                            "estimatedBytes=${queued.estimatedBytes}"
                    )
                }
                selfMonitor?.recordDrop(queued.priority, SdkDropReason.DISPATCHER_BYTE_BUDGET)
                return false
            }

            // Once the shared queue is pressured, preserve capacity for other modules without
            // weakening delivery of HIGH/CRITICAL signals from the noisy module.
            if (moduleIsolationEnabled) {
                queued.occupancyKey = resolveOccupancyKey(queued.sourceModule)
            }
            if (shouldIsolateModule(queued)) {
                if (!skipDebugLogs) {
                    logger.d(
                        "Dispatcher module isolated, drop module=${queued.sourceModule} " +
                            "priority=${queued.priority}"
                    )
                }
                selfMonitor?.recordDispatcherModuleIsolationDrop(queued.priority)
                return false
            }

            // The common path remains one non-blocking offer under producer admission.
            if (offerTracked(queued)) {
                return true
            }

            val bytePressure = !hasByteCapacity(queued.estimatedBytes)
            val needsQueueSlot = queue.remainingCapacity() == 0
            val bytesToFree = if (bytePressure) {
                (queuedBytes.get() - (effectiveMaxQueuedBytes - queued.estimatedBytes))
                    .coerceAtLeast(0L)
            } else {
                0L
            }
            // Worker release runs concurrently without admissionLock; if capacity just cleared,
            // retry offer before evicting any lower-priority event.
            if (queue.remainingCapacity() > 0 && hasByteCapacity(queued.estimatedBytes) && offerTracked(queued)) {
                return true
            }
            val selectedVictims = selectEvictionVictims(
                incomingPriority = queued.priority,
                bytesToFree = bytesToFree,
                needsQueueSlot = needsQueueSlot
            )
            if (selectedVictims != null) {
                for (victim in selectedVictims) {
                    if (removeTracked(victim)) {
                        if (!skipDebugLogs) {
                            logger.d(
                                "Dispatcher capacity eviction priority=${victim.priority} " +
                                    "for priority=${queued.priority}"
                            )
                        }
                        selfMonitor?.recordDrop(
                            victim.priority,
                            SdkDropReason.DISPATCHER_PRIORITY_EVICTION
                        )
                    }
                }
                if (offerTracked(queued)) {
                    return true
                }
            } else if (offerTracked(queued)) {
                // Worker may have drained a batch while scanning victims.
                return true
            }

            val reason = if (!hasByteCapacity(queued.estimatedBytes)) {
                SdkDropReason.DISPATCHER_BYTE_BUDGET
            } else {
                SdkDropReason.DISPATCHER_QUEUE_FULL
            }
            if (!skipDebugLogs) {
                logger.d("Dispatcher capacity full, drop priority=${queued.priority} reason=$reason")
            }
            selfMonitor?.recordDrop(queued.priority, reason)
            return false
        } finally {
            admissionLock.unlock()
        }
    }

    /**
     * Selects the oldest lowest-priority victims without materializing and sorting the full queue.
     *
     * One allocation-free pass first proves enough lower-priority count/bytes exist. There are only
     * four fixed priorities, so at most three following FIFO passes preserve the existing
     * LOW-before-NORMAL-before-HIGH and oldest-first policy. The only allocation is the final
     * victim list after sufficiency is proven.
     *
     * @return sufficient victims in removal order, or null when replacement cannot fit
     */
    private fun selectEvictionVictims(
        incomingPriority: ApmPriority,
        bytesToFree: Long,
        needsQueueSlot: Boolean
    ): List<QueuedEvent>? {
        var eligibleCount = 0
        var eligibleBytes = 0L
        for (candidate in queue) {
            if (candidate.priority.value >= incomingPriority.value) {
                continue
            }
            eligibleCount += 1
            eligibleBytes += candidate.estimatedBytes
            if ((!needsQueueSlot || eligibleCount > 0) && eligibleBytes >= bytesToFree) {
                break
            }
        }
        if ((needsQueueSlot && eligibleCount == 0) || eligibleBytes < bytesToFree) {
            return null
        }

        val selectedVictims = ArrayList<QueuedEvent>()
        var selectedBytes = 0L
        for (priority in EVICTION_PRIORITY_ORDER) {
            if (priority.value >= incomingPriority.value) {
                break
            }
            for (candidate in queue) {
                if (candidate.priority != priority) {
                    continue
                }
                selectedVictims += candidate
                selectedBytes += candidate.estimatedBytes
                if ((!needsQueueSlot || selectedVictims.isNotEmpty()) &&
                    selectedBytes >= bytesToFree
                ) {
                    return selectedVictims
                }
            }
        }
        return null
    }

    /**
     * Acquires [admissionLock] immediately on the uncontended fast path, or waits briefly on
     * sub-millisecond producer overlap without blocking the host thread during heavy evictions.
     *
     * @return true when [admissionLock] was acquired; false when contention persisted past the bound
     */
    private fun tryAcquireAdmissionLock(): Boolean {
        if (admissionLock.tryLock()) {
            return true
        }
        return try {
            admissionLock.tryLock(ADMISSION_LOCK_WAIT_MICROS, TimeUnit.MICROSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Returns true when a NORMAL/LOW source has consumed its pressure-time queue share. */
    private fun shouldIsolateModule(queued: QueuedEvent): Boolean {
        if (!moduleIsolationEnabled || queued.priority.value >= ApmPriority.HIGH.value) {
            return false
        }
        if (queue.size < moduleIsolationHighWatermarkSize) {
            return false
        }
        return (queuedModuleCounts[queued.occupancyKey]?.get() ?: 0) >= maxModuleQueueSize
    }

    /** Offers one element after publishing its occupancy so concurrent worker drains cannot underflow. */
    private fun offerTracked(queued: QueuedEvent): Boolean {
        if (!hasByteCapacity(queued.estimatedBytes)) {
            return false
        }
        // Reserve module count and retained bytes BEFORE queue visibility so lock-free worker
        // release on an immediately drained item never observes missing reservations.
        incrementQueuedModule(queued.occupancyKey)
        queuedBytes.addAndGet(queued.estimatedBytes)
        if (queue.offer(queued)) {
            return true
        }
        // Roll back the reservation when the bounded queue rejected the element.
        releaseQueuedBytes(queued.estimatedBytes)
        decrementQueuedModule(queued.occupancyKey)
        return false
    }

    /** Returns whether one retained-byte reservation fits without integer overflow. */
    private fun hasByteCapacity(estimatedBytes: Long): Boolean {
        return estimatedBytes <= effectiveMaxQueuedBytes &&
            queuedBytes.get() <= effectiveMaxQueuedBytes - estimatedBytes
    }

    /** Removes one queued victim and releases both count and byte occupancy. */
    private fun removeTracked(queued: QueuedEvent): Boolean {
        if (!queue.remove(queued)) {
            return false
        }
        decrementQueuedModule(queued.occupancyKey)
        releaseQueuedBytes(queued.estimatedBytes)
        return true
    }

    /**
     * 解析事件实际占用的计数键，使键数上限不会静默关闭 noisy-neighbor 隔离。
     *
     * @param sourceModule 归一化后的来源模块名
     * @return 已跟踪或仍有空间时返回模块名；否则回收零占用键，全部占用时返回共享溢出桶
     */
    private fun resolveOccupancyKey(sourceModule: String): String {
        if (queuedModuleCounts.containsKey(sourceModule) ||
            queuedModuleCounts.size < MAX_TRACKED_MODULE_COUNTERS
        ) {
            return sourceModule
        }
        // 零占用键没有仍在队列中的事件引用（占用只在准入锁内增加），回收是安全的。
        val idleKey = queuedModuleCounts.entries.firstOrNull { it.value.get() == 0 }?.key
        if (idleKey != null) {
            queuedModuleCounts.remove(idleKey)
            return sourceModule
        }
        return OVERFLOW_SOURCE_MODULE
    }

    /** Increments one module occupancy atomically while bounding tracked module keys. */
    private fun incrementQueuedModule(sourceModule: String) {
        if (!moduleIsolationEnabled) {
            return
        }
        // 键已由 resolveOccupancyKey 在准入锁内定界，这里只做一次原子查找/创建。
        queuedModuleCounts.computeIfAbsent(sourceModule) { AtomicInteger(0) }.incrementAndGet()
    }

    /** Decrements one module occupancy lock-free and floors at zero after consent cleanup. */
    private fun decrementQueuedModule(sourceModule: String) {
        if (!moduleIsolationEnabled) {
            return
        }
        val counter = queuedModuleCounts[sourceModule] ?: return
        while (true) {
            val current = counter.get()
            if (current <= 0) {
                return
            }
            if (counter.compareAndSet(current, current - 1)) {
                return
            }
        }
    }

    /** Releases retained byte budget lock-free and floors at zero after consent cleanup. */
    private fun releaseQueuedBytes(delta: Long) {
        if (delta <= 0L) {
            return
        }
        while (true) {
            val current = queuedBytes.get()
            val next = (current - delta).coerceAtLeast(0L)
            if (queuedBytes.compareAndSet(current, next)) {
                return
            }
        }
    }

    /** Releases occupancy for a worker-drained batch without blocking producers on [admissionLock]. */
    private fun releaseQueueOccupancy(batch: List<QueuedEvent>) {
        var releasedBytes = 0L
        for (queued in batch) {
            decrementQueuedModule(queued.occupancyKey)
            releasedBytes += queued.estimatedBytes
        }
        releaseQueuedBytes(releasedBytes)
    }

    /**
     * Persists a critical event synchronously before a process may terminate.
     *
     * This method deliberately avoids a blocking network request. A durable
     * outbox worker replays the event on this or the next process start.
     *
     * @param event critical event
     * @return true when local persistence succeeded
     */
    fun dispatchCriticalSync(event: ApmEvent): Boolean {
        val promotedPriority = ApmPriority.CRITICAL
        selfMonitor?.recordEmit()
        if (shutdown) {
            selfMonitor?.recordDrop(promotedPriority, SdkDropReason.DISPATCHER_SHUTDOWN)
            return false
        }
        return try {
            val baseSnapshot = snapshotEvent(event)
            val frozenEvent = if (baseSnapshot.priority == promotedPriority) {
                baseSnapshot
            } else {
                val copy = baseSnapshot.copy(priority = promotedPriority)
                baseSnapshot.occurrence?.let(copy::withOccurrenceContext) ?: copy
            }
            val sanitizedEvent = piiSanitizer?.sanitize(frozenEvent) ?: frozenEvent
            val appendResult = EventDeliveryBarrier.handoff({ deliveryClosed }) {
                val result = store.appendWithResult(sanitizedEvent)
                // Under StorageType.FILE, UploaderFactory wraps the transport in non-blocking
                // RetryingApmUploader; hand off immediately so critical events are still uploaded
                // without ever performing blocking network IO on the crash/ANR thread.
                if (result.acceptedEventCount > 0 &&
                    persistentUploadWorker == null &&
                    uploader is RetryingApmUploader
                ) {
                    try {
                        if (!uploader.upload(sanitizedEvent)) {
                            selfMonitor?.recordDrop(sanitizedEvent.priority, SdkDropReason.UPLOADER_REJECTED)
                        }
                    } catch (error: Exception) {
                        Apm.recordInternalError(ERROR_PROCESS_EVENT, error)
                    }
                }
                result
            } ?: run {
                recordClosedDelivery(frozenEvent)
                return false
            }
            recordStorageResult(appendResult)
            if (appendResult.acceptedEventCount <= 0) {
                return false
            }
            persistentUploadWorker?.signal()
            true
        } catch (error: Exception) {
            logger.e("Failed to persist critical event ${event.module}/${event.name}", error)
            selfMonitor?.recordDrop(promotedPriority, SdkDropReason.STORAGE_FAILURE)
            Apm.recordInternalError(ERROR_PROCESS_EVENT, error)
            false
        }
    }

    /**
     * worker 主循环。
     * 阻塞等待首条事件后批量 drain，整批执行流水线；
     * running=false 后继续处理直到队列排空。
     */
    private fun workerLoop() {
        val drainBuffer = ArrayList<QueuedEvent>(MAX_BATCH_DRAIN)
        // 复用的落盘缓冲：单 worker 串行使用，避免每批一次 ArrayList 分配
        val persistBuffer = ArrayList<ApmEvent>(MAX_BATCH_DRAIN)
        // 关闭后仍需排空已接受的事件
        while (running || queue.isNotEmpty()) {
            val first = try {
                queue.poll(WORKER_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                // 中断视为关闭加速信号，回到循环条件判断
                continue
            } ?: continue

            drainBuffer.clear()
            drainBuffer.add(first)
            // 非阻塞补齐一批，摊薄事务与信号开销
            queue.drainTo(drainBuffer, MAX_BATCH_DRAIN - 1)
            // Queue-share accounting covers queued work only, not the batch currently executing.
            releaseQueueOccupancy(drainBuffer)
            // 最终可恢复边界：任何 Exception（包括宿主 Throwable 覆写在日志/诊断路径抛出）
            // 都不得杀死唯一 worker，否则本进程全部遥测永久静默停止；致命 VM 错误仍向上传播。
            try {
                processBatch(drainBuffer, persistBuffer)
            } catch (error: Exception) {
                Apm.recordInternalError(ERROR_WORKER_BATCH, error)
            } finally {
                // Release drained event/closure references immediately before the next idle poll.
                drainBuffer.clear()
                persistBuffer.clear()
            }

            // 更新队列积压快照供自监控上报
            selfMonitor?.updateQueuePressure(queue.size, queuedBytes.get())
        }
    }

    /**
     * 在 worker 线程处理一批事件：采样 → 脱敏/聚合 → 限流 → 批量存储 → 上传。
     *
     * @param batch 本轮取出的队列元素
     * @param toPersist 复用的落盘缓冲，方法入口清空；调用方保证单线程串行使用
     */
    private fun processBatch(batch: List<QueuedEvent>, toPersist: ArrayList<ApmEvent>) {
        toPersist.clear()
        // 聚合与限流在此线程执行，调用线程零开销
        for (queued in batch) {
            try {
                // 延迟构建的事件在此线程完成构建（上下文合并等）
                val resolved = measureDispatcherStage(DispatcherStage.RESOLVE) {
                    queued.resolve()
                }
                val passesSampling = queued.preAggregated ||
                    measureDispatcherStage(DispatcherStage.SAMPLING) {
                        passesSampling(resolved)
                    }
                if (!passesSampling) {
                    continue
                }
                if (aggregator != null && !queued.preAggregated) {
                    // Aggregation may swallow or expand an event. This is the only path that
                    // requires a collection; the default aggregation-disabled path stays scalar.
                    // Sanitize original names/values once, before statistics can change their type.
                    val sanitized = sanitizeForDelivery(resolved)
                    val expanded = measureDispatcherStage(DispatcherStage.AGGREGATE) {
                        aggregator.processFrozen(sanitized)
                    }
                    for (event in expanded) {
                        processResolvedEvent(event, toPersist, alreadySanitized = true)
                    }
                } else {
                    processResolvedEvent(resolved, toPersist, alreadySanitized = queued.preAggregated)
                }
            } catch (error: Exception) {
                // One malformed or failing monitor event must not terminate the shared worker.
                logger.e("Failed to process queued event", error)
                selfMonitor?.recordDrop(
                    queued.event?.priority ?: queued.priority,
                    SdkDropReason.EVENT_PROCESSING_FAILURE
                )
                Apm.recordInternalError(ERROR_PROCESS_EVENT, error)
            }
        }
        if (toPersist.isEmpty()) {
            return
        }

        try {
            val delivered = EventDeliveryBarrier.handoff({ deliveryClosed }) {
                val startTime = ApmClock.monotonicTimeMillis()
                // 单事务批量落盘
                val appendResult = measureDispatcherStage(DispatcherStage.STORE_HANDOFF) {
                    store.appendBatchWithResult(toPersist)
                }
                recordStorageResult(appendResult)
                if (appendResult.acceptedEventCount <= 0) {
                    return@handoff true
                }

                if (persistentUploadWorker != null) {
                    // The durable row is the ownership hand-off point.
                    persistentUploadWorker.signal()
                } else {
                    // 内存路径逐条交给 uploader（其内部自带队列/批量）
                    val rejectedEventIds = appendResult.rejectedEvents
                        .takeIf { rejected -> rejected.isNotEmpty() }
                        ?.mapTo(hashSetOf(), ApmEvent::eventId)
                    for (event in toPersist) {
                        if (rejectedEventIds != null && event.eventId in rejectedEventIds) {
                            continue
                        }
                        if (!uploader.upload(event)) {
                            logger.w("Uploader rejected ${event.module}/${event.name}")
                            // 上传被拒绝计入丢弃
                            selfMonitor?.recordDrop(event.priority, SdkDropReason.UPLOADER_REJECTED)
                        }
                    }
                    // 记录整批处理延迟
                    selfMonitor?.recordUploadLatency(ApmClock.elapsedMillisSince(startTime))
                }
                true
            } ?: false
            if (!delivered) toPersist.forEach(::recordClosedDelivery)
        } catch (error: Exception) {
            logger.e("Failed to dispatch batch of ${toPersist.size} events", error)
            Apm.recordInternalError(ERROR_PERSIST_BATCH, error)
            // 异常整批计入丢弃
            for (event in toPersist) {
                selfMonitor?.recordDrop(event.priority, SdkDropReason.STORAGE_FAILURE)
            }
        }
    }

    /**
     * 限流检查。
     *
     * @param event 待检查事件
     * @return true 表示放行；false 表示已被限流并计数
     */
    private fun passesRateLimit(event: ApmEvent): Boolean {
        // ERROR/FATAL 事件绕过限流，确保崩溃/ANR 等关键事件必达
        if (rateLimiter == null ||
            event.severity == ApmSeverity.ERROR ||
            event.severity == ApmSeverity.FATAL
        ) {
            return true
        }
        val key = "${event.module}/${event.name}"
        val dynamicLimit = dynamicEventPolicy.rateLimitFor(
            event = event,
            defaultEventsPerWindow = rateLimiter.maxEventsPerWindow(),
            defaultWindowMs = rateLimiter.windowMs()
        )
        if (rateLimiter.tryAcquire(key, dynamicLimit.eventsPerWindow, dynamicLimit.windowMs)) {
            return true
        }
        if (!skipDebugLogs) {
            logger.d("Rate limited: $key")
        }
        // 记录事件丢弃
        selfMonitor?.recordDrop(event.priority, SdkDropReason.RATE_LIMIT)
        return false
    }

    /** Applies deterministic dynamic sampling and records a policy drop. */
    private fun passesSampling(event: ApmEvent): Boolean {
        if (dynamicEventPolicy.shouldSample(event)) {
            return true
        }
        if (!skipDebugLogs) {
            logger.d("Sampled out: ${event.module}/${event.name}")
        }
        selfMonitor?.recordDrop(event.priority, SdkDropReason.DYNAMIC_SAMPLING)
        return false
    }

    /**
     * 关闭分发器，停止接受新事件。
     * 排空队列 → 刷出聚合器残留 → 关闭上传与存储。
     */
    fun shutdown() {
        // Stop and await any in-flight periodic aggregation flush before closing queue admission,
        // so buckets already popped by flushExpired() can still enqueue instead of dropping.
        shutdownPhase("aggregation executor") {
            aggregationExecutor?.let { executor ->
                executor.shutdownNow()
                try {
                    executor.awaitTermination(AGGREGATION_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        shutdown = true

        // 通知 worker 排空队列后退出
        running = false
        try {
            workerThread.join(DISPATCH_SHUTDOWN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (workerThread.isAlive) {
            logger.w("Dispatcher did not drain within ${DISPATCH_SHUTDOWN_TIMEOUT_MS}ms")
            workerThread.interrupt()
        }

        // 刷出聚合器的残留数据（worker 已退出，直接写存储）
        shutdownPhase("aggregation flush") {
            aggregator?.let { agg ->
                val remaining = agg.flush()
                for (event in remaining) {
                    try {
                        // Every bucket input was already sanitized; custom rules must not run twice.
                        val sanitized = event
                        EventDeliveryBarrier.handoff({ deliveryClosed }) {
                            val appendResult = store.appendWithResult(sanitized)
                            recordStorageResult(appendResult)
                            if (appendResult.acceptedEventCount > 0) {
                                if (persistentUploadWorker != null) {
                                    persistentUploadWorker.signal()
                                } else {
                                    uploader.upload(sanitized)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        logger.e("Failed to flush aggregated event", e)
                        Apm.recordInternalError(ERROR_AGGREGATION_FLUSH, e)
                    }
                }
            }
        }

        // A worker or synchronous caller can still be inside host code after the bounded drain.
        deliveryClosed = true
        if (persistentUploadWorker != null) {
            shutdownPhase("persistent uploader") { persistentUploadWorker.shutdown() }
        } else {
            shutdownPhase("uploader") { uploader.shutdown() }
        }
        // 屏障返回 null 表示宿主 store/transport 仍在执行、关闭未被证明。优雅关闭不能像撤回那样
        // 只报告未证明就结束，否则 SQLite helper 会随每次超时泄漏；这里有界重试并让失败可见。
        var storeCloseProven = EventDeliveryBarrier.erase { shutdownPhase("store") { store.close() } }
        if (storeCloseProven == null) {
            storeCloseProven = EventDeliveryBarrier.erase { shutdownPhase("store") { store.close() } }
        }
        if (storeCloseProven == null) {
            logger.w("Store close unproven after bounded retry; host delivery still in progress")
            Apm.recordInternalError(ERROR_STORE_CLOSE_UNPROVEN)
        }
    }

    /**
     * Stops delivery without draining queued or aggregated telemetry, then erases local event data.
     *
     * Consent revocation deliberately differs from graceful [shutdown]: queued work is discarded,
     * aggregation residue is not flushed, the uploader is stopped before storage is cleared, and
     * the outbox is closed only after the clear attempt.
     *
     * @return counts and success state for the process-local privacy erase
     */
    internal fun shutdownForConsentRevocation(): ConsentStorageCleanupResult {
        closeDeliveryForConsentRevocation()
        shutdownPhase("aggregation executor") { aggregationExecutor?.shutdownNow() }
        running = false

        val discardedQueuedEvents = clearQueuedEventsForConsentRevocation()
        workerThread.interrupt()
        try {
            workerThread.join(DISPATCH_SHUTDOWN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (workerThread.isAlive) {
            logger.w("Dispatcher did not stop within ${DISPATCH_SHUTDOWN_TIMEOUT_MS}ms during consent revocation")
        }

        var uploadWorkerStopped: Boolean? = null
        if (persistentUploadWorker != null) {
            uploadWorkerStopped = false
            shutdownPhase("persistent uploader") { uploadWorkerStopped = persistentUploadWorker.shutdown() }
        } else {
            shutdownPhase("uploader") {
                uploader.shutdown()
                uploadWorkerStopped = uploader.isUploadWorkerStopped()
            }
        }

        return EventDeliveryBarrier.erase {
            val storedEventCount = try {
                (store as? PendingEventStore)?.pendingCount()
            } catch (error: Exception) {
                logger.e("Failed to count pending events before consent erase", error)
                Apm.recordInternalError(ERROR_CONSENT_PENDING_COUNT, error)
                null
            }
            val storageCleared = try {
                store.clear()
                true
            } catch (error: Exception) {
                logger.e("Failed to clear event storage after consent revocation", error)
                Apm.recordInternalError(ERROR_CONSENT_STORAGE_CLEAR, error)
                false
            }
            shutdownPhase("store") { store.close() }
            ConsentStorageCleanupResult(
                discardedQueuedEventCount = discardedQueuedEvents,
                clearedStoredEventCount = storedEventCount,
                storageCleared = storageCleared,
                uploadWorkerStopped = uploadWorkerStopped
            )
        } ?: ConsentStorageCleanupResult(
            discardedQueuedEventCount = discardedQueuedEvents,
            clearedStoredEventCount = null,
            storageCleared = false,
            uploadWorkerStopped = uploadWorkerStopped
        )
    }

    /** Closes volatile gates without waiting on host callbacks or racing the cleanup owner. */
    internal fun closeDeliveryForConsentRevocation() {
        consentRevoked = true
        deliveryClosed = true
        shutdown = true
    }

    /** Counts an event that returned from host code after this session's delivery gate closed. */
    private fun recordClosedDelivery(event: ApmEvent) {
        selfMonitor?.recordDrop(
            event.priority,
            if (consentRevoked) SdkDropReason.CONSENT_REVOKED else SdkDropReason.DISPATCHER_SHUTDOWN
        )
    }

    /** Removes all queued work and resets per-module occupancy under the admission lock. */
    private fun clearQueuedEventsForConsentRevocation(): Int {
        admissionLock.lock()
        return try {
            val discarded = queue.size
            val priorityCounts = queue.groupingBy(QueuedEvent::priority).eachCount()
            queue.clear()
            // Zero active counters instead of removing nodes so concurrent release drains stay safe.
            for (counter in queuedModuleCounts.values) {
                counter.set(0)
            }
            queuedBytes.set(0L)
            selfMonitor?.recordDropsByPriority(
                totalCount = discarded,
                priorityCounts = priorityCounts,
                reason = SdkDropReason.CONSENT_REVOKED
            )
            discarded
        } finally {
            admissionLock.unlock()
        }
    }

    /** Applies rate limiting and optional sanitization to one scalar pipeline event. */
    private fun processResolvedEvent(
        event: ApmEvent,
        toPersist: MutableList<ApmEvent>,
        alreadySanitized: Boolean = false
    ) {
        // ERROR/FATAL bypass rate limiting so critical signals remain deliverable.
        val passesRateLimit = measureDispatcherStage(DispatcherStage.RATE_LIMIT) {
            passesRateLimit(event)
        }
        if (!passesRateLimit) {
            return
        }
        // PII sanitization always precedes storage and upload.
        toPersist += if (alreadySanitized) event else sanitizeForDelivery(event)
    }

    /** Protects original field identities once before aggregation or direct delivery. */
    private fun sanitizeForDelivery(event: ApmEvent): ApmEvent =
        if (piiSanitizer != null) {
            measureDispatcherStage(DispatcherStage.SANITIZE) {
                piiSanitizer.sanitizeFrozen(event)
            }
        } else {
            event
        }

    /**
     * Measures one fixed dispatcher stage only when SDK self-monitoring is active.
     *
     * The helper uses monotonic nanoseconds and records in `finally`, so recoverable stage
     * failures remain visible without changing existing exception isolation.
     *
     * @param stage fixed stage identity
     * @param block stage operation
     * @return stage operation result
     */
    private inline fun <T> measureDispatcherStage(stage: DispatcherStage, block: () -> T): T {
        val monitor = selfMonitor ?: return block()
        val startedAtNanos = ApmClock.monotonicTimeNanos()
        return try {
            block()
        } finally {
            val elapsedNanos = (ApmClock.monotonicTimeNanos() - startedAtNanos).coerceAtLeast(0L)
            monitor.recordDispatcherStageLatency(stage, elapsedNanos)
        }
    }

    /** Executes one dispatcher shutdown phase and continues after degradation. */
    private inline fun shutdownPhase(name: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            logger.e("Failed to shutdown dispatcher $name", error)
            Apm.recordInternalError("$SHUTDOWN_ERROR_TAG_PREFIX${name.replace(' ', '_')}", error)
        }
    }

    /**
     * Makes storage validation rejection and capacity eviction visible to SDK health reporting.
     *
     * @param result one storage append result
     */
    private fun recordStorageResult(result: EventStoreAppendResult) {
        if (result.rejectedEvents.isNotEmpty()) {
            logger.w("Storage rejected ${result.rejectedEvents.size} event payloads")
            for (event in result.rejectedEvents) {
                selfMonitor?.recordDrop(event.priority, SdkDropReason.STORAGE_PAYLOAD_REJECTED)
            }
            // The storage isolated bad input instead of throwing away the rest of the batch.
            Apm.recordInternalError(
                ERROR_STORAGE_PAYLOAD_REJECTED,
                IllegalArgumentException("Storage rejected ${result.rejectedEvents.size} event payloads")
            )
        }
        if (result.capacityEvictedEventCount > 0) {
            logger.w("Storage capacity evicted ${result.capacityEvictedEventCount} events")
            selfMonitor?.recordDropsByPriority(
                totalCount = result.capacityEvictedEventCount,
                priorityCounts = result.capacityEvictedPriorityCounts,
                reason = SdkDropReason.STORAGE_CAPACITY_EVICTED
            )
        }
    }

    companion object {
        /** 分发线程名，便于日志和性能分析定位。 */
        private const val THREAD_NAME = "apm-dispatcher"

        /** Default durable upload batch size. */
        private const val DEFAULT_UPLOAD_BATCH_SIZE = 20

        /** Default row ownership duration for one transport attempt. */
        private const val DEFAULT_UPLOAD_LEASE_DURATION_MS = 120_000L

        /** Lower bound that prevents immediately expired ownership. */
        private const val MIN_UPLOAD_LEASE_DURATION_MS = 1L

        /** Maximum time allowed for already accepted dispatch tasks. */
        private const val DISPATCH_SHUTDOWN_TIMEOUT_MS = 3_000L

        /** Aggregation maintenance thread name. */
        private const val AGGREGATION_THREAD_NAME = "apm-aggregation"

        /** Fastest aggregation expiry polling interval. */
        private const val MIN_AGGREGATION_POLL_MS = 1_000L

        /** Slowest aggregation expiry polling interval. */
        private const val MAX_AGGREGATION_POLL_MS = 60_000L

        /** 有界事件队列容量：满时丢弃新事件（背压保护）。 */
        private const val QUEUE_CAPACITY = 2_048

        /** Default dispatcher retained-byte budget: 8 MiB. */
        private const val DEFAULT_MAX_QUEUED_BYTES = 8L * 1024L * 1024L

        /** Lowest effective queue-byte budget after runtime clamping. */
        private const val MIN_QUEUED_BYTES = 1L

        /** Conservative weight for internal lazy factories without captured payload metadata. */
        private const val DEFAULT_LAZY_EVENT_ESTIMATE_BYTES = 1_024L

        /** Lowest reservation applied to an explicitly supplied lazy-event estimate. */
        private const val MIN_EVENT_ESTIMATE_BYTES = 256L

        /** Default queue pressure percentage that activates per-module isolation. */
        private const val DEFAULT_MODULE_ISOLATION_HIGH_WATERMARK_PERCENT = 75

        /** Default queue-capacity share for one NORMAL/LOW module under pressure. */
        private const val DEFAULT_MAX_MODULE_QUEUE_SHARE_PERCENT = 50

        /** Lowest accepted percentage after runtime validation. */
        private const val MIN_PERCENT = 1

        /** Highest accepted percentage after runtime validation. */
        private const val MAX_PERCENT = 100

        /** Offset used to round a positive integer percentage upward. */
        private const val PERCENT_ROUNDING_OFFSET = 99L

        /** Upper bound on producer wait during simultaneous lock contention without risking host jank. */
        private const val ADMISSION_LOCK_WAIT_MICROS = 250L

        /** Upper bound on distinct module occupancy counters to prevent high-cardinality growth. */
        private const val MAX_TRACKED_MODULE_COUNTERS = 128

        /** Stable bucket for a missing or blank source module. */
        private const val UNKNOWN_SOURCE_MODULE = "unknown"

        /** Shared occupancy bucket used when every tracked module key is actively occupied at the cap. */
        private const val OVERFLOW_SOURCE_MODULE = "overflow"

        /** Fixed low-to-high eviction passes; queue iteration preserves FIFO within each pass. */
        private val EVICTION_PRIORITY_ORDER = arrayOf(
            ApmPriority.LOW,
            ApmPriority.NORMAL,
            ApmPriority.HIGH
        )

        /** Internal-error tag for one failed queued event transformation. */
        private const val ERROR_PROCESS_EVENT = "dispatcher_process_event"
        /** 自监控 tag：worker 批处理最终边界捕获的可恢复异常。 */
        private const val ERROR_WORKER_BATCH = "dispatcher_worker_batch"

        /** Internal-error tag for a failed durable batch append. */
        private const val ERROR_PERSIST_BATCH = "dispatcher_persist_batch"

        /** Internal-error tag for isolated invalid or oversized durable payloads. */
        private const val ERROR_STORAGE_PAYLOAD_REJECTED = "storage_payload_rejected"

        /** Internal-error tag for a failed aggregation shutdown flush. */
        private const val ERROR_AGGREGATION_FLUSH = "dispatcher_aggregation_flush"

        /** 自监控 tag：优雅关闭时有界重试后仍无法证明 store 已关闭。 */
        private const val ERROR_STORE_CLOSE_UNPROVEN = "dispatcher_store_close_unproven"

        /** Internal-error tag for a failed periodic aggregation maintenance tick. */
        private const val ERROR_AGGREGATION_MAINTENANCE = "dispatcher_aggregation_maintenance"

        /** Internal-error tag for a custom dynamic policy provider failure. */
        private const val ERROR_DYNAMIC_EVENT_POLICY = "dispatcher_dynamic_event_policy"

        /** Internal-error tag for a failed pending-row count during consent erase. */
        private const val ERROR_CONSENT_PENDING_COUNT = "consent_pending_count"

        /** Internal-error tag for a failed event-store clear during consent erase. */
        private const val ERROR_CONSENT_STORAGE_CLEAR = "consent_storage_clear"

        /** worker 单轮最多批量取出的事件数。 */
        private const val MAX_BATCH_DRAIN = 32

        /** worker 空闲时的队列轮询超时（毫秒），决定关闭响应延迟。 */
        private const val WORKER_POLL_MS = 100L

        /** Bounded wait for an in-flight periodic aggregation flush before closing admission. */
        private const val AGGREGATION_SHUTDOWN_TIMEOUT_MS = 500L

        /** Stable internal-error prefix for isolated dispatcher shutdown phases. */
        private const val SHUTDOWN_ERROR_TAG_PREFIX = "dispatcher_shutdown_"

        /** Normalizes an admission module without resolving a lazy event. */
        private fun normalizedModule(module: String): String = module.ifBlank { UNKNOWN_SOURCE_MODULE }

        /** Converts a validated percentage into a positive ceiling of queue capacity. */
        private fun percentOfCapacity(capacity: Int, percent: Int): Int =
            ((capacity.toLong() * percent + PERCENT_ROUNDING_OFFSET) / MAX_PERCENT)
                .toInt()
                .coerceAtLeast(1)
    }
}
