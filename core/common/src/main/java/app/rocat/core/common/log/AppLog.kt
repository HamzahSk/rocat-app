package app.rocat.core.common.log

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App-wide error/diagnostic log persisted to
 * `getExternalFilesDir(null)/logs/rocat-error.log`, i.e.
 * `Android/data/<packageName>/files/logs/rocat-error.log`
 * (`app.rocat` release, `app.rocat.debug` debug, `app.rocat.preview`
 * preview — always derived from the real package name, never hardcoded).
 * App-specific external storage needs no runtime permission, and the user
 * can open/copy the file from a file manager or from Settings.
 *
 * Rotation: 512 KiB per file, one backup (`rocat-error.1.log`).
 * Every entry is passed through [LogRedactor] before it touches disk.
 * Logging never throws and never blocks the caller on failure: before
 * [init] (or if external storage is unavailable) entries go to logcat only.
 *
 * Public API for other features (e.g. a tempmail/provider `onDiagnostic`
 * callback):
 * ```
 * AppLog.e(tag, message, throwable?)   // error, optional stack trace
 * AppLog.w(tag, message, throwable?)   // warning
 * AppLog.i(tag, message)               // info (cancel, lifecycle)
 * AppLog.diagnostic(tag, fields)       // structured key=value diagnostics;
 *                                      // sensitive keys are redacted whole
 * AppLog.logFilePath()                 // absolute path or null pre-init
 * AppLog.readTail()                    // last 64 KiB for the Settings viewer
 * AppLog.clear()                       // delete current + backup
 * ```
 * Never pass secureStorage contents, passwords, OTPs or cookie values in
 * [message]/[fields]; redaction is only a safety net.
 */
object AppLog {

    const val LOG_DIR_NAME = "logs"
    private const val MAX_ENTRY_CHARS = 32 * 1024

    @Volatile
    private var writer: RotatingLogFile? = null

    @Volatile
    private var packageName: String? = null

    /**
     * Idempotent; call once from `Application.onCreate` before anything
     * that might log. Falls back to internal `filesDir/logs` only when
     * external files dir is unavailable (rare), so a log still exists.
     */
    fun init(context: Context) {
        try {
            val appContext = context.applicationContext
            packageName = appContext.packageName
            val base = appContext.getExternalFilesDir(null) ?: appContext.filesDir
            val dir = File(base, LOG_DIR_NAME)
            writer = RotatingLogFile(dir)
            val version = runCatching {
                val info = appContext.packageManager
                    .getPackageInfo(appContext.packageName, 0)
                @Suppress("DEPRECATION")
                "${info.versionName} (${info.versionCode})"
            }.getOrDefault("?")
            i(
                "AppLog",
                "init package=${appContext.packageName} version=$version " +
                    "path=${logFilePath()}",
            )
        } catch (failure: Throwable) {
            // Logging must never crash startup.
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) =
        write("E", tag, message, throwable)

    fun w(tag: String, message: String, throwable: Throwable? = null) =
        write("W", tag, message, throwable)

    fun i(tag: String, message: String) = write("I", tag, message, null)

    /**
     * Structured diagnostic line, e.g. from a provider/tempmail callback:
     * `AppLog.diagnostic("TempMail", mapOf("host" to host, "status" to 0))`
     * writes `... DIAG/TempMail: host=... status=0`. Values of sensitive
     * keys (token/otp/password/cookie/...) are replaced wholesale, and the
     * whole line still goes through [LogRedactor].
     */
    fun diagnostic(tag: String, fields: Map<String, Any?>) {
        val body = fields.entries.joinToString(" ") { (key, value) ->
            val rendered = when {
                value == null -> "null"
                LogRedactor.isSensitiveKey(key) -> LogRedactor.REDACTED
                else -> value.toString().replace('\n', ' ').replace('\r', ' ')
            }
            "$key=$rendered"
        }
        write("DIAG", tag, body, null)
    }

    /** Absolute path of the current log file, or null before [init]. */
    fun logFilePath(): String? = writer?.file?.absolutePath

    /** Package name seen at [init] (app.rocat / .debug / .preview). */
    fun packageName(): String? = packageName

    fun sizeBytes(): Long = writer?.sizeBytes() ?: 0L

    /** Last [maxBytes] of backup+current, for the Settings log viewer. */
    fun readTail(maxBytes: Int = RotatingLogFile.DEFAULT_TAIL_BYTES): String =
        writer?.readTail(maxBytes) ?: ""

    /** Deletes current + backup log files. */
    fun clear(): Boolean = writer?.clear() ?: false

    private fun write(level: String, tag: String, message: String, throwable: Throwable?) {
        try {
            val safeTag = tag.ifBlank { "AppLog" }.take(64)
            val body = buildString {
                append(message)
                if (throwable != null) {
                    append('\n')
                    append(throwable.stackTraceToString())
                }
            }
            val entry = "${timestamp()} $level/$safeTag: " +
                LogRedactor.redact(body).take(MAX_ENTRY_CHARS)
            writer?.append(entry)
            // Mirror to logcat for `adb logcat`/chrome inspect sessions.
            when (level) {
                "E" -> Log.e(safeTag, LogRedactor.redact(message), throwable)
                "W" -> Log.w(safeTag, LogRedactor.redact(message), throwable)
                else -> Log.i(safeTag, LogRedactor.redact(message))
            }
        } catch (failure: Throwable) {
            // Never let logging crash the caller (incl. the crash handler
            // and JVM unit tests where android.util.Log is a stub).
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
}
