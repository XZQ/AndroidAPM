package com.apm.uploader

import com.apm.model.ApmEvent
import com.apm.model.ApmBatchEnvelopeSerializer
import com.apm.model.ApmResourceContext
import com.apm.model.ApmWireProtocol
import com.apm.model.EncodedApmBatch
import com.apm.model.ProtobufSerializer
import com.apm.model.SerializationFormat
import com.apm.model.toLineProtocol
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

/**
 * HTTP 上传实现。
 * 将 APM 事件通过 HTTP POST 发送到远端服务器。
 *
 * 支持能力：
 * - Line Protocol 格式批量上报
 * - 自定义 Headers（鉴权、设备信息等）
 * - 每请求动态 Headers（短期 Token、撤销与刷新）
 * - 连接超时/读取超时配置
 * - Gzip 压缩上传（可选）
 * - 自动重试（由 [RetryingApmUploader] 外层处理）
 *
 * 使用方式：
 * ```kotlin
 * Apm.init(this, ApmConfig(
 *     endpoint = "https://apm.example.com/api/v1/events",
 *     uploader = HttpApmUploader(
 *         endpoint = "https://apm.example.com/api/v1/events",
 *         headerProvider = HttpHeaderProvider {
 *             mapOf("Authorization" to "Bearer ${'$'}{tokenManager.currentToken()}")
 *         }
 *     )
 * ))
 * ```
 */
class HttpApmUploader(
    /** 上传目标地址（HTTP/HTTPS）。 */
    private val endpoint: String,
    /** 每次请求解析上传地址；远程覆盖仅接受 HTTPS。 */
    private val endpointProvider: HttpEndpointProvider = HttpEndpointProvider.DEFAULT,
    /** 自定义 HTTP Headers（如鉴权 Token、设备信息）。 */
    private val headers: Map<String, String> = emptyMap(),
    /** 每次请求动态获取的 Headers；同名项覆盖静态 [headers]。 */
    private val headerProvider: HttpHeaderProvider = HttpHeaderProvider.EMPTY,
    /** HTTP 连接超时（毫秒）。 */
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    /** HTTP 读取超时（毫秒）。 */
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    /** 是否启用 Gzip 压缩上传。 */
    private val enableGzip: Boolean = false,
    /** 事件序列化格式。 */
    private val serializationFormat: SerializationFormat = SerializationFormat.LINE_PROTOCOL,
    /** 日志输出，由宿主注入以尊重全局 debugLogging 开关。 */
    private val logger: UploaderLogger = UploaderLogger.DEFAULT,
    /** Standard resource identity embedded in versioned batch envelopes. */
    private val resourceContext: ApmResourceContext = ApmResourceContext(),
    /** Maximum uncompressed encoded bytes in one versioned HTTP request. */
    private val maxBatchBytes: Int = DEFAULT_MAX_BATCH_BYTES
) : BatchApmUploader, ValidatingApmUploader {

    /** Serializes request admission with shutdown, without holding a lock across network I/O. */
    private val lifecycleLock = Any()

    /** All requests admitted before shutdown, including concurrently invoked host uploads. */
    private val activeConnections = Collections.newSetFromMap(IdentityHashMap<HttpURLConnection, Boolean>())

    /** Sticky close gate checked at admission and before every physical split request. */
    @Volatile
    private var stopped = false

    /**
     * Stops request admission and requests cancellation of every active connection. Some platform
     * disconnect implementations wait on blocked I/O locks, so each cancellation runs on its own
     * daemon instead of blocking consent revocation or preventing cancellation of another request.
     */
    override fun shutdown() {
        val connections = synchronized(lifecycleLock) {
            if (stopped) return
            stopped = true
            activeConnections.toList()
        }
        for (connection in connections) {
            cancellationThreadFactory.newThread { disconnectSafely(connection) }.start()
        }
    }

    /** Whether shutdown was requested and every admitted HTTP operation has actually returned. */
    fun isShutdownComplete(): Boolean = synchronized(lifecycleLock) {
        stopped && activeConnections.isEmpty()
    }

    /** Exposes the existing shutdown evidence through the nullable [ApmUploader] capability. */
    override fun isUploadWorkerStopped(): Boolean? = isShutdownComplete()

    /** Rejects identity-incompatible durable rows without changing their historical identity. */
    override fun rejectionReason(event: ApmEvent): UploadRejectionReason? {
        if (serializationFormat == SerializationFormat.PROTOBUF_ENVELOPE_V2 ||
            serializationFormat == SerializationFormat.PROTOBUF_ENVELOPE_V3
        ) {
            try {
                ProtobufSerializer.validateDecimalFieldBudget(event, maxBatchBytes)
            } catch (_: IllegalArgumentException) {
                return UploadRejectionReason.DECIMAL_BUDGET_EXCEEDED
            }
        }
        if (serializationFormat == SerializationFormat.PROTOBUF_ENVELOPE_V2) {
            return if (event.occurrence != null) UploadRejectionReason.OCCURRENCE_UNSUPPORTED else null
        }
        if (serializationFormat != SerializationFormat.PROTOBUF_ENVELOPE_V3) return null
        if (event.occurrence == null) return UploadRejectionReason.OCCURRENCE_REQUIRED
        return try {
            ProtobufSerializer.validateOccurrence(event.occurrence)
            null
        } catch (_: IllegalArgumentException) {
            UploadRejectionReason.OCCURRENCE_INVALID
        }
    }

    init {
        require(maxBatchBytes in 1..MAX_BATCH_BYTES) {
            "maxBatchBytes must be between 1 and $MAX_BATCH_BYTES"
        }
        // HttpURLConnection rejects non-positive timeouts per request; fail once at construction.
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
    }

    /**
     * 最近一次失败时服务端建议的重试延迟（毫秒）。
     * 来自 429/503 响应的 Retry-After 头；成功或无建议时为 null。
     */
    @Volatile
    private var lastRetryAfterMs: Long? = null

    /**
     * 返回服务端建议的下次重试延迟。
     *
     * @return Retry-After 换算的毫秒数，无建议时为 null
     */
    override fun retryAfterHintMs(): Long? = lastRetryAfterMs

    /**
     * 批量上传多条事件。
     * 根据 [serializationFormat] 选择编码方式，一次性发送减少 HTTP 请求数。
     *
     * @param events 要上传的事件列表
     * @return true 表示完整批次上传成功
     */
    override fun uploadBatch(events: List<ApmEvent>): Boolean {
        // Clear any Retry-After hint from a prior attempt before early returns so local rejection,
        // oversize failure, or empty-batch success never reuses a stale server backoff.
        lastRetryAfterMs = null
        if (stopped) return false
        if (events.isEmpty()) {
            return true
        }
        if (serializationFormat == SerializationFormat.PROTOBUF_ENVELOPE_V2 ||
            serializationFormat == SerializationFormat.PROTOBUF_ENVELOPE_V3
        ) {
            return uploadVersionedBatches(events)
        }
        val payload = when (serializationFormat) {
            SerializationFormat.PROTOBUF -> ProtobufSerializer.serializeBatch(events)
            SerializationFormat.LINE_PROTOCOL -> {
                events.joinToString(separator = LINE_SEPARATOR) { it.toLineProtocol() }
                    .toByteArray(Charsets.UTF_8)
            }
            SerializationFormat.PROTOBUF_ENVELOPE_V2 -> error("Handled before legacy serialization")
            SerializationFormat.PROTOBUF_ENVELOPE_V3 -> error("Handled before legacy serialization")
        }
        return sendHttpPost(payload, ackExpectation = null)
    }

    /** Splits a versioned logical upload by encoded bytes and requires an exact ACK for each part. */
    private fun uploadVersionedBatches(events: List<ApmEvent>): Boolean {
        // Direct callers retain whole-batch Boolean semantics; durable workers isolate rows first.
        if (events.any { rejectionReason(it) != null }) return false
        val schemaVersion = selectedEnvelopeSchemaVersion()
        val encodedBatches = encodeWithinBudget(events) ?: return false
        for (batch in encodedBatches) {
            if (stopped) return false
            val accepted = sendHttpPost(
                payload = batch.payload,
                ackExpectation = AckExpectation(schemaVersion, batch.batchId, batch.eventCount)
            )
            if (!accepted) {
                // Earlier parts may already be ACKed; at-least-once retry safely resends them by eventId.
                return false
            }
        }
        return true
    }

    /**
     * Builds deterministic sub-batches whose uncompressed protobuf payload stays within budget.
     *
     * 拆分与编码算法由 [ApmBatchEnvelopeSerializer.serializeWithinBudget] 提供：每事件只编码
     * 一次、候选批尺寸用精确增量求和判定，消除逐候选全量重序列化的 O(N^2) 行为。
     * 单事件超出预算时返回 null 并记录失败。
     */
    private fun encodeWithinBudget(events: List<ApmEvent>): List<EncodedApmBatch>? {
        val encodedBatches = when (serializationFormat) {
            SerializationFormat.PROTOBUF_ENVELOPE_V2 ->
                ApmBatchEnvelopeSerializer.serializeWithinBudget(
                    events = events,
                    resource = resourceContext,
                    maxBatchBytes = maxBatchBytes,
                    sentAtMs = System.currentTimeMillis()
                )
            SerializationFormat.PROTOBUF_ENVELOPE_V3 ->
                ApmBatchEnvelopeSerializer.serializeWithinBudgetV3(
                    events = events,
                    resource = resourceContext,
                    maxBatchBytes = maxBatchBytes,
                    sentAtMs = System.currentTimeMillis()
                )
            else -> error("Versioned batch encoding requires an explicit envelope format")
        }
        if (encodedBatches == null) {
            logger.e("Versioned APM event exceeds maxBatchBytes=$maxBatchBytes")
        }
        return encodedBatches
    }

    /**
     * 发送 HTTP POST 请求。
     *
     * @param payload 请求体字节数组
     * @return true 表示服务端接受（HTTP 2xx），false 表示失败
     */
    private fun sendHttpPost(payload: ByteArray, ackExpectation: AckExpectation?): Boolean {
        if (stopped) return false
        var connection: HttpURLConnection? = null
        try {
            // Resolve credentials before opening the connection. Provider failures keep durable
            // rows pending instead of reusing a stale token retained by this uploader.
            val requestHeaders = resolveRequestHeaders()
            val requestEndpoint = resolveRequestEndpoint()
            // 建立 HTTP 连接
            val url = URL(requestEndpoint)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = METHOD_POST
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                // Never auto-follow redirects: 301/302/303 downgrade POST to GET (silently losing
                // payloads on legacy 200 ACK paths) and cross-host redirects leak auth headers.
                instanceFollowRedirects = false
                // 根据序列化格式设置 Content-Type
                val contentType = when (serializationFormat) {
                    SerializationFormat.PROTOBUF -> CONTENT_TYPE_PROTOBUF
                    SerializationFormat.LINE_PROTOCOL -> CONTENT_TYPE_TEXT
                    SerializationFormat.PROTOBUF_ENVELOPE_V2 -> ApmWireProtocol.CONTENT_TYPE_ENVELOPE_V2
                    SerializationFormat.PROTOBUF_ENVELOPE_V3 -> ApmWireProtocol.CONTENT_TYPE_ENVELOPE_V3
                }
                setRequestProperty(HEADER_CONTENT_TYPE, contentType)
                setRequestProperty(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                doOutput = true
                doInput = true
                useCaches = false
            }

            synchronized(lifecycleLock) {
                if (stopped) return false
                activeConnections.add(connection)
            }

            // 设置自定义 Headers（鉴权、设备信息等）
            for ((key, value) in requestHeaders) {
                connection.setRequestProperty(key, value)
            }
            if (ackExpectation != null) {
                // Protocol-owned headers let collectors reject unsupported schemas before parsing.
                connection.setRequestProperty(
                    ApmWireProtocol.HEADER_SCHEMA_VERSION,
                    ackExpectation.schemaVersion.toString()
                )
                connection.setRequestProperty(ApmWireProtocol.HEADER_SDK_VERSION, ApmWireProtocol.SDK_VERSION)
                connection.setRequestProperty(ApmWireProtocol.HEADER_BATCH_ID, ackExpectation.batchId)
                connection.setRequestProperty(
                    ApmWireProtocol.HEADER_EVENT_COUNT,
                    ackExpectation.eventCount.toString()
                )
            }
            // All headers must be set before outputStream establishes the connection.
            if (enableGzip) {
                connection.setRequestProperty(HEADER_CONTENT_ENCODING, ENCODING_GZIP)
            }

            // 写入请求体（可选 Gzip 压缩）
            if (stopped) return false
            val outputStream: OutputStream = connection.outputStream
            if (enableGzip) {
                // Gzip 压缩模式；8 KiB 内部缓冲避免默认 512 字节对 socket 流的频繁小写入
                val gzipStream = GZIPOutputStream(outputStream, GZIP_BUFFER_SIZE)
                gzipStream.use { gos ->
                    gos.write(payload)
                    gos.finish()
                }
            } else {
                // 直接写入
                outputStream.use { os ->
                    os.write(payload)
                    os.flush()
                }
            }

            // 读取响应码
            val responseCode = connection.responseCode
            if (stopped) return false

            // 仅尝试排空已经可读的有界正文；4xx 同时提取受限安全错误码辅助排障（单次排空）。
            val clientErrorCode = if (responseCode in HTTP_CLIENT_ERROR until HTTP_SERVER_ERROR) {
                captureClientErrorCodeIfAvailable(connection, responseCode)
            } else {
                if (!drainResponse(connection, responseCode)) {
                    // ACK uses headers only. A large or trickling body must not monopolize delivery.
                    disconnectSafely(connection)
                }
                null
            }

            // 限流/服务不可用时解析服务端建议的重试延迟，其余情况清除旧提示
            lastRetryAfterMs = if (
                responseCode == HTTP_TOO_MANY_REQUESTS ||
                responseCode == HTTP_SERVICE_UNAVAILABLE
            ) {
                parseRetryAfterMs(connection)
            } else {
                null
            }

            return when {
                // 成功：2xx
                responseCode in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX -> {
                    if (ackExpectation == null || hasMatchingAck(connection, ackExpectation)) {
                        !stopped
                    } else {
                        logger.w("Versioned batch received 2xx without an exact whole-batch ACK")
                        false
                    }
                }
                // 限流：429
                responseCode == HTTP_TOO_MANY_REQUESTS -> {
                    val codeSuffix = clientErrorCode?.let { " code=$it" }.orEmpty()
                    logger.w("Server rate limited: $responseCode retryAfterMs=$lastRetryAfterMs$codeSuffix")
                    false
                }
                // 服务端错误：5xx
                responseCode >= HTTP_SERVER_ERROR -> {
                    logger.w("Server error: $responseCode")
                    false
                }
                // 其他错误
                else -> {
                    val codeSuffix = clientErrorCode?.let { " code=$it" }.orEmpty()
                    logger.w("Upload failed: HTTP $responseCode$codeSuffix")
                    false
                }
            }
        } catch (e: Exception) {
            // 网络异常（DNS、连接超时、读取超时等）：
            // 交换未完成，此时断开连接释放底层 socket
            logger.e("HTTP upload error: ${e.message}")
            // 交换未完成，服务端没有给出新建议；清除旧的 429/503 提示避免后续失败复用。
            lastRetryAfterMs = null
            connection?.let(::disconnectSafely)
            return false
        } finally {
            if (stopped) connection?.let(::disconnectSafely)
            synchronized(lifecycleLock) {
                activeConnections.remove(connection)
            }
        }
        // 正常完成的交换不调用 disconnect()，让底层连接回到 keep-alive 池复用
    }

    /** Cancels one platform connection without allowing a recoverable close failure to skip others. */
    private fun disconnectSafely(connection: HttpURLConnection) {
        try {
            connection.disconnect()
        } catch (error: Exception) {
            logger.e("HTTP cancellation failed", error)
        }
    }

    /** Returns true only when the collector echoes the exact schema, batch identity, and event count. */
    private fun hasMatchingAck(connection: HttpURLConnection, expectation: AckExpectation): Boolean {
        val schema = parseCanonicalPositiveInt(
            connection.getHeaderField(ApmWireProtocol.HEADER_SCHEMA_VERSION)
        )
        val batchId = connection.getHeaderField(ApmWireProtocol.HEADER_BATCH_ID)
        val eventCount = parseCanonicalPositiveInt(
            connection.getHeaderField(ApmWireProtocol.HEADER_EVENT_COUNT)
        )
        return schema == expectation.schemaVersion &&
            batchId == expectation.batchId &&
            eventCount == expectation.eventCount
    }

    /** Returns the exact schema selected by the configured explicit envelope format. */
    private fun selectedEnvelopeSchemaVersion(): Int {
        return when (serializationFormat) {
            SerializationFormat.PROTOBUF_ENVELOPE_V2 ->
                ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2
            SerializationFormat.PROTOBUF_ENVELOPE_V3 ->
                ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V3
            else -> error("No explicit envelope schema selected")
        }
    }

    /** Parses an ACK integer only from its canonical unsigned decimal representation. */
    private fun parseCanonicalPositiveInt(value: String?): Int? {
        if (value.isNullOrEmpty() || value.any { it !in '0'..'9' }) return null
        if (value.length > 1 && value.first() == '0') return null
        return value.toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * Merges static and per-request headers and rejects unsafe transport overrides.
     *
     * @return validated header snapshot for one request
     */
    private fun resolveRequestHeaders(): Map<String, String> {
        val merged = LinkedHashMap<String, String>(headers.size + DEFAULT_DYNAMIC_HEADER_CAPACITY)
        merged.putAll(headers)
        // A fresh snapshot on every call allows token rotation without rebuilding the SDK.
        merged.putAll(headerProvider.currentHeaders())
        for ((name, value) in merged) {
            require(isValidHeaderName(name)) { "Invalid HTTP header name" }
            require(isValidHeaderValue(value)) { "Invalid HTTP header value" }
            require(name.lowercase(Locale.US) !in RESERVED_HEADER_NAMES) {
                "Transport header cannot be overridden: $name"
            }
        }
        return merged
    }

    /**
     * Resolves one upload destination and falls back to the bundled endpoint on unsafe overrides.
     *
     * Remote endpoint rotation is deliberately stricter than the bootstrap endpoint: only HTTPS
     * URLs with a host and without embedded credentials are accepted. Provider failures also retain
     * the bootstrap endpoint so a control-plane outage cannot disable telemetry delivery.
     */
    private fun resolveRequestEndpoint(): String {
        val candidate = try {
            endpointProvider.currentEndpoint(endpoint).trim()
        } catch (error: Exception) {
            logger.w("HTTP endpoint provider failed; retaining bootstrap endpoint")
            return endpoint
        }
        if (candidate == endpoint) {
            return endpoint
        }
        val parsed = try {
            URL(candidate)
        } catch (error: Exception) {
            logger.w("Rejected invalid remote HTTP endpoint; retaining bootstrap endpoint")
            return endpoint
        }
        if (parsed.protocol != HTTPS_SCHEME || parsed.host.isNullOrBlank() || parsed.userInfo != null) {
            logger.w("Rejected unsafe remote HTTP endpoint; retaining bootstrap endpoint")
            return endpoint
        }
        return parsed.toExternalForm()
    }

    /** Returns whether a header name is a conservative RFC token accepted by HttpURLConnection. */
    private fun isValidHeaderName(name: String): Boolean {
        return name.isNotEmpty() && name.all { character ->
            character.code in HEADER_VISIBLE_ASCII_MIN..HEADER_VISIBLE_ASCII_MAX &&
                character !in HEADER_NAME_SEPARATORS
        }
    }

    /** Returns whether a header value is free of CR/LF and other control characters. */
    private fun isValidHeaderValue(value: String): Boolean {
        // 上限与 Android HttpURLConnection 一致：>= 0x7F（DEL 与非 ASCII）会在
        // setRequestProperty 处抛异常。若此处放行，每个请求都会在设置头时失败，
        // 交付无限停滞且只留下通用错误日志。
        return value.all { character ->
            character == '\t' || character.code in HEADER_VALUE_VISIBLE_MIN..HEADER_VISIBLE_ASCII_MAX
        }
    }

    /**
     * Drains an immediately readable 4xx error body via [drainResponse] and extracts at most
     * a bounded machine-readable JSON `code` token for troubleshooting without logging PII/text.
     *
     * @param connection active HTTP connection
     * @param responseCode HTTP status code already read
     * @return sanitized safe `code` token on 4xx responses, or null when absent/unreadable/non-4xx
     */
    private fun captureClientErrorCodeIfAvailable(
        connection: HttpURLConnection,
        responseCode: Int
    ): String? {
        if (responseCode !in HTTP_CLIENT_ERROR until HTTP_SERVER_ERROR) {
            return null
        }
        val snippet = ByteArray(MAX_ERROR_CODE_CAPTURE_BYTES)
        var capturedBytes = 0
        val drained = drainResponse(connection, responseCode) { chunk, count ->
            if (capturedBytes < snippet.size) {
                val toCopy = minOf(count, snippet.size - capturedBytes)
                System.arraycopy(chunk, 0, snippet, capturedBytes, toCopy)
                capturedBytes += toCopy
            }
        }
        if (!drained) {
            disconnectSafely(connection)
        }
        if (capturedBytes <= 0) {
            return null
        }
        val match = ERROR_CODE_JSON_REGEX.find(String(snippet, 0, capturedBytes, Charsets.UTF_8))
        return match?.groupValues?.getOrNull(1)
    }

    /**
     * Best-effort drain of a small, immediately available response body for connection reuse.
     *
     * Transfer framing, compression, unknown/large bodies, or unavailable bytes abandon reuse.
     * The caller disconnects abandoned responses; header-based ACK and status decisions remain unchanged.
     *
     * @param connection 当前 HTTP 连接
     * @param responseCode 已读取的响应码
     * @param onChunk optional consumer invoked for each immediately read chunk before discarding
     * @return true when no body remains; false when the connection must be discarded
     */
    private fun drainResponse(
        connection: HttpURLConnection,
        responseCode: Int,
        onChunk: ((ByteArray, Int) -> Unit)? = null
    ): Boolean {
        try {
            if (connection.getHeaderField(HEADER_TRANSFER_ENCODING) != null) {
                // Transfer-Encoding overrides Content-Length; chunk framing can wait even with available bytes.
                return false
            }
            val bodyLength = connection.contentLengthLong
            if (bodyLength == 0L) return true
            if (bodyLength < 0L || bodyLength > MAX_RESPONSE_DRAIN_BYTES ||
                connection.getHeaderField(HEADER_CONTENT_ENCODING) != null
            ) {
                // Unknown framing, compression, and large bodies cannot be safely drained for reuse.
                return false
            }
            // 4xx/5xx 的响应体在 errorStream 中，2xx/3xx 在 inputStream 中
            val stream: InputStream? = if (responseCode >= HTTP_CLIENT_ERROR) {
                connection.errorStream
            } else {
                connection.inputStream
            }
            if (stream == null) return false
            var reachedEof = false
            try {
                val input = stream
                val buffer = ByteArray(DRAIN_BUFFER_SIZE)
                val deadlineNanos = System.nanoTime() + MAX_RESPONSE_DRAIN_MS * NANOS_PER_MILLISECOND
                var remainingBytes = bodyLength.toInt()
                while (!stopped && remainingBytes > 0) {
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0L) return false
                    // Setting readTimeout after connect does not update every platform's socket.
                    // Only consume bytes already available; never wait for an optional response body.
                    val availableBytes = input.available()
                    if (availableBytes <= 0) return false
                    val count = input.read(buffer, 0, minOf(buffer.size, remainingBytes, availableBytes))
                    if (count == -1) {
                        reachedEof = true
                        return true
                    }
                    onChunk?.invoke(buffer, count)
                    remainingBytes -= count
                }
                reachedEof = remainingBytes == 0
                return reachedEof
            } finally {
                // Disconnect before close: some stream close implementations try to drain unread bytes.
                if (!reachedEof) disconnectSafely(connection)
                stream.close()
            }
        } catch (_: Exception) {
            // 排空失败（流已关闭/网络中断）不影响上传结果
            return false
        }
    }

    /**
     * 解析 Retry-After 响应头为毫秒延迟。
     *
     * 支持两种格式：秒数（如 "120"）与 HTTP-date（绝对时间）。
     *
     * @param connection 当前 HTTP 连接
     * @return 建议延迟毫秒数，无法解析时为 null
     */
    private fun parseRetryAfterMs(connection: HttpURLConnection): Long? {
        val headerValue = connection.getHeaderField(HEADER_RETRY_AFTER) ?: return null
        // 优先按秒数解析
        headerValue.trim().toLongOrNull()?.let { seconds ->
            if (seconds <= 0L) return 0L
            return if (seconds > Long.MAX_VALUE / MILLIS_PER_SECOND) {
                Long.MAX_VALUE
            } else {
                seconds * MILLIS_PER_SECOND
            }
        }
        // 回退按 HTTP-date 解析为绝对时间
        val dateMs = connection.getHeaderFieldDate(HEADER_RETRY_AFTER, 0L)
        if (dateMs > 0L) {
            val delta = dateMs - System.currentTimeMillis()
            // 过去的时间视为无建议
            return if (delta > 0L) delta else null
        }
        return null
    }

    companion object {
        /** Distinguishes the finite set of connections being cancelled for a stopped uploader. */
        private val cancellationSequence = AtomicLong()

        /** Named daemon/background factory owned by uploader, which deliberately does not depend on core. */
        private val cancellationThreadFactory = ThreadFactory { runnable ->
            Thread({
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: RuntimeException) {
                    // Plain JVM tests do not implement Android process priority APIs.
                }
                runnable.run()
            }, "apm-http-cancel-${cancellationSequence.incrementAndGet()}").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        /** HTTP 方法：POST。 */
        private const val METHOD_POST = "POST"

        /** Header: Content-Type。 */
        private const val HEADER_CONTENT_TYPE = "Content-Type"

        /** Header: Accept。 */
        private const val HEADER_ACCEPT = "Accept"

        /** Header: Content-Encoding。 */
        private const val HEADER_CONTENT_ENCODING = "Content-Encoding"

        /** Transfer framing must never enter the optional nonblocking drain path. */
        private const val HEADER_TRANSFER_ENCODING = "Transfer-Encoding"

        /** Content-Type: 纯文本（Line Protocol）。 */
        private const val CONTENT_TYPE_TEXT = "text/plain; charset=utf-8"

        /** Content-Type: Protobuf 二进制。 */
        private const val CONTENT_TYPE_PROTOBUF = "application/x-protobuf"

        /** Content-Type: JSON。 */
        private const val CONTENT_TYPE_JSON = "application/json"

        /** 编码：Gzip。 */
        private const val ENCODING_GZIP = "gzip"

        /** 默认连接超时：10 秒。 */
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000

        /** 默认读取超时：15 秒。 */
        private const val DEFAULT_READ_TIMEOUT_MS = 15_000

        /** Default uncompressed request-body budget for versioned batch envelopes. */
        const val DEFAULT_MAX_BATCH_BYTES = 1024 * 1024

        /** Absolute constructor bound preventing unreviewed multi-megabyte request buffers. */
        const val MAX_BATCH_BYTES = 4 * 1024 * 1024

        /** HTTP 成功状态码下限。 */
        private const val HTTP_SUCCESS_MIN = 200

        /** HTTP 成功状态码上限。 */
        private const val HTTP_SUCCESS_MAX = 299

        /** HTTP 限流状态码。 */
        private const val HTTP_TOO_MANY_REQUESTS = 429

        /** HTTP 服务不可用状态码（可能携带 Retry-After）。 */
        private const val HTTP_SERVICE_UNAVAILABLE = 503

        /** HTTP 客户端错误状态码起始（errorStream 生效边界）。 */
        private const val HTTP_CLIENT_ERROR = 400

        /** HTTP 服务端错误状态码起始。 */
        private const val HTTP_SERVER_ERROR = 500

        /** Header: Retry-After。 */
        private const val HEADER_RETRY_AFTER = "Retry-After"

        /** 响应排空缓冲区大小（字节）。 */
        private const val DRAIN_BUFFER_SIZE = 4096

        /** Maximum response bytes discarded for optional connection reuse. */
        private const val MAX_RESPONSE_DRAIN_BYTES = 64 * 1024

        /** Maximum bytes buffered from a 4xx error response solely to read its machine code. */
        private const val MAX_ERROR_CODE_CAPTURE_BYTES = 512

        /** Matches only short alphanumeric/punctuated JSON error codes so messages or PII never log. */
        private val ERROR_CODE_JSON_REGEX = Regex(""""code"\s*:\s*"([A-Za-z0-9_.:-]{1,64})"""")

        /** Monotonic CPU/drain deadline; unavailable bytes cause immediate disconnect instead of waiting. */
        private const val MAX_RESPONSE_DRAIN_MS = 1_000L

        /** Monotonic-clock conversion used to bound every response read. */
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /** Gzip 压缩内部缓冲大小（字节），覆盖已驻内存 payload 的单次写出。 */
        private const val GZIP_BUFFER_SIZE = 8 * 1024

        /** 每秒毫秒数。 */
        private const val MILLIS_PER_SECOND = 1000L

        /** 行分隔符。 */
        private const val LINE_SEPARATOR = "\n"

        /** Small initial capacity added for a typical Authorization-only provider. */
        private const val DEFAULT_DYNAMIC_HEADER_CAPACITY = 2

        /** Only secure transport is accepted for a remotely supplied upload endpoint. */
        private const val HTTPS_SCHEME = "https"

        /** Lowest visible ASCII code allowed in a header name. */
        private const val HEADER_VISIBLE_ASCII_MIN = 0x21

        /** Highest visible ASCII code allowed in a header name. */
        private const val HEADER_VISIBLE_ASCII_MAX = 0x7E

        /** Lowest non-control code allowed in a header value. */
        private const val HEADER_VALUE_VISIBLE_MIN = 0x20

        /** RFC separators excluded from the conservative header-name token subset. */
        private const val HEADER_NAME_SEPARATORS = "()<>@,;:\\\"/[]?={} \t"

        /** Transport-owned headers whose semantics must match the encoded request body. */
        private val RESERVED_HEADER_NAMES = setOf(
            HEADER_CONTENT_TYPE.lowercase(Locale.US),
            HEADER_CONTENT_ENCODING.lowercase(Locale.US),
            HEADER_ACCEPT.lowercase(Locale.US),
            ApmWireProtocol.HEADER_SCHEMA_VERSION.lowercase(Locale.US),
            ApmWireProtocol.HEADER_SDK_VERSION.lowercase(Locale.US),
            ApmWireProtocol.HEADER_BATCH_ID.lowercase(Locale.US),
            ApmWireProtocol.HEADER_EVENT_COUNT.lowercase(Locale.US),
            "content-length",
            "transfer-encoding",
            "connection",
            "host"
        )
    }

    /** Expected collector acknowledgement for one physical versioned request. */
    private data class AckExpectation(
        /** Exact explicit envelope schema sent in body and request header. */
        val schemaVersion: Int,
        /** Stable batch identity sent in both body and request header. */
        val batchId: String,
        /** Complete event count required in the response ACK. */
        val eventCount: Int
    )
}
