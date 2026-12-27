package com.apm.ipc

import android.os.Looper
import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.core.diagnostics.HostIntegrationPoint
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority

/**
 * IPC/Binder 监控模块。
 * 监控跨进程调用的耗时，检测主线程 Binder 阻塞。
 *
 * 监控策略：
 * 1. 跟踪每次 Binder 调用的耗时
 * 2. 主线程 Binder 调用使用更严格的阈值
 * 3. 统计 Binder 调用频率
 *
 * 使用方式（外部回调）：
 * ```kotlin
 * val ipcModule = IpcModule()
 * Apm.init(application, ApmConfig())
 * Apm.register(ipcModule)
 * // 在 AIDL / Binder 调用处使用 traceBinderCall 或手动记录
 * ipcModule.onBinderCallComplete(interfaceName, methodName, durationMs)
 * ```
 */
class IpcModule(private val config: IpcConfig = IpcConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null

    /** 是否已启动。 */
    @Volatile
    private var started = false

    /** Optional fixed-size call accumulator; non-positive window size disables aggregation like NetworkModule. */
    private val aggregator = if (config.enableBinderAggregation && config.aggregationWindowSize > 0) {
        BinderCallAggregator(config.aggregationWindowSize)
    } else {
        null
    }

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    override fun onStart() {
        started = config.enableIpcMonitor
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.IPC, started)
        apmContext?.logger?.d("IPC module started, binderThreshold=${config.binderThresholdMs}ms")
    }

    override fun onStop() {
        started = false
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.IPC, false)
        aggregator?.reset()
    }

    /**
     * Measures one explicit AIDL or service call without reflection or hidden APIs.
     * The application result and exception semantics are preserved exactly.
     *
     * @param interfaceName Binder interface or service name
     * @param methodName invoked method name
     * @param block application call to execute
     * @return application result from [block]
     */
    fun <T> traceBinderCall(interfaceName: String, methodName: String, block: () -> T): T {
        val startedAtNanos = ApmClock.monotonicTimeNanos()
        try {
            return block()
        } finally {
            // Completion is recorded even when the application call throws; telemetry failure
            // must never replace the application's own result or exception.
            val durationMs = (ApmClock.monotonicTimeNanos() - startedAtNanos)
                .coerceAtLeast(0L) / NANOS_PER_MILLISECOND
            try {
                onBinderCallComplete(interfaceName, methodName, durationMs)
            } catch (error: Exception) {
                Apm.recordInternalError(ERROR_CALLBACK, error)
            }
        }
    }

    /**
     * Binder 调用完成时记录。
     *
     * @param interfaceName Binder 接口名（如 IServiceManager）
     * @param methodName 方法名（如 getService）
     * @param durationMs 调用耗时（毫秒）
     */
    fun onBinderCallComplete(interfaceName: String, methodName: String, durationMs: Long) {
        if (!started) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IPC)

        val effectiveDurationMs = durationMs.coerceAtLeast(0L)
        val mainLooper = Looper.getMainLooper()
        val isMainThread = mainLooper != null && Looper.myLooper() === mainLooper
        val threshold = if (isMainThread) config.mainThreadBinderThresholdMs else config.binderThresholdMs

        val aggregation = aggregator?.record(effectiveDurationMs, effectiveDurationMs >= threshold)
        if (aggregation != null) {
            reportAggregation(aggregation)
        }

        if (effectiveDurationMs < threshold) {
            return
        }

        val fields = mutableMapOf<String, Any?>(
            FIELD_INTERFACE to interfaceName,
            FIELD_METHOD to methodName,
            FIELD_DURATION_MS to effectiveDurationMs,
            FIELD_IS_MAIN_THREAD to isMainThread,
            FIELD_THRESHOLD to threshold
        )

        // 抓取堆栈
        val stackTrace = Thread.currentThread().stackTrace
            .joinToString(LINE_SEPARATOR)
            .take(config.maxStackTraceLength)
        fields[FIELD_STACK_TRACE] = stackTrace

        val severity = if (isMainThread) ApmSeverity.ERROR else ApmSeverity.WARN

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_SLOW_BINDER,
            kind = ApmEventKind.ALERT,
            severity = severity, priority = ApmPriority.NORMAL,
            fields = fields
        )
    }

    /** Emits one completed Binder aggregation window. */
    private fun reportAggregation(snapshot: BinderAggregationSnapshot) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_BINDER_AGGREGATION,
            kind = ApmEventKind.METRIC,
            severity = ApmSeverity.INFO,
            priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_CALL_COUNT to snapshot.callCount,
                FIELD_TOTAL_DURATION_MS to snapshot.totalDurationMs,
                FIELD_AVERAGE_DURATION_MS to snapshot.totalDurationMs / snapshot.callCount,
                FIELD_MAX_DURATION_MS to snapshot.maxDurationMs,
                FIELD_SLOW_CALL_COUNT to snapshot.slowCallCount
            )
        )
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "ipc"

        /** Payload-free internal error tag for a telemetry callback failure. */
        private const val ERROR_CALLBACK = "ipc_callback"

        /** 慢 Binder 调用事件。 */
        private const val EVENT_SLOW_BINDER = "slow_binder_call"
        /** Completed Binder aggregation window event. */
        private const val EVENT_BINDER_AGGREGATION = "binder_call_aggregation"

        /** 字段：接口名。 */
        private const val FIELD_INTERFACE = "interfaceName"

        /** 字段：方法名。 */
        private const val FIELD_METHOD = "methodName"

        /** 字段：耗时。 */
        private const val FIELD_DURATION_MS = "durationMs"

        /** 字段：是否主线程。 */
        private const val FIELD_IS_MAIN_THREAD = "isMainThread"

        /** 字段：阈值。 */
        private const val FIELD_THRESHOLD = "threshold"

        /** 字段：堆栈。 */
        private const val FIELD_STACK_TRACE = "stackTrace"
        /** Field: calls retained in an aggregation window. */
        private const val FIELD_CALL_COUNT = "callCount"
        /** Field: summed call latency. */
        private const val FIELD_TOTAL_DURATION_MS = "totalDurationMs"
        /** Field: average call latency. */
        private const val FIELD_AVERAGE_DURATION_MS = "averageDurationMs"
        /** Field: maximum call latency. */
        private const val FIELD_MAX_DURATION_MS = "maxDurationMs"
        /** Field: calls that crossed the applicable threshold. */
        private const val FIELD_SLOW_CALL_COUNT = "slowCallCount"

        /** 行分隔符。 */
        private const val LINE_SEPARATOR = "\n"
        /** Nanoseconds contained in one millisecond. */
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
