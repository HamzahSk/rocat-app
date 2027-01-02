package app.rocat.core.common.log

/**
 * Pure, dependency-free redaction applied to EVERY line before [AppLog]
 * writes it to disk (and to crash reports). Error logs live in
 * `Android/data/<package>/files/logs/` where the user (or anyone they share
 * the file with for support) can read them, so secrets must never land
 * there even when an exception message or a script error embeds them.
 *
 * Redacted: Cookie/Set-Cookie values, session_id / XSRF / CSRF values,
 * Authorization (Bearer/Basic), any `*token*` / `*password*` / `*secret*` /
 * `otp` / `code` field, JWT-shaped strings, URL userinfo passwords, and
 * email addresses (domain kept, local part dropped, so provider problems
 * stay diagnosable without naming the account).
 *
 * This is a safety net, not a license to log secrets: callers must still
 * never pass secureStorage contents, passwords, OTPs or cookie values to
 * the logger in the first place.
 */
object LogRedactor {

    const val REDACTED = "[REDACTED]"

    // Whole Cookie/Set-Cookie header (or map entry): the value runs to the
    // end of the line / closing brace and contains `name=value; name=value`
    // pairs, so consume all of it rather than just the first pair.
    private val cookieHeader = Regex(
        """(?i)(?<![\w-])((?:set-)?cookie\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\r\n}]+)""",
    )

    // Authorization header value, whatever scheme it uses.
    private val authorizationHeader = Regex(
        """(?i)(?<![\w-])(authorization\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\r\n,}]+)""",
    )

    // Bare bearer/basic credentials outside a header.
    private val bearerToken = Regex(
        """(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{4,}""",
    )

    // key=value / key: value / "key": "value" for sensitive keys. The key
    // may carry prefixes/suffixes (access_token, XSRF-TOKEN, csrfToken,
    // otpCode, verification_code, session_id, api_key, ...). `code` and
    // `pwd` only match as a whole key or after a separator so words like
    // `encode=` or `statusCode=`... note statusCode DOES match via the
    // `code` suffix; that only hides a number, which is the safe side.
    private val sensitiveKeyValue = Regex(
        """(?i)(?<![\w-])(["']?[\w-]*?(?:token|csrf|xsrf|password|passwd|secret|otp|session(?:[_-]?id)?|sessid|cookie|api[_-]?key|authorization|cf[_-]?clearance|__cf_bm|code|pwd)["']?\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;&}\]\)]+)""",
    )

    // Space-separated forms: `password hunter2`, `otp 123456`.
    private val sensitiveSpaceValue = Regex(
        """(?i)(?<![\w-])(password|passwd|pwd)(\s+)(\S+)""",
    )
    private val otpSpaceValue = Regex(
        """(?i)(?<![\w-])(otp|code)(\s+)(\d{4,8})(?!\d)""",
    )

    // JWT-shaped strings (header.payload.signature, base64url).
    private val jwt = Regex(
        """\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\b""",
    )

    // https://user:password@host
    private val urlUserinfo = Regex(
        """(?i)(://[^/\s:@]+:)([^/\s@]+)(@)""",
    )

    private val email = Regex(
        """[A-Za-z0-9._%+-]+@([A-Za-z0-9.-]+\.[A-Za-z]{2,})""",
    )

    /** True when a diagnostic field name itself marks the value as secret. */
    fun isSensitiveKey(key: String): Boolean {
        val k = key.trim().lowercase()
        if (k == "code" || k == "pwd" || k.endsWith("code")) return true
        return listOf(
            "token", "csrf", "xsrf", "password", "passwd", "secret", "otp",
            "session", "api_key", "api-key", "apikey", "authorization",
            "cookie", "cf_clearance", "__cf_bm",
        ).any { it in k }
    }

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = cookieHeader.replace(out) { it.groupValues[1] + REDACTED }
        out = authorizationHeader.replace(out) { it.groupValues[1] + REDACTED }
        out = bearerToken.replace(out) { it.groupValues[1] + " " + REDACTED }
        out = sensitiveKeyValue.replace(out) { it.groupValues[1] + REDACTED }
        out = sensitiveSpaceValue.replace(out) {
            it.groupValues[1] + it.groupValues[2] + REDACTED
        }
        out = otpSpaceValue.replace(out) {
            it.groupValues[1] + it.groupValues[2] + REDACTED
        }
        out = jwt.replace(out, REDACTED)
        out = urlUserinfo.replace(out) {
            it.groupValues[1] + REDACTED + it.groupValues[3]
        }
        out = email.replace(out) { "***@" + it.groupValues[1] }
        return out
    }
}
