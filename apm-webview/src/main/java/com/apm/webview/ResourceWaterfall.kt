package com.apm.webview

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority

/**
 * WebView 资源加载瀑布图追踪器。
 *
 * 通过 WebViewClient.shouldInterceptRequest 和 onPageFinished 配合，
 * 记录每个页面加载过程中所有子资源的加载时序。
 *
 * 产出资源瀑布图数据：
 * - 每个资源的 URL、类型、开始时间、结束时间、耗时
 * - 关键路径分析（阻塞渲染的资源）
 * - 慢资源告警
 *
 * 使用方式：
 * ```kotlin
 * // 在 WebViewClient.shouldInterceptRequest 中
 * waterfall.onResourceStart(request)
 * // 资源加载完成后
 * waterfall.onResourceEnd(url, response)
 * // 页面加载完成时
 * waterfall.onPageComplete(url)
 * ```
 */
class ResourceWaterfall internal constructor(
    /** Immutable tracking budget and detection thresholds. */
    private val config: WebviewConfig,
    /** Runtime captured by an owning module; standalone recorders retain their original global behavior. */
    private val context: ApmContext?
) {
    /** Creates a standalone resource recorder with the published constructor signature. */
    constructor(config: WebviewConfig) : this(config, null)

    /** Serializes bounded admission, completion, and shutdown across resource callback threads. */
    private val stateLock = Any()

    /** Admitted resources grouped by page; their records also own every pending start timestamp. */
    private val pageResources = HashMap<String, MutableList<ResourceRecord>>()

    /** Total retained records across all pages, including unfinished or abandoned navigations. */
    private var trackedResourceCount = 0

    /** Permanent stop gate for host references retained after the owning module stops. */
    private var active = true

    /**
     * 当前活跃页面的 URL。
     * 用于在未明确指定 pageUrl 时关联资源记录。
     */
    @Volatile
    private var activePageUrl: String = ""

    /**
     * 资源加载开始时调用。
     * 在 WebViewClient.shouldInterceptRequest 中调用。
     *
     * @param request WebView 资源请求对象
     */
    fun onResourceStart(request: WebResourceRequest) {
        onResourceStart(activePageUrl, request)
    }

    /**
     * Records a resource start for an explicit page.
     *
     * @param pageUrl owning page URL
     * @param request WebView resource request
     */
    fun onResourceStart(pageUrl: String, request: WebResourceRequest) {
        // 忽略非 HTTP 请求（如 data:、blob: 等）
        val url = request.url.toString()
        if (!url.startsWith(HTTP_PREFIX) && !url.startsWith(HTTPS_PREFIX)) {
            return
        }
        if (pageUrl.isEmpty()) {
            return
        }

        synchronized(stateLock) {
            if (!active || trackedResourceCount >= config.maxTrackedResources.coerceAtLeast(0)) {
                // Rejected requests retain neither URL keys nor pending timestamps.
                return
            }
            val records = pageResources.getOrPut(pageUrl) { ArrayList() }
            records.add(
                ResourceRecord(
                    pageUrl = pageUrl,
                    url = url,
                    resourceType = inferResourceType(url),
                    startTimeMs = ApmClock.monotonicTimeMillis()
                )
            )
            trackedResourceCount++
        }
    }

    /**
     * 资源加载完成时调用。
     *
     * @param url 资源 URL
     * @param response 资源响应，可为 null（表示加载失败）
     */
    fun onResourceEnd(url: String, response: WebResourceResponse?) {
        onResourceEnd(activePageUrl, url, response)
    }

    /**
     * Completes the oldest matching resource request for an explicit page.
     *
     * @param pageUrl owning page URL
     * @param url resource URL
     * @param response optional response
     */
    fun onResourceEnd(pageUrl: String, url: String, response: WebResourceResponse?) {
        if (pageUrl.isEmpty()) {
            return
        }
        val slowEvent = synchronized(stateLock) {
            if (!active) {
                return
            }
            // One admitted record owns one start; duplicate URLs complete in admission order.
            val record = pageResources[pageUrl]?.firstOrNull {
                it.url == url && it.endTimeMs == 0L
            } ?: return
            val endTime = ApmClock.monotonicTimeMillis()
            val duration = (endTime - record.startTimeMs).coerceAtLeast(0L)
            record.endTimeMs = endTime
            record.durationMs = duration
            // 提取 HTTP 状态码（响应不为空时）
            if (response != null) {
                record.httpStatus = extractHttpStatusCode(response)
            }
            // 提取资源大小（从响应头获取）
            record.sizeBytes = extractContentLength(response)
            if (duration >= config.resourceSlowThresholdMs) {
                val slowFields = mutableMapOf<String, Any?>(
                    FIELD_URL to url.take(config.maxUrlLength),
                    FIELD_PAGE_URL to pageUrl.take(config.maxUrlLength),
                    FIELD_RESOURCE_TYPE to record.resourceType,
                    FIELD_DURATION_MS to duration,
                    FIELD_THRESHOLD to config.resourceSlowThresholdMs
                )
                if (record.httpStatus > 0) {
                    slowFields[FIELD_HTTP_STATUS] = record.httpStatus
                }
                if (record.sizeBytes > 0L) {
                    slowFields[FIELD_SIZE_BYTES] = record.sizeBytes
                }
                ApmEvent(
                    module = MODULE_WEBVIEW,
                    name = EVENT_SLOW_RESOURCE,
                    kind = ApmEventKind.ALERT,
                    severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
                    fields = slowFields
                )
            } else null
        }
        // Host context callbacks run outside the resource-state lock.
        slowEvent?.let(::report)
    }

    /**
     * 页面加载完成时，输出完整的瀑布图数据。
     * 在 onPageFinished 中调用。
     *
     * @param url 页面 URL
     */
    fun onPageComplete(url: String) {
        val records = synchronized(stateLock) {
            if (!active) {
                return
            }
            // Removing the admitted records removes all pending timing state for this page atomically.
            val completed = pageResources.remove(url) ?: return
            trackedResourceCount -= completed.size
            val pageCompletedAt = ApmClock.monotonicTimeMillis()
            for (record in completed) {
                if (record.endTimeMs == 0L) {
                    // Public callbacks expose page completion as an upper bound, not exact resource completion.
                    record.endTimeMs = pageCompletedAt
                    record.durationMs = (pageCompletedAt - record.startTimeMs).coerceAtLeast(0L)
                }
            }
            completed
        }

        // 过滤出已完成加载的资源（有有效结束时间）
        val completedRecords = records.filter { it.endTimeMs > 0 }
        if (completedRecords.isEmpty()) {
            return
        }

        // 识别慢资源
        val slowResources = completedRecords.filter {
            it.durationMs >= config.resourceSlowThresholdMs
        }

        // 关键路径分析：识别阻塞渲染的资源（CSS 和同步 JS）
        val earliestStart = completedRecords.minOf { record -> record.startTimeMs }
        val criticalPathResources = completedRecords.filter {
            it.resourceType == RESOURCE_TYPE_STYLESHEET ||
                (it.resourceType == RESOURCE_TYPE_SCRIPT &&
                    it.startTimeMs - earliestStart <= CRITICAL_START_WINDOW_MS)
        }

        // 计算总加载时间（从最早开始到最后结束）与已观测总字节数
        val totalDurationMs = completedRecords.maxOf { it.endTimeMs } -
            completedRecords.minOf { it.startTimeMs }
        val totalSizeBytes = completedRecords.sumOf { it.sizeBytes }

        // 上报瀑布图摘要事件（不构造无读取方的中间 WaterfallResult 对象）
        val summaryFields = mutableMapOf<String, Any?>(
            FIELD_PAGE_URL to url.take(config.maxUrlLength),
            FIELD_TOTAL_COUNT to completedRecords.size,
            FIELD_SLOW_COUNT to slowResources.size,
            FIELD_CRITICAL_COUNT to criticalPathResources.size,
            FIELD_TOTAL_DURATION_MS to totalDurationMs
        )
        if (totalSizeBytes > 0L) {
            summaryFields[FIELD_TOTAL_SIZE_BYTES] = totalSizeBytes
        }
        report(
            ApmEvent(
                module = MODULE_WEBVIEW,
                name = EVENT_RESOURCE_WATERFALL,
                kind = ApmEventKind.METRIC,
                severity = ApmSeverity.INFO, priority = ApmPriority.LOW,
                fields = summaryFields
            )
        )
    }

    /**
     * 设置当前活跃页面 URL。
     * 在 onPageStarted 中调用以关联后续资源请求。
     *
     * @param url 页面 URL
     */
    fun setActivePage(url: String) {
        synchronized(stateLock) {
            if (active) {
                activePageUrl = url
            }
        }
    }

    /** Permanently closes this recorder and clears admitted resources retained by incomplete pages. */
    internal fun stop() {
        synchronized(stateLock) {
            active = false
            activePageUrl = ""
            pageResources.clear()
            trackedResourceCount = 0
        }
    }

    /** Releases an abandoned navigation without emitting a page-completion summary. */
    internal fun discardPage(url: String) {
        synchronized(stateLock) {
            val discarded = pageResources.remove(url) ?: return
            trackedResourceCount -= discarded.size
            if (activePageUrl == url) activePageUrl = ""
        }
    }

    /** Delivers an observation through its captured runtime without holding locks across host code. */
    private fun report(event: ApmEvent) {
        if (!synchronized(stateLock) { active }) {
            return
        }
        val capturedContext = context
        if (capturedContext != null) {
            // Host callbacks finish before the permanent stop gate and final handoff share one lock.
            capturedContext.emitInSession(event, critical = false) { handoff ->
                synchronized(stateLock) { if (active) handoff() else false }
            }
        } else {
            Apm.emit(
                module = event.module,
                name = event.name,
                kind = event.kind,
                severity = event.severity,
                priority = event.priority,
                fields = event.fields
            )
        }
    }

    /**
     * 根据 URL 路径推断资源类型。
     *
     * @param url 资源 URL
     * @return 资源类型字符串
     */
    private fun inferResourceType(url: String): String {
        val lowerUrl = url.lowercase()
        // 剥离查询串与锚点后再匹配后缀，使 logo.png?v=1 或 bundle.js#hash 也能正确归类
        val cleanPath = lowerUrl.substringBefore('?').substringBefore('#')
        return when {
            // JS 脚本文件
            cleanPath.endsWith(JS_EXTENSION) || lowerUrl.contains(JS_QUERY_PARAM) ->
                RESOURCE_TYPE_SCRIPT
            // CSS 样式文件
            cleanPath.endsWith(CSS_EXTENSION) || lowerUrl.contains(CSS_QUERY_PARAM) ->
                RESOURCE_TYPE_STYLESHEET
            // 图片文件
            cleanPath.endsWith(PNG_EXTENSION) || cleanPath.endsWith(JPG_EXTENSION) ||
                cleanPath.endsWith(JPEG_EXTENSION) || cleanPath.endsWith(GIF_EXTENSION) ||
                cleanPath.endsWith(WEBP_EXTENSION) || cleanPath.endsWith(SVG_EXTENSION) ->
                RESOURCE_TYPE_IMAGE
            // XHR/Fetch 请求（常见 API 路径）
            lowerUrl.contains(API_PATH_SEGMENT) || lowerUrl.contains(XHR_QUERY_PARAM) ->
                RESOURCE_TYPE_XHR
            // 其他类型
            else -> RESOURCE_TYPE_OTHER
        }
    }

    /**
     * 从 WebResourceResponse 提取 HTTP 状态码。
     * 某些 Android 版本可能无法获取真实状态码，此时返回 0。
     *
     * @param response WebResourceResponse 对象
     * @return HTTP 状态码，获取失败返回 0
     */
    private fun extractHttpStatusCode(response: WebResourceResponse): Int {
        return try {
            // API 21+ 可获取状态码
            response.statusCode
        } catch (error: Exception) {
            // 低版本或异常情况下返回 0 表示未知；降级必须可观测。
            Apm.recordInternalError(ERROR_TAG_STATUS_CODE, error)
            0
        }
    }

    /**
     * 从 WebResourceResponse 的响应头中提取 Content-Length。
     *
     * @param response WebResourceResponse 对象，可为 null
     * @return 内容长度字节数，获取失败返回 0
     */
    private fun extractContentLength(response: WebResourceResponse?): Long {
        if (response == null) {
            return 0L
        }
        return try {
            val headers = response.responseHeaders ?: return 0L
            // HTTP/2 响应头名常为小写（content-length），按忽略大小写查找。
            val contentLength = headers[HEADER_CONTENT_LENGTH]
                ?: headers.entries.firstOrNull { (key, _) ->
                    key.equals(HEADER_CONTENT_LENGTH, ignoreCase = true)
                }?.value
                ?: return 0L
            contentLength.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        } catch (error: Exception) {
            Apm.recordInternalError(ERROR_TAG_CONTENT_LENGTH, error)
            0L
        }
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_WEBVIEW = "webview"

        /** 自监控 tag：提取 HTTP 状态码失败。 */
        private const val ERROR_TAG_STATUS_CODE = "webview_status_code"

        /** 自监控 tag：提取 Content-Length 失败。 */
        private const val ERROR_TAG_CONTENT_LENGTH = "webview_content_length"

        /** 慢资源事件。 */
        private const val EVENT_SLOW_RESOURCE = "slow_resource"

        /** 瀑布图摘要事件。 */
        private const val EVENT_RESOURCE_WATERFALL = "resource_waterfall"

        /** 字段：页面 URL。 */
        private const val FIELD_PAGE_URL = "pageUrl"

        /** 字段：URL。 */
        private const val FIELD_URL = "url"

        /** 字段：资源类型。 */
        private const val FIELD_RESOURCE_TYPE = "resourceType"

        /** 字段：耗时。 */
        private const val FIELD_DURATION_MS = "durationMs"

        /** 字段：阈值。 */
        private const val FIELD_THRESHOLD = "threshold"

        /** 字段：总数量。 */
        private const val FIELD_TOTAL_COUNT = "totalCount"

        /** 字段：慢资源数。 */
        private const val FIELD_SLOW_COUNT = "slowCount"

        /** 字段：关键路径资源数。 */
        private const val FIELD_CRITICAL_COUNT = "criticalCount"

        /** 字段：总耗时。 */
        private const val FIELD_TOTAL_DURATION_MS = "totalDurationMs"

        /** 字段：资源 HTTP 状态码。 */
        private const val FIELD_HTTP_STATUS = "httpStatus"

        /** 字段：单个资源响应字节数。 */
        private const val FIELD_SIZE_BYTES = "sizeBytes"

        /** 字段：页面已观测子资源总字节数。 */
        private const val FIELD_TOTAL_SIZE_BYTES = "totalSizeBytes"

        // --- 资源类型常量 ---
        /** 资源类型：脚本。 */
        private const val RESOURCE_TYPE_SCRIPT = "script"

        /** 资源类型：样式表。 */
        private const val RESOURCE_TYPE_STYLESHEET = "stylesheet"

        /** 资源类型：图片。 */
        private const val RESOURCE_TYPE_IMAGE = "image"

        /** 资源类型：XHR 请求。 */
        private const val RESOURCE_TYPE_XHR = "xhr"

        /** 资源类型：其他。 */
        private const val RESOURCE_TYPE_OTHER = "other"

        // --- URL 模式常量 ---
        /** HTTP 协议前缀。 */
        private const val HTTP_PREFIX = "http://"

        /** HTTPS 协议前缀。 */
        private const val HTTPS_PREFIX = "https://"

        /** JS 文件扩展名。 */
        private const val JS_EXTENSION = ".js"

        /** JS 查询参数标识。 */
        private const val JS_QUERY_PARAM = ".js?"

        /** CSS 文件扩展名。 */
        private const val CSS_EXTENSION = ".css"

        /** CSS 查询参数标识。 */
        private const val CSS_QUERY_PARAM = ".css?"

        /** PNG 图片扩展名。 */
        private const val PNG_EXTENSION = ".png"

        /** JPG 图片扩展名。 */
        private const val JPG_EXTENSION = ".jpg"

        /** JPEG 图片扩展名。 */
        private const val JPEG_EXTENSION = ".jpeg"

        /** GIF 图片扩展名。 */
        private const val GIF_EXTENSION = ".gif"

        /** WebP 图片扩展名。 */
        private const val WEBP_EXTENSION = ".webp"

        /** SVG 图片扩展名。 */
        private const val SVG_EXTENSION = ".svg"

        /** API 路径片段。 */
        private const val API_PATH_SEGMENT = "/api/"

        /** XHR 查询参数标识。 */
        private const val XHR_QUERY_PARAM = "xhr=1"

        /** Content-Length 响应头名称。 */
        private const val HEADER_CONTENT_LENGTH = "Content-Length"

        /** Scripts starting near navigation start are treated as critical. */
        private const val CRITICAL_START_WINDOW_MS = 1_000L

    }
}

/**
 * 单个资源加载记录。
 * 记录每个子资源的 URL、类型、开始/结束时间、耗时等信息。
 */
data class ResourceRecord(
    /** Owning page URL. */
    val pageUrl: String = "",
    /** 资源 URL。 */
    val url: String,
    /** 资源类型：script、stylesheet、image、xhr、other。 */
    val resourceType: String,
    /** 加载开始时间（毫秒时间戳）。 */
    val startTimeMs: Long,
    /** 加载结束时间（毫秒时间戳），0 表示未完成。 */
    var endTimeMs: Long = 0,
    /** 加载耗时（毫秒），0 表示未完成。 */
    var durationMs: Long = 0,
    /** HTTP 状态码，0 表示未知。 */
    var httpStatus: Int = 0,
    /** 资源大小（字节），0 表示未知。 */
    var sizeBytes: Long = 0
)

/**
 * 瀑布图统计结果。
 * 汇总一个页面加载过程中所有子资源的加载情况。
 */
data class WaterfallResult(
    /** 页面 URL。 */
    val pageUrl: String,
    /** 总资源加载数量。 */
    val totalCount: Int,
    /** 慢资源列表。 */
    val slowResources: List<ResourceRecord>,
    /** 关键路径资源列表（阻塞渲染的资源）。 */
    val criticalPathResources: List<ResourceRecord>,
    /** 页面整体加载耗时（毫秒）。 */
    val totalDurationMs: Long
)
