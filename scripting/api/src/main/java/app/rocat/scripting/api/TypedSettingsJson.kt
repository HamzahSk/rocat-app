package app.rocat.scripting.api

/**
 * Serialises [ScriptSettingsBridge.snapshot] to a JS-value JSON object, coercing
 * each value to a boolean/number/string according to the bridge's declared types.
 * Scripts read `RoCat.settings.<key>` with the correct JS type (e.g. `=== true`,
 * numeric comparisons) instead of raw strings.
 */
fun typedSettingsJson(bridge: ScriptSettingsBridge): String {
    val types = bridge.types()
    val values = bridge.snapshot()
    val sb = StringBuilder("{")
    var first = true
    for ((key, raw) in values) {
        if (!first) sb.append(',')
        first = false
        sb.append('"').append(escapeJsonString(key)).append("\":")
        sb.append(coerceToJsonValue(raw, types[key]))
    }
    sb.append('}')
    return sb.toString()
}

private fun coerceToJsonValue(raw: String, type: String?): String {
    if (type == null) return quoted(raw)
    return when (type.lowercase()) {
        "boolean" -> if (raw.trim().equals("true", ignoreCase = true) || raw.trim() == "1") "true" else "false"
        "number" -> raw.trim().toDoubleOrNull()?.let {
            if (it.isFinite()) { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() } else "0"
        } ?: "0"
        else -> quoted(raw)
    }
}

private fun quoted(value: String): String = "\"" + escapeJsonString(value) + "\""

private fun escapeJsonString(value: String): String = buildString {
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}

