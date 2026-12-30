package com.apm.core

import android.app.Application
import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmOccurrenceContext
import com.apm.model.ApmPriority
import com.apm.model.ApmSeverity
import com.apm.storage.EventDbHelper
import com.apm.storage.EventStore
import com.apm.storage.FileEventStore
import com.apm.storage.SQLiteEventStore
import com.apm.core.aggregation.EventAggregator
import com.apm.core.privacy.DefaultSanitizationRules
import com.apm.core.privacy.PiiSanitizer
import com.apm.core.privacy.freezeEventField
import com.apm.core.throttle.RateLimiter
import com.apm.core.throttle.ManagedDynamicConfigProvider
import com.apm.core.selfmonitor.AutoThrottleController
import com.apm.core.selfmonitor.AutoThrottleDecision
import com.apm.core.selfmonitor.SdkSelfMonitor
import com.apm.core.selfmonitor.publishSdkHealthReport
import com.apm.core.diagnostics.ApmDiagnostics
import com.apm.core.diagnostics.DiagnosticLevel
import com.apm.core.diagnostics.HostIntegrationRegistry
import com.apm.uploader.ApmUploader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Runs independent internal-error sinks without allowing one recoverable failure to block the other. */
internal inline fun recordInternalErrorSafely(
    selfMonitorSink: () -> Unit,
    diagnosticsSink: () -> Unit
) {
    try {
        selfMonitorSink()
    } catch (_: Exception) {
        // The diagnostics sink must still receive the original failure.
    }
    try {
        diagnosticsSink()
    } catch (_: Exception) {
        // Diagnostics failures cannot recurse through the no-throw error boundary.
    }
}

/** Captures an immutable host context while degrading every recoverable provider exception. */
internal inline fun captureBizContextSafely(
    provider: BizContextProvider,
    onError: (Exception) -> Unit
): Map<String, String> {
    return try {
        provider.currentContext().toMap()
    } catch (error: Exception) {
        onError(error)
        emptyMap()
    }
}

/** Freezes host-owned event fields before a lazy dispatcher observes them. */
internal fun snapshotEventFields(fields: Map<String, Any?>): Map<String, Any?> =
    fields.mapValues { (_, value) -> freezeEventField(value) }

/** Freezes host-owned event extras before a lazy dispatcher observes them. */
internal fun snapshotEventExtras(extras: Map<String, String>): Map<String, String> = extras.toMap()

/** Freezes every host-owned event map before an asynchronous hand-off. */
internal fun snapshotEvent(event: ApmEvent): ApmEvent {
    val snapshot = event.copy(
        fields = snapshotEventFields(event.fields),
        globalContext = event.globalContext.toMap(),
        extras = event.extras.toMap()
    )
    return event.occurrence?.let(snapshot::withOccurrenceContext) ?: snapshot
}

/** Runs one recoverable lifecycle phase and leaves fatal VM errors visible. */
internal inline fun runRecoverableBoundary(
    block: () -> Unit,
    onFailure: (Exception) -> Unit
): Boolean {
    return try {
        block()
        true
    } catch (error: Exception) {
        onFailure(error)
        false
    }
}

/**
 * APM 框架统一入口。单例对象。
 *
 * 职责：
 * - 初始化框架基础设施（存储、上传、限流）
 * - 管理模块注册和生命周期
 * - 提供统一的事件发射接口
 *
 * 使用方式：
 * ```kotlin
 * Apm.init(application, ApmConfig())
 * Apm.register(MemoryModule())
 * ```
 */
object Apm {

    /** 已注册的模块列表。CopyOnWriteArrayList 保证并发安全。 */
    private val modules = CopyOnWriteArrayList<ApmModule>()

    /** 框架运行状态。非 null 表示已初始化。 */
    @Volatile
    private var state: State? = null

    /** Sticky process-local consent revocation gate; explicit grant is required before re-init. */
    @Volatile
    private var collectionConsentRevoked: Boolean = false

    /** 初始化锁，防止多线程并发 init 导致竞态条件。 */
    private val initLock = Any()

    /** Keeps init excluded until runtime or dormant cleanup finishes; guarded by [initLock]. */
    private var cleanupInProgress = false

    /** Runtime being retired outside [initLock], available to concurrent consent closure. */
    private var retiringState: State? = null

    /**
     * 初始化 APM 框架。须在主线程调用；同一时刻只保留一个运行时会话，
     * 已初始化时重复调用直接返回，stop/同意撤回清理完成后可再次 init。
     *
     * 执行流程：
     * 1. 加锁检查是否已初始化（防重入）
     * 2. 检查进程策略，子进程可能跳过初始化
     * 3. 创建存储、上传、限流、分发器等基础设施
     * 4. 启动所有已注册的模块
     *
     * @param application 宿主 Application
     * @param config 全局配置
     */
    fun init(application: Application, config: ApmConfig) {
        initInternal(application, config, occurrenceContext = null)
    }

    /**
     * Initializes schema-V3 delivery with an occurrence identity frozen before durable hand-off.
     *
     * This additive overload keeps [ApmConfig]'s published data-class constructor/copy ABI intact.
     * [occurrenceContext] is snapshotted during initialization; later host mutations cannot rewrite
     * events already queued in the outbox.
     */
    fun init(
        application: Application,
        config: ApmConfig,
        occurrenceContext: ApmOccurrenceContext
    ) {
        initInternal(application, config, occurrenceContext)
    }

    /** Shared initialization path for the compatibility and occurrence-aware public overloads. */
    private fun initInternal(
        application: Application,
        config: ApmConfig,
        occurrenceContext: ApmOccurrenceContext?
    ) {
        synchronized(initLock) {
            check(!cleanupInProgress) { "APM cleanup is still in progress; retry init after cleanup completes" }
            if (state != null) {
                return
            }
            check(!collectionConsentRevoked) {
                "APM collection consent is revoked; call grantCollectionConsent after host consent"
            }
            config.validateForRuntime(occurrenceContext)
            try {
                doInit(application, config, occurrenceContext)
            } catch (error: Exception) {
                // Preserve partial-init evidence locally, then close only the diagnostics writer thread.
                ApmDiagnostics.record(
                    DiagnosticLevel.ERROR,
                    CORE_MODULE,
                    ERROR_CODE_INIT,
                    MESSAGE_INIT_FAILED,
                    error
                )
                ApmDiagnostics.flush(DIAGNOSTICS_FLUSH_TIMEOUT_MS)
                ApmDiagnostics.shutdown()
                throw error
            }
        }
    }

    /**
     * 实际初始化逻辑。已由外部 synchronized 保证线程安全。
     */
    private fun doInit(
        application: Application,
        inputConfig: ApmConfig,
        inputOccurrenceContext: ApmOccurrenceContext?
    ) {
        // Freeze host-owned collections once so background work observes one immutable runtime view.
        val config = inputConfig.snapshotForRuntime()
        val occurrenceContext = inputOccurrenceContext?.copy(
            nativeFrames = inputOccurrenceContext.nativeFrames.toList()
        )
        val processName = application.currentProcessNameCompat()
        // Diagnostics starts before event storage and upload so their initialization failures remain inspectable.
        val diagnostics = ApmDiagnostics.initialize(application, config.diagnostics, processName)
        val logger = AndroidApmLogger(config.debugLogging, diagnostics)
        diagnostics?.record(
            DiagnosticLevel.INFO,
            CORE_MODULE,
            EVENT_DIAGNOSTIC_SESSION_START,
            MESSAGE_INIT_STARTED,
            null
        )
        HostIntegrationRegistry.beginSession()

        // 根据进程策略决定是否跳过非主进程
        if (config.processStrategy == ProcessStrategy.MAIN_PROCESS_ONLY &&
            !application.isMainProcessCompat()
        ) {
            logger.d("Skip init in non-main process: $processName")
            HostIntegrationRegistry.endSession()
            ApmDiagnostics.shutdown()
            return
        }

        var stagedStore: EventStore? = null
        var stagedUploader: ApmUploader? = null
        var stagedDispatcher: ApmDispatcher? = null
        var stagedCoordinator: ProcessEventCoordinator? = null
        var stagedMonitoringExecutor: ScheduledExecutorService? = null
        var stagedBizContextSource: BizContextSnapshotSource? = null
        try {
        // Self-monitoring exists before storage so capacity rejection and eviction are observable from first write.
        val selfMonitor = if (config.enableSelfMonitoring) {
            SdkSelfMonitor(config.selfMonitorIntervalMs)
        } else {
            null
        }
        val bizContextSource = BizContextSnapshotSource(
            provider = config.bizContextProvider,
            mode = config.bizContextCaptureMode,
            refreshIntervalMs = config.bizContextRefreshIntervalMs,
            onError = { error -> recordInternalError(ERROR_TAG_BIZ_CONTEXT, error) }
        )
        stagedBizContextSource = bizContextSource
        val isUploaderProcess = application.isMainProcessCompat()
        val ipcForwardOnly = config.enableMultiProcessCoordination && !isUploaderProcess
        // 创建本地存储：多进程转发子进程只写 IPC 目录，不打开共享 SQLite outbox 或启动持久上传器，
        // 避免与主进程竞争数据库锁或从子进程发起网络上传。
        val store: EventStore = if (ipcForwardOnly) {
            IpcForwardOnlyEventStore()
        } else {
            when (config.storageType) {
                StorageType.SQLITE -> {
                    val dbHelper = EventDbHelper(application)
                    SQLiteEventStore(
                        dbHelper = dbHelper,
                        maxPayloadBytes = config.maxStoredPayloadBytes,
                        maxEventPayloadBytes = config.maxEventPayloadBytes
                    )
                }
                StorageType.FILE -> {
                    // FILE 存储不实现 PendingEventStore，持久 outbox（崩溃/重启重放、
                    // 成功确认删除）会被静默关闭，上传退化为尽力而为——显式警告接入方
                    logger.w(
                        "StorageType.FILE has no durable outbox: uploads are " +
                            "fire-and-forget and events are not replayed after restart. " +
                            "Use StorageType.SQLITE for durable delivery."
                    )
                    FileEventStore(application)
                }
            }
        }
        stagedStore = store

        // 上传通道：子进程纯 IPC 转发不构造真实网络上传器；主进程按显式 uploader / endpoint 推导。
        val uploader: ApmUploader = if (ipcForwardOnly) {
            IpcForwardOnlyApmUploader()
        } else {
            UploaderFactory.create(
                config = config,
                durableStore = store is com.apm.storage.PendingEventStore,
                logger = logger.withComponent(UPLOADER_MODULE)
            )
        }
        stagedUploader = uploader

        // 限流器：按 module/name 分桶，超出配额的事件被丢弃
        val rateLimiter = if (config.rateLimitEventsPerWindow > 0) {
            RateLimiter(config.rateLimitEventsPerWindow, config.rateLimitWindowMs)
        } else null

        // 聚合器：高频 METRIC 事件滑动窗口聚合 + ALERT 栈指纹去重
        val aggregator = if (config.enableAggregation) {
            EventAggregator(
                windowMs = config.aggregationWindowMs,
                enabled = true,
                logger = logger.withComponent(AGGREGATION_MODULE)
            )
        } else null

        // PII 脱敏器：上报前自动去除手机号/邮箱/身份证/敏感URL参数
        val piiSanitizer = if (config.enablePiiSanitization) {
            PiiSanitizer(
                rules = DefaultSanitizationRules.all() + config.customSanitizationRules,
                logger = logger.withComponent(PRIVACY_MODULE)
            )
        } else null

        // 组装分发器和上下文
        val dispatcher = ApmDispatcher(
            store = store,
            uploader = uploader,
            logger = logger.withComponent(DISPATCHER_MODULE),
            rateLimiter = rateLimiter,
            dynamicConfigProvider = config.dynamicConfigProvider,
            aggregator = aggregator,
            piiSanitizer = piiSanitizer,
            selfMonitor = selfMonitor,
            retryPolicy = com.apm.uploader.RetryPolicy(
                maxRetries = if (config.enableRetry) config.maxRetries else 0,
                baseDelayMs = config.retryBaseDelayMs
            ),
            uploadBatchSize = config.uploadBatchSize,
            uploadLeaseDurationMs = config.uploadLeaseDurationMs,
            maxQueuedBytes = config.maxDispatcherQueueBytes,
            enableModuleIsolation = config.enableDispatcherModuleIsolation,
            moduleIsolationHighWatermarkPercent = config.dispatcherIsolationHighWatermarkPercent,
            maxModuleQueueSharePercent = config.dispatcherMaxModuleQueueSharePercent
        )
        stagedDispatcher = dispatcher
        val processCoordinator = if (config.enableMultiProcessCoordination) {
            val coordinator = ProcessEventCoordinator(
                context = application,
                isUploaderProcess = isUploaderProcess,
                maxPendingBytes = config.maxIpcPendingBytes,
                maxEventPayloadBytes = config.maxEventPayloadBytes,
                maxFileBytes = config.maxIpcFileBytes,
                maxDirectoryBytes = config.maxIpcDirectoryBytes
            )
            stagedCoordinator = coordinator
            coordinator.onRemoteEventResult = { event ->
                if (event.priority == ApmPriority.CRITICAL) {
                    dispatcher.dispatchCriticalSync(event)
                } else {
                    // Queue admission is the downstream hand-off point for ordinary events:
                    // returning false retains the ready file for at-least-once retry.
                    dispatcher.dispatchWithResult(event)
                }
            }
            coordinator.onDrop = { priority, reason -> selfMonitor?.recordDrop(priority, reason) }
            coordinator.start()
            coordinator
        } else {
            null
        }
        stagedCoordinator = processCoordinator
        val context = ApmContext(
            application = application,
            config = config,
            processName = processName,
            logger = logger,
            dispatcher = dispatcher,
            processCoordinator = processCoordinator,
            isUploaderProcess = isUploaderProcess,
            occurrenceContext = occurrenceContext
        )
        context.selfMonitor = selfMonitor
        val monitoringExecutor = createSelfMonitoringExecutor(config, selfMonitor, context)
        stagedMonitoringExecutor = monitoringExecutor
        val newState = State(
            context = context,
            store = store,
            dispatcher = dispatcher,
            processCoordinator = processCoordinator,
            selfMonitorExecutor = monitoringExecutor,
            bizContextSource = bizContextSource,
            // processName 与冻结 defaultContext 在运行期不变，其保留字节估算只需计算一次
            retentionBaseBytes = ApmEventSizeEstimator.constantRetentionBytes(
                processName = context.processName,
                defaultContext = context.config.defaultContext,
                occurrence = occurrenceContext
            )
        )
        state = newState

        // Async mode starts only after state publication so failures reach both health and diagnostics.
        bizContextSource.start()

        // A managed provider refreshes asynchronously. Cached verified values are already visible
        // to the initial module pass; later changes reconcile module lifecycle through the callback.
        val managedDynamicConfig = config.dynamicConfigProvider as? ManagedDynamicConfigProvider
        if (managedDynamicConfig != null) {
            runRecoverableBoundary(
                block = { managedDynamicConfig.start { reconcileDynamicModules(newState) } },
                onFailure = { error -> recordInternalError(ERROR_TAG_DYNAMIC_CONFIG_START, error) }
            )
        }

        // 启动所有已注册的模块
        modules.forEach(::startModule)
        logger.d("APM initialized in process=$processName modules=${modules.size}")
        } catch (error: Exception) {
            // Publish nothing after failure and release completed stages in reverse ownership order.
            state = null
            cleanupInitializationFailure(
                bizContextSource = stagedBizContextSource,
                monitoringExecutor = stagedMonitoringExecutor,
                coordinator = stagedCoordinator,
                dispatcher = stagedDispatcher,
                uploader = stagedUploader,
                store = stagedStore
            )
            HostIntegrationRegistry.endSession()
            throw error
        }
    }

    /**
     * 注册功能模块。可在 init 前或 init 后调用。
     * - init 前：加入队列，等 init 时统一启动
     * - init 后：立即初始化并启动
     * 同一会话内同名模块不重复注册；stop/revoke 完成时注册表清空，
     * 新会话须重新 register（同名模块可再次注册）。
     *
     * @param module 要注册的模块实例
     */
    fun register(module: ApmModule) {
        synchronized(initLock) {
            // The duplicate check and insertion must be one atomic operation.
            if (modules.any { it.name == module.name }) {
                return
            }
            modules += module
            // 如果框架已初始化，立即启动新注册的模块
            if (state != null) {
                startModule(module)
            }
        }
    }

    /**
     * 停止 APM 框架。停止所有模块并关闭分发器。
     * 调用后框架进入未初始化状态，可重新 init。
     */
    fun stop() {
        val currentState = synchronized(initLock) {
            val active = state ?: return
            // 先切断新的事件入口并释放旧会话模块注册表，避免清理期间新 register 的模块被尾声清空误删。
            cleanupInProgress = true
            retiringState = active
            state = null
            modules.clear()
            active
        }
        try {
            cleanupSafely(ERROR_TAG_STOP_DYNAMIC_CONFIG) {
                (currentState.context.config.dynamicConfigProvider as? ManagedDynamicConfigProvider)?.stop()
            }
            cleanupSafely(ERROR_TAG_STOP_BIZ_CONTEXT) { currentState.bizContextSource.stop() }
            cleanupSafely(ERROR_TAG_STOP_MONITOR) { currentState.selfMonitorExecutor?.shutdownNow() }
            cleanupSafely(ERROR_TAG_STOP_COORDINATOR) { currentState.processCoordinator?.stop() }
            currentState.startedModules.forEach { module ->
                cleanupSafely("$ERROR_TAG_STOP_MODULE_PREFIX${module.name}") { module.onStop() }
            }
            currentState.startedModules.clear()
            HostIntegrationRegistry.endSession()
            cleanupSafely(ERROR_TAG_STOP_DISPATCHER) { currentState.dispatcher.shutdown() }
            try {
                ApmDiagnostics.record(
                    DiagnosticLevel.INFO,
                    CORE_MODULE,
                    EVENT_DIAGNOSTIC_SESSION_STOP,
                    MESSAGE_STOPPED,
                    null
                )
                ApmDiagnostics.flush(DIAGNOSTICS_FLUSH_TIMEOUT_MS)
            } finally {
                // Diagnostics closes last so cleanup degradation remains inspectable.
                ApmDiagnostics.shutdown()
            }
        } finally {
            finishLifecycleCleanup()
        }
    }

    /** Releases transition ownership only after every old-runtime cleanup phase has returned. */
    private fun finishLifecycleCleanup() {
        synchronized(initLock) {
            retiringState = null
            cleanupInProgress = false
        }
    }

    /**
     * 发射 APM 事件。这是模块上报数据的统一入口。
     *
     * @param module 模块名，如 "memory"、"crash"
     * @param name 事件名，如 "memory_snapshot"、"java_crash"
     * @param kind 事件类型（METRIC/ALERT/FILE）
     * @param severity 严重级别（DEBUG/INFO/WARN/ERROR/FATAL）
     * @param priority 事件优先级（LOW/NORMAL/HIGH/CRITICAL）
     * @param scene 当前场景（如 Activity 类名）
     * @param foreground 是否前台
     * @param fields 事件指标数据
     * @param extras 附加键值对
     */
    fun emit(
        module: String,
        name: String,
        kind: ApmEventKind = ApmEventKind.METRIC,
        severity: ApmSeverity = ApmSeverity.INFO,
        priority: ApmPriority = ApmPriority.NORMAL,
        scene: String? = null,
        foreground: Boolean? = null,
        fields: Map<String, Any?> = emptyMap(),
        extras: Map<String, String> = emptyMap()
    ) {
        val currentState = state ?: return
        // 只在调用线程捕获必须反映发射现场的信息：时间戳、线程名、业务上下文快照；
        // 上下文 map 合并等分配开销推迟到 dispatcher worker 线程执行
        val timestamp = ApmClock.wallTimeMillis()
        val threadName = Thread.currentThread().name
        val bizContext = captureBizContext(currentState)
        // Host callers may reuse mutable maps after emit returns. Freeze the occurrence payload
        // before handing it to a lazy worker so later mutation cannot rewrite the captured event.
        val fieldSnapshot = snapshotEventFields(fields)
        val extrasSnapshot = snapshotEventExtras(extras)
        // 进程级常量（基础开销 + processName + 冻结 defaultContext）已在 init 时预计算，
        // 发射线程只累加每次变化的部分
        val estimatedBytes = ApmEventSizeEstimator.estimate(
            module = module,
            name = name,
            threadName = threadName,
            scene = scene,
            fields = fieldSnapshot,
            constantBaseBytes = currentState.retentionBaseBytes,
            secondaryContext = bizContext,
            extras = extrasSnapshot
        )
        currentState.context.emitLazy(priority, module, estimatedBytes) {
            buildEvent(
                currentState, module, name, kind, severity, priority, scene, foreground,
                fieldSnapshot, extrasSnapshot, timestamp, threadName, bizContext
            )
        }
    }

    /**
     * Synchronously publishes a CRITICAL event to the local SQLite or cross-process hand-off.
     *
     * A caller-supplied lower priority is promoted to [ApmPriority.CRITICAL] so this dedicated API
     * cannot accidentally weaken its own storage ordering and retention guarantees. This method
     * never performs a blocking network request.
     *
     * @return true when the complete event reached the local hand-off point
     */
    fun emitCriticalSync(
        module: String,
        name: String,
        kind: ApmEventKind = ApmEventKind.ALERT,
        severity: ApmSeverity = ApmSeverity.FATAL,
        priority: ApmPriority = ApmPriority.CRITICAL,
        scene: String? = null,
        foreground: Boolean? = null,
        fields: Map<String, Any?> = emptyMap(),
        extras: Map<String, String> = emptyMap()
    ): Boolean {
        val currentState = state ?: return false
        // 专用同步交接一律提升到最强存储优先级，调用方传入的较低优先级不生效。
        val effectivePriority = ApmPriority.CRITICAL
        // critical 路径保持全同步：立即构建并持久化
        val event = buildEvent(
            currentState, module, name, kind, severity, effectivePriority, scene, foreground,
            fields, extras,
            timestamp = ApmClock.wallTimeMillis(),
            threadName = Thread.currentThread().name,
            bizContext = captureBizContext(currentState)
        )
        return currentState.context.emitCriticalSync(event)
    }

    /** Binds delayed module work to its captured runtime without holding a lock across host callbacks. */
    internal fun emitInSession(
        source: ApmContext,
        event: ApmEvent,
        critical: Boolean,
        handoffGuard: (() -> Boolean) -> Boolean = { handoff -> handoff() }
    ): Boolean {
        val currentState = state ?: return false
        if (!currentState.context.sharesRuntime(source)) return false
        val bizContext = captureBizContext(currentState)
        val frozen = snapshotEvent(event)
        val snapshot = frozen.copy(
            globalContext = currentState.context.config.defaultContext + bizContext + frozen.globalContext,
            processName = frozen.processName.ifEmpty { source.processName },
            priority = if (critical) ApmPriority.CRITICAL else event.priority
        )
        val occurrenceBound = frozen.occurrence?.let(snapshot::withOccurrenceContext) ?: snapshot
        // A stop/re-init or reentrant provider cannot turn this captured context into the new runtime.
        return handoffGuard {
            if (state !== currentState) {
                false
            } else if (critical) {
                source.emitCriticalSync(occurrenceBound)
            } else {
                source.emit(occurrenceBound)
                true
            }
        }
    }

    /**
     * 记录一次 SDK 内部错误。
     *
     * 供各监控模块在捕获并降级处理异常时调用，把原本"静默吞掉"的
     * 失败变为自监控计数与独立本地诊断记录，便于发现监控能力自身的退化。
     * 正常运行时同时累计健康指标；普通运行状态尚未发布但诊断运行时已建立时，
     * 仍保留结构化错误。本方法自身绝不抛出异常。
     *
     * @param tag 错误来源标签（如 "ipc_write"、"fps_frame_metrics_register"）
     * @param error 捕获到的异常，可为 null
     */
    fun recordInternalError(tag: String, error: Throwable? = null) {
        recordInternalErrorSafely(
            selfMonitorSink = { state?.context?.selfMonitor?.recordInternalError(tag) },
            diagnosticsSink = {
                // Structured diagnostics remain independent of debugLogging and the normal event pipeline.
                ApmDiagnostics.record(
                    DiagnosticLevel.ERROR,
                    CORE_MODULE,
                    tag,
                    MESSAGE_INTERNAL_ERROR,
                    error
                )
            }
        )
    }

    /**
     * Requests an immediate background business-context refresh in async cached mode.
     *
     * Calls are coalesced and never invoke [BizContextProvider] on the caller. Use this after
     * login, logout, tenant switches, or other context changes to reduce periodic-cache staleness.
     *
     * @return true when a new refresh task was accepted
     */
    fun refreshBizContext(): Boolean = state?.bizContextSource?.requestRefresh() ?: false

    /** Captures an immutable caller or cached context without allowing provider failures into business code. */
    private fun captureBizContext(currentState: State): Map<String, String> {
        return currentState.bizContextSource.capture()
    }

    /**
     * 读取最近的事件记录。用于 Debug 面板展示。
     *
     * @param limit 最大返回条数
     * @return line protocol 格式的事件列表，最新在前
     */
    fun recentEvents(limit: Int = 20): List<String> {
        return state?.store?.readRecent(limit).orEmpty()
    }

    /** 框架是否已初始化。 */
    fun isInitialized(): Boolean = state != null

    /**
     * 启动单个模块。调用 onInitialize → onStart。
     * 异常不会外泄，仅记录日志。
     */
    private fun startModule(module: ApmModule) {
        val currentState = state ?: return
        if (currentState.startedModules.any { it.name == module.name }) {
            return
        }
        if (module.name in currentState.autoThrottledModules) {
            currentState.context.logger.d("Skip module=${module.name}: held by automatic throttling")
            return
        }
        if (!shouldModuleRun(currentState, module)) {
            currentState.context.logger.d(
                "Skip module=${module.name}: excluded by process or dynamic configuration"
            )
            return
        }
        runRecoverableBoundary(
            block = {
            val moduleContext = currentState.context.withLogger(
                currentState.context.logger.withComponent(module.name)
            )
            module.onInitialize(moduleContext)
            try {
                module.onStart()
            } catch (error: Exception) {
                // onStart 可能已注册监听/线程；模块不会进入 startedModules，stop 也就永远不会
                // 调用它的 onStop。这里立即释放已建立的资源，再把失败交给外层边界。
                runRecoverableBoundary(
                    block = { module.onStop() },
                    onFailure = { cleanupError ->
                        currentState.context.logger.e(
                            "Failed to clean up module=${module.name} after start failure",
                            cleanupError
                        )
                    }
                )
                throw error
            }
            currentState.startedModules += module
            currentState.context.logger.d("Started module=${module.name}")
            },
            onFailure = { error -> currentState.context.logger.e("Failed to start module=${module.name}", error) }
        )
    }

    /**
     * Reconciles already registered modules after a verified dynamic-config view changes.
     *
     * The provider callback may run on a background thread, so the same init lock serializes it
     * with register/init/stop. Modules excluded by the emergency `apm.enabled` switch or their
     * individual flag are stopped; newly enabled modules are initialized and started.
     */
    private fun reconcileDynamicModules(expectedState: State) {
        synchronized(initLock) {
            val currentState = state ?: return
            // A provider may finish an old callback after stop or even after a new init.
            if (currentState !== expectedState) return
            for (module in modules) {
                val started = currentState.startedModules.any { startedModule ->
                    startedModule.name == module.name
                }
                val shouldRun = shouldModuleRun(currentState, module)
                if (shouldRun && !started) {
                    startModule(module)
                } else if (!shouldRun && started) {
                    val stopped = runRecoverableBoundary(
                        block = { module.onStop() },
                        onFailure = { error ->
                            currentState.context.logger.e(
                                "Failed to apply dynamic stop module=${module.name}",
                                error
                            )
                        }
                    )
                    if (stopped) {
                        currentState.startedModules.remove(module)
                        currentState.context.logger.w("Dynamic config stopped module=${module.name}")
                    }
                }
            }
        }
    }

    /**
     * Records a new host consent grant and allows a later [init] call.
     *
     * This method does not restart the SDK automatically. The host must call [init] with a fresh
     * configuration after obtaining consent so credentials and privacy context are also refreshed.
     */
    fun grantCollectionConsent() {
        synchronized(initLock) {
            collectionConsentRevoked = false
        }
    }

    /** Returns whether collection has been revoked in this Android process since the last grant. */
    fun isCollectionConsentRevoked(): Boolean = collectionConsentRevoked

    /**
     * Revokes collection consent, stops delivery without draining, and clears pending telemetry.
     *
     * The revocation gate is sticky for this process. Every app process using the SDK must invoke
     * this API when consent changes; a later opt-in requires [grantCollectionConsent] and [init].
     *
     * @return process-local queue, outbox, and IPC cleanup outcome
     */
    fun revokeCollectionConsent(): ConsentRevocationResult {
        return revokeCollectionConsentInternal(application = null)
    }

    /**
     * Revokes consent and also clears dormant telemetry when the SDK is not currently initialized.
     *
     * Passing [application] lets the SDK locate a previous process session's SQLite/file outbox and
     * IPC hand-off directory. Hosts should prefer this overload for cold-start opt-out handling.
     * Every Android process that can initialize the SDK must still invoke revocation to close its
     * in-memory producers before the shared app-private artifacts are erased. Call from a worker
     * thread because dormant SQLite/file cleanup performs synchronous app-private IO.
     *
     * @param application host application used to locate app-private telemetry
     * @return process-local runtime and persisted-artifact cleanup outcome
     */
    fun revokeCollectionConsent(application: Application): ConsentRevocationResult {
        return revokeCollectionConsentInternal(application)
    }

    /** Executes active-runtime shutdown and optional cold-start artifact erasure. */
    private fun revokeCollectionConsentInternal(application: Application?): ConsentRevocationResult {
        val currentState = synchronized(initLock) {
            collectionConsentRevoked = true
            if (cleanupInProgress) {
                // Close admission immediately (including child-process IPC), without racing a second erase.
                retiringState?.dispatcher?.closeDeliveryForConsentRevocation()
                retiringState?.processCoordinator?.closeForConsentRevocation()
                return unresolvedConsentCleanup(retiringState != null)
            }
            val active = state
            cleanupInProgress = true
            retiringState = active
            active?.dispatcher?.closeDeliveryForConsentRevocation()
            active?.processCoordinator?.closeForConsentRevocation()
            state = null
            if (active != null) {
                modules.clear()
            }
            active
        }
        try {
            val resolvedApplication = application ?: currentState?.context?.application
            if (currentState == null) {
                return resolvedApplication?.let(::clearDormantTelemetryForConsentRevocation)
                    ?: ConsentRevocationResult(
                        wasInitialized = false,
                        discardedQueuedEventCount = 0,
                        clearedStoredEventCount = null,
                        clearedIpcFileCount = 0,
                        ipcFilesCleared = false,
                        storageCleared = false
                    )
            }

            cleanupSafely(ERROR_TAG_STOP_DYNAMIC_CONFIG) {
                (currentState.context.config.dynamicConfigProvider as? ManagedDynamicConfigProvider)?.stop()
            }
            cleanupSafely(ERROR_TAG_STOP_BIZ_CONTEXT) { currentState.bizContextSource.stop() }
            cleanupSafely(ERROR_TAG_STOP_MONITOR) { currentState.selfMonitorExecutor?.shutdownNow() }

            val ipcCleanup = try {
                currentState.processCoordinator?.stopAndClearForConsentRevocation()
                    ?: IpcConsentCleanupResult(clearedFileCount = 0, allFilesCleared = true)
            } catch (error: Exception) {
                recordInternalError(ERROR_TAG_CONSENT_IPC_CLEAR, error)
                IpcConsentCleanupResult(clearedFileCount = 0, allFilesCleared = false)
            }
            currentState.startedModules.forEach { module ->
                cleanupSafely("$ERROR_TAG_STOP_MODULE_PREFIX${module.name}") { module.onStop() }
            }
            currentState.startedModules.clear()

            HostIntegrationRegistry.endSession()
            val storageCleanup = currentState.dispatcher.shutdownForConsentRevocation()
            try {
                ApmDiagnostics.record(
                    DiagnosticLevel.INFO,
                    CORE_MODULE,
                    EVENT_DIAGNOSTIC_CONSENT_REVOKED,
                    MESSAGE_CONSENT_REVOKED,
                    null
                )
                ApmDiagnostics.flush(DIAGNOSTICS_FLUSH_TIMEOUT_MS)
            } finally {
                ApmDiagnostics.shutdown()
            }
            // Do not reopen shared files if an in-flight handoff prevented proven active cleanup.
            val dormantCleanup = if (storageCleanup.storageCleared) {
                resolvedApplication?.let(::clearDormantTelemetryForConsentRevocation)
            } else null
            return ConsentRevocationResult(
                wasInitialized = true,
                discardedQueuedEventCount = storageCleanup.discardedQueuedEventCount,
                clearedStoredEventCount = combineNullableCounts(
                    storageCleanup.clearedStoredEventCount,
                    dormantCleanup?.clearedStoredEventCount
                ),
                clearedIpcFileCount = ipcCleanup.clearedFileCount +
                    (dormantCleanup?.clearedIpcFileCount ?: 0),
                ipcFilesCleared = if (currentState.processCoordinator != null) {
                    ipcCleanup.allFilesCleared && (dormantCleanup?.ipcFilesCleared ?: true)
                } else {
                    // 未启用协调器时只有 dormantCleanup 真正扫描并清理了 IPC 目录；跳过时不得宣称已清理。
                    dormantCleanup?.ipcFilesCleared == true
                },
                storageCleared = storageCleanup.storageCleared &&
                    (dormantCleanup?.storageCleared ?: true)
            ).withUploadWorkerStopped(storageCleanup.uploadWorkerStopped)
        } finally {
            finishLifecycleCleanup()
        }
    }

    /** Reports concurrent cleanup as unproven so the host can retry after its owner finishes. */
    private fun unresolvedConsentCleanup(wasInitialized: Boolean): ConsentRevocationResult =
        ConsentRevocationResult(
            wasInitialized = wasInitialized,
            discardedQueuedEventCount = 0,
            clearedStoredEventCount = null,
            clearedIpcFileCount = 0,
            ipcFilesCleared = false,
            storageCleared = false
        )

    /** Clears every supported persisted event path when no active runtime owns the stores. */
    private fun clearDormantTelemetryForConsentRevocation(
        application: Application
    ): ConsentRevocationResult = EventDeliveryBarrier.erase {
        clearDormantTelemetryUnderBarrier(application)
    } ?: ConsentRevocationResult(
        wasInitialized = false,
        discardedQueuedEventCount = 0,
        clearedStoredEventCount = null,
        clearedIpcFileCount = 0,
        ipcFilesCleared = false,
        storageCleared = false
    )

    /** Opens dormant stores only while earlier session handoffs are excluded. */
    private fun clearDormantTelemetryUnderBarrier(application: Application): ConsentRevocationResult {
        var sqliteCount: Int? = null
        val sqliteCleared = try {
            val sqliteStore = SQLiteEventStore(EventDbHelper(application))
            try {
                sqliteCount = sqliteStore.pendingCount()
                sqliteStore.clear()
                true
            } finally {
                sqliteStore.close()
            }
        } catch (error: Exception) {
            recordInternalError(ERROR_TAG_CONSENT_STORAGE_CLEAR, error)
            false
        }
        val fileCleared = try {
            val fileStore = FileEventStore(application)
            try {
                fileStore.clear()
                true
            } finally {
                fileStore.close()
            }
        } catch (error: Exception) {
            recordInternalError(ERROR_TAG_CONSENT_STORAGE_CLEAR, error)
            false
        }
        val ipcCleanup = try {
            ProcessEventCoordinator.clearConsentArtifacts(application)
        } catch (error: Exception) {
            recordInternalError(ERROR_TAG_CONSENT_IPC_CLEAR, error)
            IpcConsentCleanupResult(clearedFileCount = 0, allFilesCleared = false)
        }
        return ConsentRevocationResult(
            wasInitialized = false,
            discardedQueuedEventCount = 0,
            clearedStoredEventCount = sqliteCount,
            clearedIpcFileCount = ipcCleanup.clearedFileCount,
            ipcFilesCleared = ipcCleanup.allFilesCleared,
            storageCleared = sqliteCleared && fileCleared
        )
    }

    /** Adds supported cleanup counts while preserving unknown-count semantics. */
    private fun combineNullableCounts(first: Int?, second: Int?): Int? {
        return if (first == null && second == null) null else (first ?: 0) + (second ?: 0)
    }

    /** Resolves process, global kill switch, module flag, and gray-release eligibility. */
    private fun shouldModuleRun(currentState: State, module: ApmModule): Boolean {
        val config = currentState.context.config
        val processAllowed = ProcessModuleFilter.shouldRunInCurrentProcess(
            moduleName = module.name,
            processName = currentState.context.processName,
            packageName = currentState.context.application.packageName,
            strategy = config.processStrategy,
            customMapping = config.customProcessModules
        )
        if (!processAllowed) {
            return false
        }
        return try {
            val globallyEnabled = config.dynamicConfigProvider.getBoolean(
                DYNAMIC_KEY_APM_ENABLED,
                true
            )
            val moduleEnabled = config.dynamicConfigProvider.getBoolean(
                "$DYNAMIC_KEY_MODULE_ENABLED_PREFIX${module.name}$DYNAMIC_KEY_MODULE_ENABLED_SUFFIX",
                true
            )
            // 优先使用显式 user_id，匿名场景回退稳定 installationId 供百分比灰度稳定分桶
            val userId = config.defaultContext[CONTEXT_USER_ID]?.takeIf { it.isNotEmpty() }
                ?: config.resourceContext.installationId.takeIf { it.isNotEmpty() }
            val grayEnabled = config.grayController?.isEnabled(
                feature = "$GRAY_FEATURE_MODULE_PREFIX${module.name}",
                userId = userId,
                defaultValue = true
            ) ?: true
            globallyEnabled && moduleEnabled && grayEnabled
        } catch (error: Exception) {
            // A custom provider cannot break host initialization; preserve prior default behavior.
            recordInternalError(ERROR_TAG_DYNAMIC_CONFIG_READ, error)
            true
        }
    }

    /**
     * Builds an event with a consistent caller and business context snapshot.
     *
     * 时间戳、线程名与业务上下文由调用方在发射现场捕获后传入，
     * 使本方法可以安全地在 dispatcher worker 线程延迟执行
     * （map 合并的分配开销不再落在发射线程上）。
     *
     * @param timestamp 发射现场的时间戳（毫秒）
     * @param threadName 发射线程名
     * @param bizContext 发射现场的业务上下文快照
     */
    private fun buildEvent(
        currentState: State,
        module: String,
        name: String,
        kind: ApmEventKind,
        severity: ApmSeverity,
        priority: ApmPriority,
        scene: String?,
        foreground: Boolean?,
        fields: Map<String, Any?>,
        extras: Map<String, String>,
        timestamp: Long,
        threadName: String,
        bizContext: Map<String, String>
    ): ApmEvent {
        val config = currentState.context.config
        // 默认上下文与业务上下文合并（在 worker 线程执行）。
        // bizContext 为空（默认）时直接共享冻结的 defaultContext，避免整表复制；
        // SDK 在异步边界冻结 map，下游只读取，共享引用不可被观察
        val mergedContext = if (bizContext.isEmpty()) config.defaultContext else config.defaultContext + bizContext
        return ApmEvent(
            module = module,
            name = name,
            kind = kind,
            severity = severity,
            priority = priority,
            timestamp = timestamp,
            processName = currentState.context.processName,
            threadName = threadName,
            scene = scene,
            foreground = foreground,
            fields = fields,
            globalContext = mergedContext,
            extras = extras
        )
    }

    /**
     * Creates periodic SDK health reporting and automatic throttling.
     */
    private fun createSelfMonitoringExecutor(
        config: ApmConfig,
        monitor: SdkSelfMonitor?,
        expectedContext: ApmContext
    ): ScheduledExecutorService? {
        val intervalMs = monitor?.reportIntervalMs ?: 0L
        if (monitor == null || intervalMs <= 0L) {
            return null
        }
        val previousDiagnosticDrops = AtomicLong(0L)
        val previousDiagnosticWriteFailures = AtomicLong(0L)
        val autoThrottleController = AutoThrottleController()
        return ApmExecutors.newSingleThreadScheduledExecutor(SELF_MONITOR_THREAD_NAME).apply {
            scheduleWithFixedDelay(
                {
                    // 可恢复边界：ScheduledThreadPoolExecutor 会在任务抛出 Exception 后永久取消
                    // 后续执行，sdk_health 与 AutoThrottle 将静默死亡；此处隔离任何可恢复异常。
                    try {
                        val diagnosticsStatus = ApmDiagnostics.status()
                        val droppedDelta = (diagnosticsStatus.droppedRecords -
                            previousDiagnosticDrops.getAndSet(diagnosticsStatus.droppedRecords)).coerceAtLeast(0L)
                        val writeFailureDelta = (diagnosticsStatus.writeFailures -
                            previousDiagnosticWriteFailures.getAndSet(diagnosticsStatus.writeFailures)).coerceAtLeast(0L)
                        val report = monitor.generateReport().withDiagnosticDeltas(
                            droppedCount = droppedDelta,
                            writeFailureCount = writeFailureDelta
                        )
                        publishSdkHealthReport(
                            report = report,
                            diagnosticsSink = { summary ->
                                runInCurrentSession(expectedContext) {
                                    ApmDiagnostics.record(
                                        level = DiagnosticLevel.INFO,
                                        component = CORE_MODULE,
                                        code = EVENT_DIAGNOSTIC_SDK_HEALTH,
                                        message = summary,
                                        error = null
                                    )
                                }
                            },
                            eventSink = { priority, fields ->
                                expectedContext.emitInSession(
                                    ApmEvent(
                                        module = CORE_MODULE,
                                        name = EVENT_SDK_HEALTH,
                                        severity = ApmSeverity.INFO,
                                        priority = priority,
                                        fields = fields,
                                        timestamp = ApmClock.wallTimeMillis(),
                                        processName = expectedContext.processName,
                                        threadName = Thread.currentThread().name
                                    ),
                                    critical = false
                                )
                            }
                        )
                        if (config.enableAutoThrottle) {
                            applyAutoThrottle(autoThrottleController.evaluate(report), expectedContext)
                        }
                    } catch (error: Exception) {
                        recordInternalError(ERROR_TAG_SELF_MONITOR_TICK, error)
                    }
                },
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /** Prevents global sinks from relabeling a delayed health callback as a new runtime's work. */
    private inline fun runInCurrentSession(expectedContext: ApmContext, block: () -> Unit) {
        synchronized(initLock) {
            if (state?.context === expectedContext) block()
        }
    }

    /**
     * Applies one automatic-throttle state transition to module lifecycle.
     *
     * @param decision complete throttle state and modules newly eligible for recovery
     */
    private fun applyAutoThrottle(decision: AutoThrottleDecision, expectedContext: ApmContext) {
        synchronized(initLock) {
            val currentState = state ?: return
            if (currentState.context !== expectedContext) return
            // Mirror the controller's complete state so later registration and config callbacks cannot bypass it.
            currentState.autoThrottledModules.clear()
            currentState.autoThrottledModules.addAll(decision.modulesToThrottle)

            for (module in currentState.startedModules.toList()) {
                if (module.name !in currentState.autoThrottledModules) {
                    continue
                }
                val stopped = runRecoverableBoundary(
                    block = { module.onStop() },
                    onFailure = { error ->
                        currentState.context.logger.e("Failed to auto-throttle module=${module.name}", error)
                        recordInternalError(ERROR_TAG_AUTO_THROTTLE_STOP, error)
                    }
                )
                if (stopped) {
                    currentState.startedModules.remove(module)
                    currentState.context.logger.w("Auto-throttled module=${module.name}")
                }
            }

            for (moduleName in decision.modulesToRecover) {
                val module = modules.firstOrNull { candidate -> candidate.name == moduleName } ?: continue
                // startModule re-evaluates process, signed dynamic-config, and gray-release gates.
                startModule(module)
                if (currentState.startedModules.any { started -> started.name == moduleName }) {
                    currentState.context.logger.w("Auto-throttle recovered module=$moduleName")
                }
            }
        }
    }

    /** Releases partially initialized resources in reverse ownership order. */
    private fun cleanupInitializationFailure(
        bizContextSource: BizContextSnapshotSource?,
        monitoringExecutor: ScheduledExecutorService?,
        coordinator: ProcessEventCoordinator?,
        dispatcher: ApmDispatcher?,
        uploader: ApmUploader?,
        store: EventStore?
    ) {
        cleanupSafely(ERROR_TAG_INIT_BIZ_CONTEXT) { bizContextSource?.stop() }
        cleanupSafely(ERROR_TAG_INIT_MONITOR) { monitoringExecutor?.shutdownNow() }
        cleanupSafely(ERROR_TAG_INIT_COORDINATOR) { coordinator?.stop() }
        if (dispatcher != null) {
            cleanupSafely(ERROR_TAG_INIT_DISPATCHER) { dispatcher.shutdown() }
        } else {
            // Before dispatcher ownership transfers, uploader and store remain independent stages.
            cleanupSafely(ERROR_TAG_INIT_UPLOADER) { uploader?.shutdown() }
            cleanupSafely(ERROR_TAG_INIT_STORE) { store?.close() }
        }
    }

    /** Runs one cleanup phase without preventing later phases from executing. */
    private inline fun cleanupSafely(tag: String, block: () -> Unit) {
        runRecoverableBoundary(block) { error ->
            // Cleanup degradation is routed directly to the independent diagnostics path.
            recordInternalError(tag, error)
        }
    }

    /** 框架运行时状态。 */
    private data class State(
        /** APM 上下文。 */
        val context: ApmContext,
        /** 本地存储。 */
        val store: EventStore,
        /** 事件分发器。 */
        val dispatcher: ApmDispatcher,
        /** Cross-process event coordinator. */
        val processCoordinator: ProcessEventCoordinator?,
        /** SDK self-monitor scheduler. */
        val selfMonitorExecutor: ScheduledExecutorService?,
        /** Business-context caller or asynchronous-cache source. */
        val bizContextSource: BizContextSnapshotSource,
        /** Precomputed constant retention estimate: base overhead + processName + frozen default context. */
        val retentionBaseBytes: Long,
        /** Modules that completed initialization and start successfully. */
        val startedModules: CopyOnWriteArraySet<ApmModule> = CopyOnWriteArraySet(),
        /** Module names held stopped by auto-throttle; guarded by [initLock]. */
        val autoThrottledModules: MutableSet<String> = mutableSetOf()
    )

    /** SDK self-monitor thread name. */
    private const val SELF_MONITOR_THREAD_NAME = "apm-self-monitor"

    /** Core module name used by health events. */
    private const val CORE_MODULE = "core"

    /** Uploader logger component. */
    private const val UPLOADER_MODULE = "uploader"

    /** Aggregation logger component. */
    private const val AGGREGATION_MODULE = "aggregation"

    /** Privacy logger component. */
    private const val PRIVACY_MODULE = "privacy"

    /** Dispatcher logger component. */
    private const val DISPATCHER_MODULE = "dispatcher"

    /** SDK health event name. */
    private const val EVENT_SDK_HEALTH = "sdk_health"

    /** Diagnostic code for SDK session start. */
    private const val EVENT_DIAGNOSTIC_SESSION_START = "session_start"

    /** Diagnostic code for SDK session stop. */
    private const val EVENT_DIAGNOSTIC_SESSION_STOP = "session_stop"

    /** Diagnostic code for explicit host consent revocation. */
    private const val EVENT_DIAGNOSTIC_CONSENT_REVOKED = "consent_revoked"

    /** Diagnostic code for the periodic payload-free SDK health summary. */
    private const val EVENT_DIAGNOSTIC_SDK_HEALTH = "sdk_health"

    /** Diagnostic code for initialization failure. */
    private const val ERROR_CODE_INIT = "init_failed"

    /** Self-monitoring tag for a host business-context provider failure. */
    private const val ERROR_TAG_BIZ_CONTEXT = "biz_context_provider"

    /** Safe initialization-start message. */
    private const val MESSAGE_INIT_STARTED = "APM initialization started"

    /** Safe initialization-failure message. */
    private const val MESSAGE_INIT_FAILED = "APM initialization failed"

    /** Safe internal-error message. */
    private const val MESSAGE_INTERNAL_ERROR = "Internal SDK error"

    /** Safe shutdown message. */
    private const val MESSAGE_STOPPED = "APM stopped"

    /** Payload-free diagnostic message for explicit host consent revocation. */
    private const val MESSAGE_CONSENT_REVOKED = "APM collection consent revoked and local telemetry cleared"

    /** Bounded diagnostics flush during init failure and normal shutdown. */
    private const val DIAGNOSTICS_FLUSH_TIMEOUT_MS = 1_000L

    /** Conventional context key used for stable gray-release assignment. */
    private const val CONTEXT_USER_ID = "userId"

    /** Signed remote configuration key used as the emergency APM module kill switch. */
    private const val DYNAMIC_KEY_APM_ENABLED = "apm.enabled"

    /** Prefix of the signed dynamic-config kill-switch key for one module. */
    private const val DYNAMIC_KEY_MODULE_ENABLED_PREFIX = "apm.module."

    /** Suffix of the signed dynamic-config kill-switch key for one module. */
    private const val DYNAMIC_KEY_MODULE_ENABLED_SUFFIX = ".enabled"

    /** Gray-release feature key prefix for one module. */
    private const val GRAY_FEATURE_MODULE_PREFIX = "module."

    /** Init rollback tag for the self-monitor executor. */
    private const val ERROR_TAG_INIT_MONITOR = "init_cleanup_monitor"
    /** Init rollback tag for the business-context source. */
    private const val ERROR_TAG_INIT_BIZ_CONTEXT = "init_cleanup_biz_context"
    /** Init rollback tag for the process coordinator. */
    private const val ERROR_TAG_INIT_COORDINATOR = "init_cleanup_coordinator"
    /** Init rollback tag for the dispatcher. */
    private const val ERROR_TAG_INIT_DISPATCHER = "init_cleanup_dispatcher"
    /** Init rollback tag for the uploader. */
    private const val ERROR_TAG_INIT_UPLOADER = "init_cleanup_uploader"
    /** Init rollback tag for the event store. */
    private const val ERROR_TAG_INIT_STORE = "init_cleanup_store"
    /** Shutdown tag for the self-monitor executor. */
    private const val ERROR_TAG_STOP_MONITOR = "stop_monitor"
    /** Shutdown tag for the business-context source. */
    private const val ERROR_TAG_STOP_BIZ_CONTEXT = "stop_biz_context"
    /** Shutdown tag for a managed dynamic-config provider. */
    private const val ERROR_TAG_STOP_DYNAMIC_CONFIG = "stop_dynamic_config"
    /** Shutdown tag for the process coordinator. */
    private const val ERROR_TAG_STOP_COORDINATOR = "stop_coordinator"
    /** Shutdown tag prefix for monitoring modules. */
    private const val ERROR_TAG_STOP_MODULE_PREFIX = "stop_module_"
    /** Shutdown tag for the dispatcher. */
    private const val ERROR_TAG_STOP_DISPATCHER = "stop_dispatcher"

    /** Consent-revocation tag for failed IPC artifact cleanup. */
    private const val ERROR_TAG_CONSENT_IPC_CLEAR = "consent_ipc_clear"

    /** Consent-revocation tag for failed persisted event cleanup outside the active dispatcher. */
    private const val ERROR_TAG_CONSENT_STORAGE_CLEAR = "consent_storage_clear"
    /** Startup tag for a managed dynamic-config provider. */
    private const val ERROR_TAG_DYNAMIC_CONFIG_START = "dynamic_config_start"
    /** Read tag for a dynamic-config provider failure. */
    private const val ERROR_TAG_DYNAMIC_CONFIG_READ = "dynamic_config_read"
    /** Stop tag for an automatic-throttle lifecycle failure. */
    private const val ERROR_TAG_AUTO_THROTTLE_STOP = "auto_throttle_stop"
    /** Recoverable-boundary tag for one self-monitor/auto-throttle periodic tick. */
    private const val ERROR_TAG_SELF_MONITOR_TICK = "self_monitor_tick"

    /**
     * Lightweight no-op store for non-uploader child processes under multi-process coordination.
     * Prevents child processes from opening the shared SQLite outbox or spawning an upload worker.
     */
    private class IpcForwardOnlyEventStore : EventStore {
        override fun append(event: ApmEvent) = Unit
        override fun readRecent(limit: Int): List<String> = emptyList()
        override fun clear() = Unit
    }

    /**
     * Lightweight no-op uploader for non-uploader child processes under multi-process coordination.
     */
    private class IpcForwardOnlyApmUploader : ApmUploader {
        override fun upload(event: ApmEvent): Boolean = true
        override fun isUploadWorkerStopped(): Boolean = true
    }
}
