package app.rocat.core.common.log

import java.io.File
import java.io.RandomAccessFile

/**
 * Pure-JVM rotating append-only log file: `<dir>/rocat-error.log` plus one
 * rotated backup `rocat-error.1.log`. When appending would push the current
 * file past [maxBytes] (512 KiB by default) the current file becomes the
 * backup (replacing the previous backup) and a fresh file starts, so the
 * pair never grows beyond roughly 2 x [maxBytes].
 *
 * All operations are synchronized and never throw: a log write failure
 * (full disk, removed external storage, ...) must not crash the app, it
 * just drops the entry and returns false.
 */
class RotatingLogFile(
    private val dir: File,
    private val baseName: String = DEFAULT_BASE_NAME,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    val file: File get() = File(dir, baseName)
    val backupFile: File get() = File(dir, backupName(baseName))

    /** Appends one entry (a trailing newline is added when missing). */
    @Synchronized
    fun append(entry: String): Boolean {
        return try {
            if (!dir.exists()) dir.mkdirs()
            val bytes = (if (entry.endsWith("\n")) entry else entry + "\n")
                .toByteArray(Charsets.UTF_8)
            val current = file
            if (current.exists() && current.length() > 0 &&
                current.length() + bytes.size > maxBytes
            ) {
                rotate(current)
            }
            current.appendBytes(bytes)
            true
        } catch (failure: Throwable) {
            false
        }
    }

    private fun rotate(current: File) {
        val backup = backupFile
        if (backup.exists()) backup.delete()
        if (!current.renameTo(backup)) {
            // Rename can fail across filesystems; fall back to copy+truncate
            // so rotation still bounds the size.
            runCatching {
                current.copyTo(backup, overwrite = true)
                current.writeBytes(ByteArray(0))
            }
        }
    }

    /**
     * Last [maxTailBytes] bytes across backup + current file (oldest
     * first), decoded as UTF-8. A partial first line is dropped so the
     * viewer never starts mid-entry... unless it is the only line.
     */
    @Synchronized
    fun readTail(maxTailBytes: Int = DEFAULT_TAIL_BYTES): String {
        return try {
            val parts = listOf(backupFile, file).filter { it.exists() && it.length() > 0 }
            if (parts.isEmpty()) return ""
            val total = parts.sumOf { it.length() }
            var skip = (total - maxTailBytes).coerceAtLeast(0)
            val out = StringBuilder()
            for (part in parts) {
                val length = part.length()
                if (skip >= length) {
                    skip -= length
                    continue
                }
                RandomAccessFile(part, "r").use { raf ->
                    raf.seek(skip)
                    val buffer = ByteArray((length - skip).toInt())
                    raf.readFully(buffer)
                    out.append(String(buffer, Charsets.UTF_8))
                }
                skip = 0
            }
            var text = out.toString()
            if (total > maxTailBytes) {
                val firstNewline = text.indexOf('\n')
                if (firstNewline in 0 until text.length - 1) {
                    text = text.substring(firstNewline + 1)
                }
            }
            text
        } catch (failure: Throwable) {
            ""
        }
    }

    /** Deletes current + backup. Returns true when nothing remains. */
    @Synchronized
    fun clear(): Boolean {
        return try {
            (!file.exists() || file.delete()) &&
                (!backupFile.exists() || backupFile.delete())
        } catch (failure: Throwable) {
            false
        }
    }

    /** Combined size of current + backup, 0 when neither exists. */
    @Synchronized
    fun sizeBytes(): Long = try {
        (if (file.exists()) file.length() else 0L) +
            (if (backupFile.exists()) backupFile.length() else 0L)
    } catch (failure: Throwable) {
        0L
    }

    companion object {
        const val DEFAULT_BASE_NAME = "rocat-error.log"
        const val DEFAULT_MAX_BYTES: Long = 512L * 1024L
        const val DEFAULT_TAIL_BYTES: Int = 64 * 1024

        /** `rocat-error.log` -> `rocat-error.1.log`. */
        fun backupName(baseName: String): String {
            val dot = baseName.lastIndexOf('.')
            return if (dot > 0) {
                baseName.substring(0, dot) + ".1" + baseName.substring(dot)
            } else {
                "$baseName.1"
            }
        }
    }
}
