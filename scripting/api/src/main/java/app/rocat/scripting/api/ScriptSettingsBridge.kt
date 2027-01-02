package app.rocat.scripting.api

/**
 * Native bridge exposing a script's per-script settings (Tahap 35) to the engine as the
 * global `RoCat.settings` object plus history/temp helpers. The host app implements it
 * (typically on top of its persistence layer); a default no-op keeps plain executions
 * and unit-test recorders valid.
 *
 * Every method is safe to call from any thread. Values travel as strings:
 * booleans use `"true"`/`"false"`, numbers their decimal representation.
 */
interface ScriptSettingsBridge {

    /**
     * Current effective values for every setting the script can read. Keys that the
     * script declares but the user never customized must be returned with their
     * declared default; the app may also include implicit (un-declared) defaults so
     * `RoCat.settings.*` never returns `undefined` for well-known keys.
     */
    fun snapshot(): Map<String, String> = emptyMap()

    /**
     * The canonical `@settings` type (`boolean`/`number`/`string`/...) per key, used by
     * the engine to coerce the string snapshot into typed JS values. Keys not present
     * fall back to string coercion.
     */
    fun types(): Map<String, String> = emptyMap()

    /** Persists a single setting value (validated/coerced by the host). */
    fun setValue(key: String, value: String) = Unit

    /** Stores a temporary (per-session) value under [key]. */
    fun setTemp(key: String, value: String) = Unit

    /** Reads a temporary (per-session) value, or `null` when absent. */
    fun getTemp(key: String): String? = null

    /** Appends [value] to the script's input history bucket named [key]. */
    fun saveHistory(key: String, value: String) = Unit

    /** Returns the most recently used values (newest first) for history bucket [key]. */
    fun history(key: String, limit: Int): List<String> = emptyList()

    /** Clears the script's input history bucket named [key]. */
    fun clearHistory(key: String) = Unit

    /** Asks the host to navigate to this script's settings page. */
    fun openSettings() = Unit

    /** Persistent arbitrary key/value storage isolated to this script. */
    fun storageSet(key: String, value: String) = Unit
    fun storageGet(key: String): String? = null
    fun storageRemove(key: String) = Unit
    fun storageClear() = Unit

    /**
     * Persistent key/value storage isolated to this script, encrypted at rest
     * by the host (Android Keystore AES-GCM in the app) for credentials and
     * session tokens. Same synchronous shape as [storageSet] & friends;
     * [secureGet] returns `null` when the key is absent or the stored value
     * fails authentication (tampered / key gone) — it never throws.
     */
    fun secureSet(key: String, value: String) = Unit
    fun secureGet(key: String): String? = null
    fun secureRemove(key: String) = Unit
    fun secureClear() = Unit

    /**
     * Records a structured diagnostic event (JSON string) to the host error
     * log (Android/data/.../files/logs). The host redacts before writing;
     * scripts must still never include cookie/token/password/OTP values.
     */
    fun diagnostic(tag: String, json: String) {
        app.rocat.core.common.log.AppLog.i(tag.ifBlank { "Script" }, json.take(4096))
    }
}
