package com.apm.crash

import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmLogger
import com.apm.model.ApmEventKind
import com.apm.model.ApmPriority
import com.apm.model.ApmSeverity
import java.io.File

/**
 * Native 崩溃信号监控器。
 *
 * 双层策略：
 * 1. 默认安全模式：JNI 层恢复原始信号处理器并重抛，下一次启动通过 tombstone 解析上报
 * 2. 调试兼容模式：通过 [logNativeCrashSignal] 接收 JNI 层上报的信号
 * 3. Java 层降级：通过 tombstone 文件解析最近的 native crash
 *
 * 完整的 Native 崩溃捕获需要在 JNI 层注册信号处理器（SIGSEGV、SIGABRT 等）。
 * 生产环境推荐集成 Google Breakpad 或 Firebase Crashlytics NDK。
 *
 * 默认不在信号处理上下文回调 Java，避免异步信号不安全操作。
 * 如需调试实时回调，可在 [init] 中显式开启 unsafeSignalCallback。
 */
object NativeCrashMonitor {

    /** 信号处理器是否已安装。 */
    @Volatile
    private var signalHandlerInstalled = false

    /** Testable JNI boundary; replacing it never changes the public native method signatures. */
    internal var signalRuntime: NativeCrashSignalRuntime = object : NativeCrashSignalRuntime {
        /** Loads the packaged crash library before resolving the native entry points. */
        override fun load() = System.loadLibrary("apm_crash")
        /** Installs this session's signal handlers. */
        override fun install(unsafeSignalCallback: Boolean): Boolean = nativeInstallSignalHandlers(unsafeSignalCallback)
        /** Restores the handlers that preceded this session. */
        override fun uninstall() = nativeUninstallSignalHandlers()
    }

    /** 最近一次 tombstone 检查时间。 */
    private var lastCheckElapsedTime: Long = 0L

    /** 已上报 tombstone 的 `name:lastModified` 标识，避免同一文件被重复上报。 */
    @Volatile
    private var lastReportedTombstoneKey = ""

    // --- 常量 ---
    /** 模块名。 */
    private const val MODULE = "crash"

    /** Native 崩溃事件名。 */
    private const val EVENT_NATIVE_CRASH = "native_crash"

    /** Tombstone 崩溃事件名。 */
    private const val EVENT_TOMBSTONE_CRASH = "tombstone_crash"

    /** 字段：信号编号。 */
    private const val FIELD_SIGNAL = "signal"

    /** 字段：信号名称。 */
    private const val FIELD_SIGNAL_NAME = "signalName"

    /** 字段：线程名。 */
    private const val FIELD_THREAD_NAME = "threadName"

    /** 字段：调用栈。 */
    private const val FIELD_BACKTRACE = "backtrace"

    /** 字段：fault addr。 */
    private const val FIELD_FAULT_ADDR = "faultAddr"

    /** 调用栈最大长度。 */
    private const val MAX_BACKTRACE_LENGTH = 4000

    /** Tombstone 目录。 */
    private const val TOMBSTONE_DIR = "/data/tombstones/"

    /** Tombstone 检查间隔：60 秒。 */
    private const val TOMBSTONE_CHECK_INTERVAL_MS = 60_000L

    /**
     * 接受的 tombstone 修改时间回溯窗口。
     *
     * 已知边界：`/data/tombstones` 是系统级目录且不含本进程归属过滤，窗口放宽会引入其他进程
     * 的崩溃，因此这里保持与检查间隔同量级；崩溃后超过该窗口才重启的场景不会被回退扫描捕获。
     */
    private const val TOMBSTONE_LOOKBACK_MS = 60_000L

    /** 文本 tombstone 文件名前缀。 */
    private const val TOMBSTONE_FILE_PREFIX = "tombstone_"

    /** Android 12+ 的 protobuf tombstone 后缀，不能按文本解析。 */
    private const val TOMBSTONE_PROTOBUF_SUFFIX = ".pb"

    /** tombstone 回溯段标题（比较时忽略大小写以兼容 Android 10 之前的小写写法）。 */
    private const val TOMBSTONE_BACKTRACE_HEADER = "Backtrace:"

    /** 单次读取 tombstone 前缀的字符块大小。 */
    private const val TOMBSTONE_READ_CHUNK_CHARS = 1024

    // 信号常量
    private const val SIGNAL_SIGABRT = 6
    private const val SIGNAL_SIGBUS = 7
    private const val SIGNAL_SIGKILL = 9
    private const val SIGNAL_SIGSEGV = 11
    private const val SIGNAL_SIGPIPE = 13
    private const val SIGNAL_SIGFPE = 8
    private const val SIGNAL_SIGSTKFLT = 16
    private const val SIGNAL_SIGTERM = 15

    /**
     * 初始化 Native Crash 监控。尝试加载 JNI 库并安装信号处理器。
     *
     * @param unsafeSignalCallback 是否允许在信号处理器内直接回调 Java；仅建议调试环境使用
     */
    @Synchronized
    fun init(unsafeSignalCallback: Boolean = false) {
        if (signalHandlerInstalled) {
            return
        }
        try {
            // 加载 JNI 库
            signalRuntime.load()
            // 安装信号处理器：默认只恢复原 handler 并重抛，避免信号上下文执行 Java。
            if (signalRuntime.install(unsafeSignalCallback)) {
                signalHandlerInstalled = true
            }
        } catch (e: UnsatisfiedLinkError) {
            // JNI 库不存在，使用 Java 层降级方案（tombstone 解析）
        }
    }

    /**
     * 销毁信号处理器，恢复原始信号处理。
     * 在模块卸载或进程退出前调用。
     */
    @Synchronized
    fun destroy() {
        if (signalHandlerInstalled) {
            try {
                // 恢复原始信号处理器
                signalRuntime.uninstall()
            } catch (e: UnsatisfiedLinkError) {
                // JNI 库已卸载，忽略
            }
            signalHandlerInstalled = false
        }
    }

    /**
     * 安装 Native 信号处理器。
     * 注册 SIGSEGV、SIGABRT、SIGBUS、SIGFPE、SIGSTKFLT 致命崩溃信号的处理函数（不含 SIGPIPE）。
     *
     * @param unsafeSignalCallback 是否允许信号处理器内直接回调 Java
     * @return true 表示安装成功
     */
    private external fun nativeInstallSignalHandlers(unsafeSignalCallback: Boolean): Boolean

    /**
     * 卸载 Native 信号处理器。
     * 恢复所有被拦截信号的原始处理函数。
     */
    private external fun nativeUninstallSignalHandlers()

    /**
     * 记录一次 Native 崩溃信号。
     * 由 JNI 层的信号处理器调用。
     *
     * 必须保持 @JvmStatic：JNI 层（apm_crash_jni.c）使用 GetStaticMethodID
     * 查找该方法，非静态方法会导致 JNI_OnLoad 失败并使整个 Native 崩溃采集静默降级。
     *
     * @param signal 信号编号（如 SIGSEGV=11）
     * @param threadName 崩溃线程名
     * @param backtrace 调用栈字符串
     * @param faultAddr 故障地址
     */
    @JvmStatic
    fun logNativeCrashSignal(signal: Int, threadName: String = "", backtrace: String = "", faultAddr: String = "") {
        // JNI 回调返回后立即恢复处理器并重抛信号，进程随即终止；
        // 必须同步落盘，异步入队的事件会在 worker 落盘前随进程一起丢失。
        Apm.emitCriticalSync(
            module = MODULE,
            name = EVENT_NATIVE_CRASH,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.FATAL, priority = ApmPriority.CRITICAL,
            fields = mutableMapOf<String, Any?>(
                FIELD_SIGNAL to signal,
                FIELD_SIGNAL_NAME to signalName(signal),
                FIELD_THREAD_NAME to threadName,
                FIELD_BACKTRACE to backtrace.take(MAX_BACKTRACE_LENGTH)
            ).apply {
                if (faultAddr.isNotEmpty()) {
                    put(FIELD_FAULT_ADDR, faultAddr)
                }
            }
        )
    }

    /**
     * 检查最近的 tombstone 文件。
     * 如果发现新的 tombstone（比上次检查更新的），解析并上报。
     *
     * 这是 JNI 层不可用时的降级方案。
     */
    fun checkRecentTombstone() = checkRecentTombstone(logger = null)

    /**
     * 扫描最近 tombstone 并把不可恢复的扫描结果写入 [logger]。
     * 公开无参入口保持原签名（ABI 兼容）；模块内部接线传入生命周期绑定的 logger，
     * 使 tombstone 回退在生产设备（SELinux 限制 `/data/tombstones/` 可读性）静默失效时
     * 仍在独立诊断 journal 留下可归因证据，而不是无声跳过。
     */
    internal fun checkRecentTombstone(logger: ApmLogger?) {
        val nowElapsedMs = ApmClock.monotonicTimeMillis()
        // 限制检查频率
        if (lastCheckElapsedTime > 0L &&
            nowElapsedMs - lastCheckElapsedTime < TOMBSTONE_CHECK_INTERVAL_MS
        ) {
            return
        }
        lastCheckElapsedTime = nowElapsedMs

        try {
            val tombstoneDir = File(TOMBSTONE_DIR)
            if (!tombstoneDir.exists() || !tombstoneDir.isDirectory) {
                // 生产设备受 SELinux 约束通常走不到读取分支；显式留痕而非静默跳过。
                logger?.w(
                    "Tombstone scan unavailable: $TOMBSTONE_DIR is not readable by this app; " +
                        "native crash fallback evidence is lost"
                )
                return
            }

            // 查找最近修改的 tombstone 文件；Android 12+ 同目录还有 protobuf 版本（*.pb），不能按文本解析
            val files = tombstoneDir.listFiles()
            if (files == null) {
                // 目录本身可 stat 但 SELinux 拒绝 readdir 时 listFiles 返回 null，同样记录诊断警告。
                logger?.w(
                    "Tombstone scan unavailable: $TOMBSTONE_DIR is not readable by this app; " +
                        "native crash fallback evidence is lost"
                )
                return
            }
            val recentFile = files
                .filter { it.name.startsWith(TOMBSTONE_FILE_PREFIX) && !it.name.endsWith(TOMBSTONE_PROTOBUF_SUFFIX) }
                .maxByOrNull { it.lastModified() }
                ?: return

            // 检查是否是上次之后的新 crash
            val oldestAcceptedModifiedAt = ApmClock.wallTimeMillis() - TOMBSTONE_LOOKBACK_MS
            val tombstoneKey = "${recentFile.name}:${recentFile.lastModified()}"
            if (recentFile.lastModified() > oldestAcceptedModifiedAt && tombstoneKey != lastReportedTombstoneKey) {
                // 只读取有界前缀：tombstone 可达数 MiB，不能整文件读入调用线程。
                val content = readBoundedPrefix(recentFile, MAX_BACKTRACE_LENGTH)
                lastReportedTombstoneKey = tombstoneKey
                parseAndReportTombstone(content)
            }
        } catch (e: Exception) {
            // tombstone 解析失败不影响主流程；仅记录异常类型，不携带可能含路径的消息内容
            logger?.w("Tombstone scan failed: ${e.javaClass.name}")
        }
    }

    /**
     * 读取文件开头的有界字符前缀，避免把整个 tombstone 读入内存。
     *
     * @param file 目标文件
     * @param maxChars 最多读取的字符数
     * @return 文件前缀内容；文件为空时返回空串
     */
    private fun readBoundedPrefix(file: File, maxChars: Int): String {
        val buffer = CharArray(TOMBSTONE_READ_CHUNK_CHARS)
        val builder = StringBuilder()
        file.bufferedReader().use { reader ->
            while (builder.length < maxChars) {
                val toRead = minOf(buffer.size, maxChars - builder.length)
                val count = reader.read(buffer, 0, toRead)
                if (count <= 0) {
                    break
                }
                builder.append(buffer, 0, count)
            }
        }
        return builder.toString()
    }

    /**
     * 解析 tombstone 内容并上报。
     * tombstone 格式示例：
     * ```
     * Build fingerprint: '...'
     * pid: 12345, tid: 12345, name: xxx  >>> com.example <<<
     * signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
     * Cause: [OPTIONAL]
     * Backtrace:
     *   #00 pc 00012345  /system/lib/libc.so
     *   #01 pc 00067890  /data/app/~~/lib/arm64-v8a/libnative.so
     * ```
     */
    private fun parseAndReportTombstone(content: String) {
        var signal = 0
        var signalName = ""
        var faultAddr = ""
        var threadName = ""
        val backtraceLines = mutableListOf<String>()
        var inBacktrace = false

        for (line in content.lines()) {
            val trimmed = line.trim()
            // 解析信号行
            if (trimmed.startsWith("signal ")) {
                val match = TOMBSTONE_SIGNAL_REGEX.find(trimmed)
                if (match != null) {
                    signal = match.groupValues[1].toIntOrNull() ?: 0
                    signalName = match.groupValues[2]
                    faultAddr = match.groupValues[3]
                }
            }
            // 解析线程名
            if (trimmed.contains("name:") && trimmed.contains(">>>")) {
                val nameMatch = TOMBSTONE_THREAD_NAME_REGEX.find(trimmed)
                if (nameMatch != null) {
                    threadName = nameMatch.groupValues[1]
                }
            }
            // 解析 backtrace（Android 10+ 写作 "Backtrace:"，更早版本为小写 "backtrace:"）
            if (trimmed.startsWith(TOMBSTONE_BACKTRACE_HEADER, ignoreCase = true)) {
                inBacktrace = true
                continue
            }
            if (inBacktrace) {
                if (trimmed.startsWith("#")) {
                    backtraceLines.add(trimmed)
                } else if (trimmed.isEmpty() || trimmed.startsWith("Stack")) {
                    inBacktrace = false
                }
            }
        }

        if (signal > 0) {
            Apm.emit(
                module = MODULE,
                name = EVENT_TOMBSTONE_CRASH,
                kind = ApmEventKind.ALERT,
                severity = ApmSeverity.FATAL, priority = ApmPriority.CRITICAL,
                fields = mutableMapOf<String, Any?>(
                    FIELD_SIGNAL to signal,
                    FIELD_SIGNAL_NAME to (signalName.ifEmpty { signalName(signal) }),
                    FIELD_THREAD_NAME to threadName,
                    FIELD_BACKTRACE to backtraceLines.joinToString("\n").take(MAX_BACKTRACE_LENGTH)
                ).apply {
                    if (faultAddr.isNotEmpty() && faultAddr != "--------") {
                        put(FIELD_FAULT_ADDR, faultAddr)
                    }
                }
            )
        }
    }

    /** 预编译 tombstone 信号行提取正则，避免逐行重复编译。 */
    private val TOMBSTONE_SIGNAL_REGEX = Regex("signal (\\d+) \\((\\w+)\\).*fault addr (\\S+)")

    /** 预编译 tombstone 线程名提取正则，避免逐行重复编译。 */
    private val TOMBSTONE_THREAD_NAME_REGEX = Regex("name:\\s*(\\S+)")

    /** 将信号编号转为可读名称。 */
    private fun signalName(signal: Int): String = when (signal) {
        SIGNAL_SIGABRT -> "SIGABRT"
        SIGNAL_SIGBUS -> "SIGBUS"
        SIGNAL_SIGKILL -> "SIGKILL"
        SIGNAL_SIGSEGV -> "SIGSEGV"
        SIGNAL_SIGPIPE -> "SIGPIPE"
        SIGNAL_SIGFPE -> "SIGFPE"
        SIGNAL_SIGSTKFLT -> "SIGSTKFLT"
        SIGNAL_SIGTERM -> "SIGTERM"
        else -> "UNKNOWN($signal)"
    }
}

/** Internal JNI adapter for verifying actual start/stop/restart installation attempts on the JVM. */
internal interface NativeCrashSignalRuntime {
    /** Loads the library or throws the original linker failure. */
    fun load()
    /** Returns the native handler-installation outcome. */
    fun install(unsafeSignalCallback: Boolean): Boolean
    /** Restores the previously saved native handlers. */
    fun uninstall()
}
