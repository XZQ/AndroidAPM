package com.apm.network

import com.apm.core.Apm
import com.apm.core.ApmClock
import okhttp3.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * OkHttp EventListener 分阶段采集。
 * 采集 DNS、TCP、TLS、请求/响应各阶段的精确耗时。
 * OkHttp 为 compileOnly 依赖，运行时不存在时不会加载此类。
 *
 * 使用方式：
 * ```kotlin
 * val client = OkHttpClient.Builder()
 *     .eventListenerFactory(ApmEventListener.factory(networkModule))
 *     .build()
 * ```
 */
class ApmEventListener(
    /** 网络模块引用，用于上报数据。 */
    private val networkModule: NetworkModule,
    /** 慢请求阈值（毫秒）。 */
    private val slowThresholdMs: Long,
    /** Whether this listener also owns the request summary event. */
    private val reportSummary: Boolean = true
) : EventListener() {

    /** 按 Call 存储的计时数据。 */
    private val callTimings = ConcurrentHashMap<Call, CallTiming>()

    /** 单次请求的计时数据。 */
    data class CallTiming(
        /** DNS 开始时间（纳秒）。 */
        var dnsStartNs: Long = 0L,
        /** DNS 耗时（毫秒）。 */
        var dnsMs: Long = 0L,
        /** TCP 连接开始时间。 */
        var connectStartNs: Long = 0L,
        /** TCP 连接耗时。 */
        var tcpMs: Long = 0L,
        /** TLS 开始时间。 */
        var tlsStartNs: Long = 0L,
        /** TLS 耗时。 */
        var tlsMs: Long = 0L,
        /** 请求头开始时间。 */
        var requestHeaderStartNs: Long = 0L,
        /** 请求头耗时。 */
        var requestHeaderMs: Long = 0L,
        /** 响应头开始时间。 */
        var responseHeaderStartNs: Long = 0L,
        /** 响应头耗时。 */
        var responseHeaderMs: Long = 0L,
        /** 响应体开始时间。 */
        var responseBodyStartNs: Long = 0L,
        /** 响应体耗时。 */
        var responseBodyMs: Long = 0L,
        /** 请求总开始时间。 */
        var callStartNs: Long = 0L,
        /** 请求 URL。 */
        var url: String = "",
        /** HTTP 方法。 */
        var method: String = "",
        /** HTTP response code when headers were received. */
        var statusCode: Int = STATUS_CODE_UNKNOWN,
        /** Most recent connection failure detail. */
        var connectionError: String? = null
    ) {
        /** Actual request-body bytes from the terminal exchange; outside the public data-class ABI. */
        internal var requestBodyBytes: Long = 0L
        /** Actual response-body bytes reported by OkHttp. */
        internal var responseBodyBytes: Long = 0L
    }

    override fun callStart(call: Call) {
        if (!networkModule.isStarted) {
            return
        }
        try {
            networkModule.recordIntegrationObservation()
            if (reportSummary) ListenerSummaryOwners.register(call, networkModule)
            // 容量保护：若 callEnd/callFailed 因异常路径未触发，防止 map 无限增长泄漏
            if (callTimings.size >= MAX_TRACKED_CALLS) {
                evictOldestTiming()
            }
            val timing = CallTiming()
            timing.callStartNs = ApmClock.monotonicTimeNanos()
            // OkHttp 4.x 中 request() 是函数调用，不是属性
            timing.url = call.request().url.toString()
            timing.method = call.request().method
            callTimings[call] = timing
        } catch (error: Exception) {
            Apm.recordInternalError(ERROR_LISTENER, error)
        }
    }

    /**
     * 逐出开始时间最早的一条计时记录。
     * 仅在达到容量上限时调用，O(n) 扫描代价可接受（n ≤ MAX_TRACKED_CALLS）。
     */
    private fun evictOldestTiming() {
        // 找到 callStartNs 最小（最早开始）的记录并移除
        val oldest = callTimings.entries.minByOrNull { it.value.callStartNs } ?: return
        callTimings.remove(oldest.key)
        if (reportSummary) ListenerSummaryOwners.remove(oldest.key, networkModule)
    }

    override fun dnsStart(call: Call, domainName: String) {
        callTimings[call]?.dnsStartNs = ApmClock.monotonicTimeNanos()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        callTimings[call]?.let {
            it.dnsMs = elapsedMs(it.dnsStartNs)
        }
    }

    override fun connectStart(call: Call, address: InetSocketAddress, proxy: Proxy) {
        callTimings[call]?.connectStartNs = ApmClock.monotonicTimeNanos()
    }

    override fun connectEnd(call: Call, address: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        callTimings[call]?.let {
            it.tcpMs = elapsedMs(it.connectStartNs)
        }
    }

    override fun connectFailed(call: Call, address: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
        callTimings[call]?.connectionError = ioe.message ?: ioe.javaClass.simpleName
    }

    override fun secureConnectStart(call: Call) {
        callTimings[call]?.tlsStartNs = ApmClock.monotonicTimeNanos()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        callTimings[call]?.let {
            it.tlsMs = elapsedMs(it.tlsStartNs)
        }
    }

    override fun requestHeadersStart(call: Call) {
        callTimings[call]?.let {
            it.requestHeaderStartNs = ApmClock.monotonicTimeNanos()
            // Reset per-hop request body bytes so redirects never retain a previous hop's size.
            it.requestBodyBytes = 0L
        }
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        callTimings[call]?.let {
            it.requestHeaderMs = elapsedMs(it.requestHeaderStartNs)
        }
    }

    override fun responseHeadersStart(call: Call) {
        callTimings[call]?.responseHeaderStartNs = ApmClock.monotonicTimeNanos()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        callTimings[call]?.let {
            it.responseHeaderMs = elapsedMs(it.responseHeaderStartNs)
            it.statusCode = response.code
        }
    }

    /** Captures actual request bytes without calling host RequestBody.contentLength again. */
    override fun requestBodyEnd(call: Call, byteCount: Long) {
        callTimings[call]?.requestBodyBytes = byteCount
    }

    override fun responseBodyStart(call: Call) {
        callTimings[call]?.let {
            it.responseBodyStartNs = ApmClock.monotonicTimeNanos()
            // Reset previous-hop body metrics so redirects report the final hop's failure/bytes accurately.
            it.responseBodyMs = 0L
            it.responseBodyBytes = 0L
        }
    }

    /**
     * 响应体读取完成回调。
     * OkHttp 4.11.0 签名为 responseBodyEnd(call, byteCount)，不含 Response 参数。
     */
    override fun responseBodyEnd(call: Call, byteCount: Long) {
        callTimings[call]?.let {
            it.responseBodyMs = elapsedMs(it.responseBodyStartNs)
            it.responseBodyBytes = byteCount
        }
    }

    override fun callEnd(call: Call) {
        if (reportSummary) ListenerSummaryOwners.remove(call, networkModule)
        val timing = callTimings.remove(call) ?: return
        val totalMs = elapsedMs(timing.callStartNs)
        // Route attempts may fail before another address succeeds. Only callFailed describes
        // terminal transport failure; retain connectionError solely as attempt diagnostics.
        reportNetworkStats(timing, totalMs, error = null)
    }

    override fun callFailed(call: Call, ioe: IOException) {
        if (reportSummary) ListenerSummaryOwners.remove(call, networkModule)
        val timing = callTimings.remove(call) ?: return
        if (timing.responseBodyStartNs > 0L && timing.responseBodyMs == 0L) {
            timing.responseBodyMs = elapsedMs(timing.responseBodyStartNs)
        }
        val totalMs = elapsedMs(timing.callStartNs)
        reportNetworkStats(timing, totalMs, ioe.message ?: ioe.javaClass.simpleName)
    }

    /**
     * 上报分阶段网络统计数据。
     * 通过 NetworkModule.onRequestComplete 回调原有接口，
     * 同时额外上报分阶段耗时。
     */
    private fun reportNetworkStats(timing: CallTiming, totalMs: Long, error: String?) {
        try {
            val statusCode = if (error != null) STATUS_CODE_NETWORK_ERROR else timing.statusCode
            // callEnd/callFailed own the default summary; the interceptor detects this ownership at entry.
            if (reportSummary) {
                networkModule.onRequestComplete(
                    url = timing.url,
                    method = timing.method,
                    statusCode = statusCode,
                    durationMs = totalMs,
                    requestSize = timing.requestBodyBytes,
                    responseSize = timing.responseBodyBytes,
                    error = error
                )
            }
            // 上报分阶段耗时
            val stats = NetworkRequestStats(
                url = timing.url.take(MAX_URL_LENGTH),
                method = timing.method,
                statusCode = statusCode,
                dnsMs = timing.dnsMs,
                tcpMs = timing.tcpMs,
                tlsMs = timing.tlsMs,
                requestHeaderMs = timing.requestHeaderMs,
                responseHeaderMs = timing.responseHeaderMs,
                responseBodyMs = timing.responseBodyMs,
                totalMs = totalMs,
                error = error
            )
            if (totalMs >= slowThresholdMs || error != null) {
                // listener 已按配置阈值完成门控，直接走内部上报避免被模块默认阈值二次丢弃
                networkModule.reportPhaseStatsFromListener(stats)
            }
        } catch (failure: Exception) {
            // OkHttp invokes EventListener callbacks inside host close()/string() paths; isolate
            // telemetry failures so they never break a completed host request or mask IOException.
            Apm.recordInternalError(ERROR_LISTENER, failure)
        }
    }

    /** 计算经过时间（纳秒 → 毫秒）。 */
    private fun elapsedMs(startNs: Long): Long {
        return if (startNs > 0L) {
            (ApmClock.monotonicTimeNanos() - startNs).coerceAtLeast(0L) / NANOS_PER_MS
        } else {
            0L
        }
    }

    companion object {
        /** 同时追踪的最大请求数，超出时逐出最早的记录防止泄漏。 */
        private const val MAX_TRACKED_CALLS = 256

        /** 每毫秒纳秒数。 */
        private const val NANOS_PER_MS = 1_000_000L
        /** URL 最大长度。 */
        private const val MAX_URL_LENGTH = 500
        /** 网络错误状态码。 */
        private const val STATUS_CODE_NETWORK_ERROR = -1
        /** 尚未收到响应头时的未知状态码。 */
        private const val STATUS_CODE_UNKNOWN = 0
        /** Payload-free telemetry failure tag for OkHttp EventListener callbacks. */
        private const val ERROR_LISTENER = "network_event_listener"

        /**
         * 创建 EventListener.Factory。
         * 用于 OkHttp Builder 的 eventListenerFactory 方法。
         *
         * 默认复用 [networkModule] 配置的慢请求阈值，且跨请求复用单个线程安全的
         * [ApmEventListener] 实例，避免每次 HTTP 请求重复分配监听器与 ConcurrentHashMap。
         */
        fun factory(
            networkModule: NetworkModule,
            slowThresholdMs: Long = networkModule.slowThresholdMs,
            reportSummary: Boolean = true
        ): EventListener.Factory {
            val sharedListener = ApmEventListener(networkModule, slowThresholdMs, reportSummary)
            return EventListener.Factory { sharedListener }
        }
    }
}

/** Weak per-call ownership prevents the compatibility interceptor from reporting a second summary. */
internal object ListenerSummaryOwners {
    /**
     * Common single-module path stores the [NetworkModule] directly to avoid allocating a HashSet
     * per HTTP call; only multiple modules observing the same call promote to a MutableSet.
     */
    private val owners = java.util.WeakHashMap<Call, Any>()

    /** Registers summary ownership before the interceptor starts. */
    @Synchronized
    fun register(call: Call, module: NetworkModule) {
        when (val existing = owners[call]) {
            null -> owners[call] = module
            module -> Unit
            is MutableSet<*> -> {
                @Suppress("UNCHECKED_CAST")
                (existing as MutableSet<NetworkModule>).add(module)
            }
            is NetworkModule -> {
                owners[call] = HashSet<NetworkModule>(2).apply {
                    add(existing)
                    add(module)
                }
            }
        }
    }

    /** Captured once by the interceptor before a terminal callback can remove the entry. */
    @Synchronized
    fun owns(call: Call, module: NetworkModule): Boolean {
        return when (val existing = owners[call]) {
            module -> true
            is Set<*> -> module in existing
            else -> false
        }
    }

    /** Removes finished or evicted tracking without retaining completed request objects. */
    @Synchronized
    fun remove(call: Call, module: NetworkModule) {
        when (val existing = owners[call]) {
            module -> owners.remove(call)
            is MutableSet<*> -> {
                existing.remove(module)
                if (existing.isEmpty()) {
                    owners.remove(call)
                }
            }
        }
    }
}
