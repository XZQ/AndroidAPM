package com.apm.core.diagnostics

import java.security.MessageDigest

/**
 * Applies privacy filtering and hard size bounds before diagnostics leave the calling thread.
 */
internal object DiagnosticSanitizer {

    /** Sanitizes and bounds one diagnostic message. */
    fun sanitizeMessage(value: String): String {
        // Pre-bound untrusted exception/component text before regex passes to avoid scanning
        // multi-megabyte strings or worst-case regex allocations on caller threads.
        val preTruncated = value.length > MAX_SANITIZE_SCAN_CHARS
        val boundedInput = if (preTruncated) {
            value.substring(0, MAX_SANITIZE_SCAN_CHARS)
        } else {
            value
        }
        // Authorization headers are handled before generic key/value credentials so bearer payloads cannot leak.
        val withoutHeaders = SENSITIVE_HEADER_PATTERN.replace(boundedInput) { match ->
            "${match.groupValues[1]}$REDACTED_VALUE"
        }
        val withoutBearer = BEARER_PATTERN.replace(withoutHeaders, "Bearer $REDACTED_VALUE")
        val withoutEncoded = ENCODED_CREDENTIAL_PATTERN.replace(withoutBearer) { match ->
            "${match.groupValues[1]}%3D$REDACTED_VALUE"
        }
        val redacted = CREDENTIAL_PATTERN.replace(withoutEncoded) { match ->
            val quote = match.groupValues[3]
            if (quote.isNotEmpty()) {
                "${match.groupValues[1]}${match.groupValues[2]}$quote$REDACTED_VALUE$quote"
            } else {
                "${match.groupValues[1]}${match.groupValues[2]}$REDACTED_VALUE"
            }
        }
        val truncated = truncate(redacted, MAX_MESSAGE_CHARS)
        return if (preTruncated && !truncated.endsWith(TRUNCATED_SUFFIX)) {
            truncate(truncated + TRUNCATED_SUFFIX, MAX_MESSAGE_CHARS)
        } else {
            truncated
        }
    }

    /**
     * Converts a throwable into bounded safe fields.
     *
     * @param error throwable to sanitize
     * @param includeStack whether stack frames may be retained
     * @return controlled throwable fields
     */
    fun sanitizeThrowable(error: Throwable?, includeStack: Boolean): SanitizedThrowable {
        if (error == null) {
            return SanitizedThrowable(null, null, null, null)
        }
        // Retain only the first bounded frame set; causes and suppressed exceptions are intentionally excluded.
        // getStackTrace()/getMessage() 可被宿主 Throwable 子类覆写：错误上报路径自身抛出异常
        // 会穿透 catch 边界杀死 dispatcher worker 或周期任务，因此逐项隔离并降级为仅类名。
        val stack = if (includeStack) {
            try {
                error.stackTrace
                    .take(MAX_STACK_FRAMES)
                    .joinToString(separator = NEWLINE) { frame -> frame.toString() }
                    .takeIf { value -> value.isNotEmpty() }
                    ?.let { value -> truncate(value, MAX_EXCEPTION_CHARS) }
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val message = try {
            error.message?.let(::sanitizeMessage)
        } catch (_: Exception) {
            null
        }
        return SanitizedThrowable(
            className = error.javaClass.name,
            message = message,
            stackTrace = stack,
            stackHash = stack?.let(::sha256Prefix)
        )
    }

    /** Truncates a string and marks the loss explicitly. */
    private fun truncate(value: String, maxChars: Int): String {
        return if (value.length <= maxChars) {
            value
        } else {
            value.take(maxChars - TRUNCATED_SUFFIX.length) + TRUNCATED_SUFFIX
        }
    }

    /** Creates a compact stable fingerprint for a retained stack trace. */
    private fun sha256Prefix(value: String): String {
        val digest = MessageDigest.getInstance(SHA_256).digest(value.toByteArray(Charsets.UTF_8))
        // Two hex characters per byte; the first eight bytes provide a compact stable correlation key.
        return digest.take(HASH_PREFIX_BYTES).joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    /** Generic credential-shaped JSON, query, and form key/value pairs (quoted values consume spaces/delimiters). */
    private val CREDENTIAL_PATTERN = Regex(
        pattern = "(?i)([\"']?(?:token|access[_-]?token|refresh[_-]?token|password|api[_-]?key|client[_-]?secret|secret)[\"']?)(\\s*[:=]\\s*)(?:([\"'])[^\"'\\r\\n]*\\3|[^\"'&;\\s,}\\r\\n]+)"
    )
    /** URL-encoded credential key/value pairs (consumes percent-encoded payload chars until %26/%23/%0A/%0D or delimiter). */
    private val ENCODED_CREDENTIAL_PATTERN = Regex(
        pattern = "(?i)((?:token|access(?:_|%5F|-)?token|refresh(?:_|%5F|-)?token|password|api(?:_|%5F|-)?key|client(?:_|%5F|-)?secret|secret))%3D((?:(?!(?i)%26|%23|%0[ad])[^&\\s#])+)"
    )
    /**
     * Sensitive HTTP headers whose entire value must be removed.
     * Accepts both header lines and JSON-quoted keys (`"Authorization":"Basic ..."`), and consumes
     * a quoted value as a whole so the closing quote is not left with a partial secret.
     */
    private val SENSITIVE_HEADER_PATTERN = Regex(
        "(?i)([\"']?(?:Authorization|Cookie|Set-Cookie)[\"']?[\\t ]*:[\\t ]*)(?:[\"'][^\"'\\r\\n]*[\"']|[^\\r\\n]*)"
    )
    /** Standalone bearer credentials. */
    private val BEARER_PATTERN = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")
    /** Maximum stored message characters. */
    private const val MAX_MESSAGE_CHARS = 4_096
    /** Maximum input characters scanned by message redaction regexes before pre-truncation. */
    private const val MAX_SANITIZE_SCAN_CHARS = 16_384
    /** Maximum stored exception stack characters. */
    private const val MAX_EXCEPTION_CHARS = 16_384
    /** Maximum stored exception stack frames. */
    private const val MAX_STACK_FRAMES = 64
    /** Number of SHA-256 bytes retained in a stack fingerprint. */
    private const val HASH_PREFIX_BYTES = 8
    /** Explicit suffix added to truncated strings. */
    private const val TRUNCATED_SUFFIX = "...[truncated]"
    /** Replacement used for credential values. */
    private const val REDACTED_VALUE = "[REDACTED]"
    /** SHA-256 algorithm name. */
    private const val SHA_256 = "SHA-256"
    /** Platform-independent persisted stack separator. */
    private const val NEWLINE = "\n"
}

/** Controlled throwable fields stored in a diagnostic entry. */
internal data class SanitizedThrowable(
    /** Throwable class name. */
    val className: String?,
    /** Sanitized throwable message. */
    val message: String?,
    /** Bounded stack trace. */
    val stackTrace: String?,
    /** Stable stack fingerprint. */
    val stackHash: String?
)
