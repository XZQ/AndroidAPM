package com.apm.core.privacy

/**
 * 内置脱敏规则集。
 *
 * 覆盖常见的 PII 类型：手机号、邮箱、身份证号、URL 中的敏感参数（token、password）。
 * 邮箱使用线性扫描，其余规则使用有界候选正则；匹配内容被部分掩码处理。
 *
 * 使用方式：
 * ```kotlin
 * val rules = DefaultSanitizationRules.all()
 * val sanitizer = PiiSanitizer(rules)
 * ```
 */
object DefaultSanitizationRules {

    /**
     * 返回所有内置脱敏规则。
     */
    fun all(): List<SanitizationRule> = listOf(
        phoneRule(),
        emailRule(),
        idCardRule(),
        urlTokenRule(),
        urlPasswordRule()
    )

    // --- 长度快拒阈值 ---
    // 每条规则的最短可能命中长度：短于该长度的输入在数学上不可能命中模式，
    // 直接返回原值可跳过正则执行。绝大多数 metric 短值（"true"/"main"/数字文本）命中此路径。

    /** 手机号模式最少 11 位数字。 */
    private const val MIN_PHONE_INPUT_LENGTH = 11

    /** 邮箱模式最短形式为 `a@b.co`（6 字符）。 */
    private const val MIN_EMAIL_INPUT_LENGTH = 6

    /** 身份证模式固定 18 字符。 */
    private const val MIN_ID_CARD_INPUT_LENGTH = 18

    /** URL token 模式最短形式为 `auth=x`（6 字符）。 */
    private const val MIN_URL_TOKEN_INPUT_LENGTH = 6

    /** URL 密码模式最短形式为 `pwd=x`（5 字符）。 */
    private const val MIN_URL_PASSWORD_INPUT_LENGTH = 5

    // --- 规则实现 ---

    /**
     * 手机号脱敏规则。
     *
     * 匹配中国大陆手机号（1 开头，11 位）。
     * 脱敏策略：保留前 3 位和后 4 位，中间用 **** 替代。
     *
     * 示例：13812345678 → 138****5678
     */
    fun phoneRule(): SanitizationRule = SanitizationRule { input ->
        // 长度快拒：不足 11 字符的输入不可能包含 11 位手机号。
        if (input.length < MIN_PHONE_INPUT_LENGTH) input else PHONE_REGEX.replace(input) { match ->
            val phone = match.value
            "${phone.substring(0, 3)}****${phone.substring(7)}"
        }
    }

    /**
     * 邮箱脱敏规则。
     *
     * 匹配标准邮箱格式。
     * 脱敏策略：用户名只保留首字符 + ***，域名保留。
     *
     * 示例：user@example.com → u***@example.com
     */
    fun emailRule(): SanitizationRule = SanitizationRule { input ->
        maskEmails(input)
    }

    /**
     * Scans disjoint local/domain runs once, preserving the historical ASCII match and mask.
     * A failed domain is consumed before looking for the next @; long near-matches cannot restart
     * an unbounded regex from every local-part character.
     */
    private fun maskEmails(input: String): String {
        if (input.length < MIN_EMAIL_INPUT_LENGTH || '@' !in input) return input
        var cursor = 0
        var localStart = 0
        var copiedUntil = 0
        var output: StringBuilder? = null
        while (cursor < input.length) {
            val character = input[cursor]
            if (character != '@' || cursor == localStart) {
                if (!isEmailLocalCharacter(character)) localStart = cursor + 1
                cursor++
                continue
            }
            val at = cursor
            val domainStart = at + 1
            var domainEnd = domainStart
            var suffixStart = -1
            var matchedEnd = -1
            while (domainEnd < input.length && isEmailDomainCharacter(input[domainEnd])) {
                val domainCharacter = input[domainEnd]
                when {
                    domainCharacter == '.' -> suffixStart = if (domainEnd > domainStart) domainEnd + 1 else -1
                    !isAsciiLetter(domainCharacter) -> suffixStart = -1
                    suffixStart >= 0 && domainEnd - suffixStart + 1 >= 2 -> matchedEnd = domainEnd + 1
                }
                domainEnd++
            }
            if (matchedEnd >= 0) {
                val target = output ?: StringBuilder(input.length).also { output = it }
                target.append(input, copiedUntil, localStart)
                if (at - localStart > 1) target.append(input[localStart])
                target.append("***").append(input, at, matchedEnd)
                copiedUntil = matchedEnd
                cursor = matchedEnd
                localStart = cursor
            } else {
                cursor = domainEnd
                localStart = domainStart
            }
        }
        return output?.append(input, copiedUntil, input.length)?.toString() ?: input
    }

    /** ASCII letters accepted by the existing email contract. */
    private fun isAsciiLetter(value: Char): Boolean = value in 'a'..'z' || value in 'A'..'Z'

    /** Domain run characters; @ and local-only punctuation end this lookahead. */
    private fun isEmailDomainCharacter(value: Char): Boolean =
        isAsciiLetter(value) || value in '0'..'9' || value == '.' || value == '-'

    /** Local run characters accepted by the historical pattern. */
    private fun isEmailLocalCharacter(value: Char): Boolean =
        isEmailDomainCharacter(value) || value == '_' || value == '%' || value == '+'

    /**
     * 身份证号脱敏规则。
     *
     * 匹配 18 位身份证号（1-9 开头）。
     * 脱敏策略：保留前 4 位和后 4 位，中间 10 位用 ********** 替代。
     *
     * 示例：330102199001011234 → 3301**********1234
     */
    fun idCardRule(): SanitizationRule = SanitizationRule { input ->
        // 长度快拒：身份证模式固定 18 字符。
        if (input.length < MIN_ID_CARD_INPUT_LENGTH) input else ID_CARD_REGEX.replace(input) { match ->
            val id = match.value
            "${id.substring(0, 4)}**********${id.substring(14)}"
        }
    }

    /**
     * URL token 参数脱敏规则。
     *
     * 匹配 URL query 中的 token/session/api_key/secret/access_token/auth/credential 等敏感参数，
     * 以及 secret_key/private_key/access_key/appkey/sign_key/encryption_key/client_key 这类
     * 复合密钥参数名（裸 `key=` 及其 `monkey=`/`hotkey=` 之类后缀不是敏感参数，不处理）。
     * 脱敏策略：将值替换为 ***。
     *
     * 示例：?token=abc123&user=test → ?token=***&user=test
     */
    fun urlTokenRule(): SanitizationRule = SanitizationRule { input ->
        // 长度与等号快拒：最短命中形式是 `auth=x`，无 '=' 时跳过正则分配与扫描。
        if (input.length < MIN_URL_TOKEN_INPUT_LENGTH || '=' !in input) input else URL_TOKEN_REGEX.replace(input) { match ->
            // 保留参数名，替换值
            val group = match.value
            val eqIndex = group.indexOf('=')
            if (eqIndex >= 0) {
                "${group.substring(0, eqIndex + 1)}***"
            } else {
                group
            }
        }
    }

    /**
     * URL password 参数脱敏规则。
     *
     * 匹配 URL query 中的 password/passwd/pwd 参数。
     * 脱敏策略：将值替换为 ***。
     *
     * 示例：?password=secret123 → ?password=***
     */
    fun urlPasswordRule(): SanitizationRule = SanitizationRule { input ->
        // 长度与等号快拒：最短命中形式是 `pwd=x`，无 '=' 时跳过正则分配与扫描。
        if (input.length < MIN_URL_PASSWORD_INPUT_LENGTH || '=' !in input) input else URL_PASSWORD_REGEX.replace(input) { match ->
            val group = match.value
            val eqIndex = group.indexOf('=')
            if (eqIndex >= 0) {
                "${group.substring(0, eqIndex + 1)}***"
            } else {
                group
            }
        }
    }

    // --- 正则模式 ---

    /** 中国大陆手机号：1 开头，第二位 3-9，共 11 位。 */
    private const val PHONE_PATTERN = """(?<!\d)1[3-9]\d{9}(?!\d)"""

    /** 18 位身份证号：1-9 开头，6 位地区码 + 8 位生日 + 3 位序号 + 1 位校验。 */
    private const val ID_CARD_PATTERN = """(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)"""

    /**
     * URL 敏感参数名模式：token、session、api_key、secret、access_token、auth、credential，
     * 以及带限定前缀的复合密钥名（secret_key、private_key、access_key、appkey、sign_key、
     * encryption_key、client_key）。裸 `key=` 及其非密钥后缀（monkey/hotkey 等）不匹配。
     */
    private const val URL_TOKEN_PATTERN =
        """(?i)(?:token|session(?:[_-]?id)?|api[_-]?key|secret|access[_-]?token|auth|credential|(?:secret|private|access|app|sign|encryption|client)[_-]?key)=[^&\s#]+"""

    /** URL 密码参数名模式。 */
    private const val URL_PASSWORD_PATTERN = """(?i)(?:password|passwd|pwd)=[^&\s#]+"""

    /** Precompiled phone-number regex avoiding per-event pattern compilation. */
    private val PHONE_REGEX = Regex(PHONE_PATTERN)
    /** Precompiled 18-digit ID-card regex avoiding per-event pattern compilation. */
    private val ID_CARD_REGEX = Regex(ID_CARD_PATTERN)
    /** Precompiled URL token query-parameter regex. */
    private val URL_TOKEN_REGEX = Regex(URL_TOKEN_PATTERN)
    /** Precompiled URL password query-parameter regex. */
    private val URL_PASSWORD_REGEX = Regex(URL_PASSWORD_PATTERN)
}
