package com.apm.io

import android.os.Looper
import com.apm.core.Apm
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.core.diagnostics.HostIntegrationPoint
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.io.InputStream
import java.io.OutputStream

/**
 * IO 监控模块。
 * 监控主线程文件读写操作，检测耗时 IO 和大文件操作。
 *
 * 监控策略：
 * 1. 主线程 IO 耗时检测：记录经包装流或可选 Native PLT Hook 观测到的文件操作耗时（任意 Java 流不会被全局拦截）
 * 2. 大 buffer 检测：单次读写超过阈值触发告警
 * 3. 通过显式包装 InputStream/OutputStream（可选 xhook Native 路径）观测 IO 操作
 *
 * 使用方式（外部调用）：
 * ```kotlin
 * val ioModule = IoModule()
 * Apm.init(application, ApmConfig())
 * Apm.register(ioModule)
 * // 在业务代码中包装流或记录 IO 操作
 * ioModule.onIoOperation(path, opType, durationMs, bytes)
 * ```
 */
class IoModule(private val config: IoConfig = IoConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null

    /** 是否已启动。 */
    @Volatile
    private var started = false

    /** 自动 Hook / Native Hook 桥接器；宿主线程读取与 onStop 清空跨线程可见。 */
    @Volatile
    private var nativeIoHook: NativeIoHook? = null

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    @Synchronized
    override fun onStart() {
        if (started) {
            return
        }
        started = config.enableIoMonitor
        if (started) {
            nativeIoHook?.destroy()
            nativeIoHook = NativeIoHook(config).also { hook ->
                hook.onNativeObservation = {
                    apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
                }
                hook.init()
            }
        }
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.IO, started)
        apmContext?.setHostIntegrationActiveRegistrations(
            HostIntegrationPoint.IO,
            if (nativeIoHook?.isNativePltHookInstalled() == true) 1 else 0
        )
        apmContext?.logger?.d("IO module started, mainThreadThreshold=${config.mainThreadIoThresholdMs}ms")
    }

    @Synchronized
    override fun onStop() {
        started = false
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.IO, false)
        nativeIoHook?.onNativeObservation = null
        nativeIoHook?.destroy()
        nativeIoHook = null
    }

    /**
     * 包装 InputStream，接入自动 IO 追踪。
     * 未启动时返回原始流。
     */
    fun wrapInputStream(source: InputStream, path: String): InputStream {
        val wrapped = nativeIoHook?.wrapInputStream(source, path) ?: return source
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
        return wrapped
    }

    /**
     * 包装 OutputStream，接入自动 IO 追踪。
     * 未启动时返回原始流。
     */
    fun wrapOutputStream(source: OutputStream, path: String): OutputStream {
        val wrapped = nativeIoHook?.wrapOutputStream(source, path) ?: return source
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
        return wrapped
    }

    /**
     * 记录自动 Hook 的读取行为。
     * 用于小 buffer、重复读和吞吐量统计。
     */
    fun onRead(path: String, bytesRead: Int, bufferUsed: Int) {
        val hook = nativeIoHook ?: return
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
        hook.onRead(path, bytesRead, bufferUsed)
    }

    /**
     * 记录自动 Hook 的关闭行为。
     * 用于主线程 IO、FD 释放和 closeable 泄漏分析。
     */
    fun onClose(source: Any, totalBytes: Long) {
        val hook = nativeIoHook ?: return
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
        hook.onClose(source, totalBytes)
    }

    /**
     * 记录一次 buffer 拷贝行为。
     * 零拷贝检测开启时用于识别优化机会。
     */
    fun onBufferCopy(fromPath: String, toPath: String, bytes: Long, bufferCount: Int) {
        val hook = nativeIoHook ?: return
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)
        hook.onBufferCopy(fromPath, toPath, bytes, bufferCount)
    }

    /**
     * 一次 IO 操作完成时调用。
     * 由外部代理或业务代码在 IO 操作完成后回调。
     *
     * @param path 文件路径
     * @param opType 操作类型（read/write/flush）
     * @param durationMs 操作耗时（毫秒）
     * @param bytes 操作字节数
     */
    fun onIoOperation(path: String, opType: String, durationMs: Long, bytes: Long = 0) {
        if (!started) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.IO)

        // 判断是否在主线程
        val isMainThread = Looper.myLooper() == Looper.getMainLooper()
        // 主线程 IO 且超过阈值
        val isSlowOnMainThread = isMainThread && durationMs >= config.mainThreadIoThresholdMs
        // 单次 IO 超过通用阈值
        val isSlowIo = durationMs >= config.singleIoThresholdMs
        // 大 buffer 操作
        val isLargeBuffer = bytes >= config.largeBufferSize

        if (!isSlowOnMainThread && !isSlowIo && !isLargeBuffer) {
            return
        }

        val fields = mutableMapOf<String, Any?>(
            FIELD_PATH to path.take(MAX_PATH_LENGTH),
            // 规范键与 NativeIoHook 的 io_issue 对齐；旧键 opType 按 append-only 规则保留至 0.3.0 移除。
            FIELD_OPERATION to opType,
            FIELD_OP_TYPE to opType,
            FIELD_DURATION_MS to durationMs,
            FIELD_BYTES to bytes,
            FIELD_IS_MAIN_THREAD to isMainThread
        )

        // 抓取堆栈
        if (isSlowOnMainThread || isSlowIo) {
            val stackTrace = captureCurrentThreadStack()
            fields[FIELD_STACK_TRACE] = stackTrace
        }

        val severity = when {
            isSlowOnMainThread -> ApmSeverity.ERROR
            isSlowIo -> ApmSeverity.WARN
            else -> ApmSeverity.INFO
        }

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_IO_ISSUE,
            kind = ApmEventKind.ALERT,
            severity = severity, priority = ApmPriority.NORMAL,
            fields = fields
        )
    }

    /** 抓取当前线程堆栈。 */
    private fun captureCurrentThreadStack(): String {
        val trace = Thread.currentThread().stackTrace
        return trace.joinToString(LINE_SEPARATOR).take(config.maxStackTraceLength)
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "io"

        /** IO 告警事件名。 */
        private const val EVENT_IO_ISSUE = "io_issue"

        /** 字段：文件路径。 */
        private const val FIELD_PATH = "path"

        /** 字段：操作类型（与 NativeIoHook 对齐的规范键）。 */
        private const val FIELD_OPERATION = "operation"

        /** 字段：操作类型（弃用兼容别名，计划于 0.3.0 移除）。 */
        private const val FIELD_OP_TYPE = "opType"

        /** 字段：耗时。 */
        private const val FIELD_DURATION_MS = "durationMs"

        /** 字段：字节数。 */
        private const val FIELD_BYTES = "bytes"

        /** 字段：是否主线程。 */
        private const val FIELD_IS_MAIN_THREAD = "isMainThread"

        /** 字段：堆栈。 */
        private const val FIELD_STACK_TRACE = "stackTrace"

        /** 行分隔符。 */
        private const val LINE_SEPARATOR = "\n"

        /** 路径最大长度。 */
        private const val MAX_PATH_LENGTH = 256
    }
}
