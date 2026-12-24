package com.apm.core

import android.util.Log
import com.apm.core.diagnostics.DiagnosticLevel
import com.apm.core.diagnostics.DiagnosticRecorder

/**
 * APM 日志接口。所有模块通过此接口输出日志，
 * 便于在测试环境替换为空实现或自定义实现。
 */
interface ApmLogger {
    /** 调试级别日志。 */
    fun d(message: String)
    /** 警告级别日志。 */
    fun w(message: String)
    /** 错误级别日志，附带可选异常堆栈。 */
    fun e(message: String, throwable: Throwable? = null)
    /** Returns a component-attributed view; custom legacy implementations remain compatible. */
    fun withComponent(component: String): ApmLogger = this
}

/**
 * 基于 Android Logcat 的日志实现。
 * 调试日志受 [enabled] 开关控制，警告和错误始终输出。
 */
internal class AndroidApmLogger(
    /** Whether debug-level output is enabled. */
    private val enabled: Boolean,
    /** Independent local diagnostics recorder. */
    private val diagnostics: DiagnosticRecorder? = null,
    /** SDK component attributed to structured diagnostic records. */
    private val component: String = CORE_COMPONENT
) : ApmLogger {

    /**
     * Hot-path view of the [d] gate. Internal on purpose: expanding the public [ApmLogger]
     * interface with a default member could break custom implementations compiled against
     * the older interface at runtime linkage, so call sites inside `apm-core` instead detect
     * the built-in logger with debug output disabled and skip message construction entirely
     * (its [d] would be a provable no-op in that state).
     */
    internal val debugOutputEnabled: Boolean
        get() = enabled

    /** 输出调试日志；仅在开启调试模式时输出，避免线上性能开销。 */
    override fun d(message: String) {
        if (enabled) {
            Log.d(TAG, message)
            diagnostics?.record(DiagnosticLevel.DEBUG, component, null, message, null)
        }
    }

    /** 输出警告日志；警告始终输出，不丢弃。 */
    override fun w(message: String) {
        Log.w(TAG, message)
        diagnostics?.record(DiagnosticLevel.WARN, component, null, message, null)
    }

    /** 输出错误日志；错误始终输出，附带异常堆栈便于排查。 */
    override fun e(message: String, throwable: Throwable?) {
        Log.e(TAG, message, throwable)
        diagnostics?.record(DiagnosticLevel.ERROR, component, null, message, throwable)
    }

    /** Creates a cheap immutable logger view for one SDK component. */
    override fun withComponent(component: String): ApmLogger {
        return if (component == this.component) this else AndroidApmLogger(enabled, diagnostics, component)
    }

    companion object {
        /** Logcat tag，统一前缀便于过滤。 */
        private const val TAG = "AndroidAPM"
        /** Default component for legacy unscoped logger messages. */
        private const val CORE_COMPONENT = "core"
    }
}

/**
 * Returns true when debug-log call sites can skip message construction entirely.
 *
 * Only the built-in [AndroidApmLogger] with debug output disabled qualifies: its [ApmLogger.d]
 * is a provable no-op in that state, so dropping the call is unobservable. Custom implementations
 * always return false and keep receiving every call, preserving their existing behavior.
 */
internal fun canSkipDebugLogs(logger: ApmLogger?): Boolean =
    logger is AndroidApmLogger && !logger.debugOutputEnabled
