package com.apm.remoteconfig

import com.apm.uploader.HttpHeaderProvider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Performs one bounded authenticated GET against the Collector remote-config endpoint. */
internal interface RemoteConfigTransport {

    /** Fetches the current entity using [etag] for conditional validation. */
    fun fetch(etag: String?): RemoteConfigHttpResponse
}

/** HttpURLConnection transport with strict identity headers and bounded response consumption. */
internal class HttpRemoteConfigTransport(
    /** Immutable endpoint and installation identity. */
    private val config: RemoteConfigClientConfig,
    /** Per-request short-lived credential provider shared with the event uploader. */
    private val headerProvider: HttpHeaderProvider
) : RemoteConfigTransport {

    /** Executes one request and closes every response/error stream before disconnecting. */
    override fun fetch(etag: String?): RemoteConfigHttpResponse {
        var connection: HttpURLConnection? = null
        try {
            val dynamicHeaders = validateDynamicHeaders(headerProvider.currentHeaders())
            connection = (URL(config.endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = METHOD_GET
                connectTimeout = config.connectTimeoutMs
                readTimeout = config.readTimeoutMs
                useCaches = false
                // 认证头只允许发往配置的确切 HTTPS 端点；跟随重定向会把凭据带到其他主机。
                instanceFollowRedirects = false
                doInput = true
                setRequestProperty(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                setRequestProperty(HEADER_APP_ID, config.appId)
                setRequestProperty(HEADER_ENVIRONMENT, config.environment)
                setRequestProperty(HEADER_INSTALLATION_ID, config.installationId)
                val safeEtag = sanitizeEtag(etag)
                if (safeEtag != null) {
                    setRequestProperty(HEADER_IF_NONE_MATCH, safeEtag)
                }
                for ((name, value) in dynamicHeaders) {
                    setRequestProperty(name, value)
                }
            }
            val status = connection.responseCode
            val body = if (status == HTTP_OK) {
                readBounded(connection.inputStream, config.maxResponseBytes)
                    .toString(Charsets.UTF_8)
            } else {
                // Drain a bounded error body so keep-alive resources are not retained indefinitely.
                connection.errorStream?.use { stream -> readBounded(stream, config.maxResponseBytes) }
                null
            }
            return RemoteConfigHttpResponse(
                statusCode = status,
                etag = sanitizeEtag(connection.getHeaderField(HEADER_ETAG)),
                body = body,
                // 缺失 Date 头时返回 0（未锚定），由消费方按无服务端时间处理；
                // 不能回退到设备墙钟，否则错误的本地时间会成为过期判定锚点。
                serverTimeMs = connection.getHeaderFieldDate(HEADER_DATE, 0L)
            )
        } finally {
            connection?.disconnect()
        }
    }

    /** Validates dynamic credentials and prevents identity/conditional header replacement. */
    private fun validateDynamicHeaders(headers: Map<String, String>): Map<String, String> {
        for ((name, value) in headers) {
            require(name.isNotBlank()) { "Invalid remote config header name" }
            require(name.all { character ->
                character.code in VISIBLE_ASCII_MIN..VISIBLE_ASCII_MAX &&
                    character !in HEADER_NAME_SEPARATORS
            }) {
                "Invalid remote config header name"
            }
            require(
                value.all { character ->
                    character == '\t' || character.code in HEADER_VALUE_MIN..VISIBLE_ASCII_MAX
                }
            ) {
                "Invalid remote config header value"
            }
            require(name.lowercase(Locale.US) !in RESERVED_HEADER_NAMES) {
                "Remote config identity header cannot be overridden"
            }
        }
        return headers
    }

    /** Reads a stream to EOF while rejecting responses that exceed [maxBytes]. */
    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        stream.use { input ->
            val output = ByteArrayOutputStream(minOf(maxBytes, INITIAL_RESPONSE_CAPACITY))
            val buffer = ByteArray(RESPONSE_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) {
                    break
                }
                require(output.size() + count <= maxBytes) { "Remote config response is too large" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }

    /** Drops malformed or overlong ETags before storing or re-sending in `If-None-Match`. */
    private fun sanitizeEtag(raw: String?): String? {
        if (raw.isNullOrBlank() || raw.length > MAX_ETAG_CHARS) {
            return null
        }
        return if (raw.all { ch -> ch.code in HEADER_VALUE_MIN..VISIBLE_ASCII_MAX }) raw else null
    }

    companion object {
        /** HTTP request and status constants. */
        private const val METHOD_GET = "GET"
        private const val HTTP_OK = 200

        /** Header names shared with AndroidAPM-Server. */
        private const val HEADER_ACCEPT = "Accept"
        private const val HEADER_APP_ID = "X-APM-App-Id"
        private const val HEADER_ENVIRONMENT = "X-APM-Environment"
        private const val HEADER_INSTALLATION_ID = "X-APM-Installation-Id"
        private const val HEADER_IF_NONE_MATCH = "If-None-Match"
        private const val HEADER_ETAG = "ETag"
        private const val HEADER_DATE = "Date"

        /** Expected response media type. */
        private const val CONTENT_TYPE_JSON = "application/json"

        /** Bounded response allocation constants. */
        private const val INITIAL_RESPONSE_CAPACITY = 8 * 1_024
        private const val RESPONSE_BUFFER_BYTES = 4 * 1_024

        /** Conservative header character bounds. */
        private const val VISIBLE_ASCII_MIN = 0x21
        private const val VISIBLE_ASCII_MAX = 0x7E
        private const val HEADER_VALUE_MIN = 0x20
        /** Maximum safe ETag length persisted and sent in conditional requests. */
        private const val MAX_ETAG_CHARS = 512

        /** RFC separators excluded from the conservative header-name token subset. */
        private const val HEADER_NAME_SEPARATORS = "()<>@,;:\\\"/[]?={} \t"

        /** Headers owned by this transport and unavailable to credential providers. */
        private val RESERVED_HEADER_NAMES = setOf(
            HEADER_ACCEPT.lowercase(Locale.US),
            HEADER_APP_ID.lowercase(Locale.US),
            HEADER_ENVIRONMENT.lowercase(Locale.US),
            HEADER_INSTALLATION_ID.lowercase(Locale.US),
            HEADER_IF_NONE_MATCH.lowercase(Locale.US),
            "host",
            "connection",
            "content-length",
            "transfer-encoding"
        )
    }
}
