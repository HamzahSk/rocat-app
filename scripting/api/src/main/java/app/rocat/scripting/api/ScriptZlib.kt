package app.rocat.scripting.api

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Synchronous compression bridge behind `RoCat.zlib` and the `zlib` shim
 * (`zstdCompressSync` / `zstdDecompressSync` / `inflateSync` /
 * `deflateSync`, Node semantics):
 *
 * - `deflate`/`inflate` use the zlib wrapper format (RFC 1950), exactly
 *   like Node's `deflateSync`/`inflateSync` — not raw DEFLATE, not gzip.
 * - `zstdCompress`/`zstdDecompress` use zstd frames via zstd-jni (the AAR
 *   variant on Android, the plain jar in JVM unit tests).
 *
 * Payloads cross the scripting boundary as base64 strings. Output is capped
 * (default [DEFAULT_MAX_OUTPUT_BYTES], hard cap [MAX_OUTPUT_BYTES]) so a
 * zip-bomb cannot exhaust the script memory budget; exceeding the cap, a
 * corrupt/truncated stream, or invalid base64 throws
 * [IllegalArgumentException] with a message naming the operation — the
 * engines surface it to JS as a catchable `Error`.
 */
object ScriptZlib {

    const val DEFAULT_MAX_OUTPUT_BYTES: Int = 16 * 1024 * 1024
    const val MAX_OUTPUT_BYTES: Int = 64 * 1024 * 1024
    const val MAX_INPUT_BYTES: Int = 32 * 1024 * 1024

    fun zstdCompressBase64(dataBase64: String, maxOutputLength: Int = 0): String =
        encode(zstdCompress(decode(dataBase64, "zstdCompress"), effectiveMax(maxOutputLength, "zstdCompress")))

    fun zstdDecompressBase64(dataBase64: String, maxOutputLength: Int = 0): String =
        encode(zstdDecompress(decode(dataBase64, "zstdDecompress"), effectiveMax(maxOutputLength, "zstdDecompress")))

    fun deflateBase64(dataBase64: String, maxOutputLength: Int = 0): String =
        encode(deflate(decode(dataBase64, "deflate"), effectiveMax(maxOutputLength, "deflate")))

    fun inflateBase64(dataBase64: String, maxOutputLength: Int = 0): String =
        encode(inflate(decode(dataBase64, "inflate"), effectiveMax(maxOutputLength, "inflate")))

    fun zstdCompress(input: ByteArray, maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES): ByteArray {
        checkInput(input, "zstdCompress")
        val compressed = try {
            Zstd.compress(input)
        } catch (e: LinkageError) {
            throw nativeUnavailable("zstdCompress", e)
        } catch (e: RuntimeException) {
            throw IllegalArgumentException(
                "zstdCompress failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
        checkOutput(compressed.size, maxOutputBytes, "zstdCompress")
        return compressed
    }

    fun zstdDecompress(input: ByteArray, maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES): ByteArray {
        checkInput(input, "zstdDecompress")
        if (input.isEmpty()) {
            throw IllegalArgumentException("zstdDecompress failed: input is empty (not a zstd frame)")
        }
        return try {
            ZstdInputStream(ByteArrayInputStream(input)).use { stream ->
                readCapped(stream, maxOutputBytes, "zstdDecompress")
            }
        } catch (e: LinkageError) {
            throw nativeUnavailable("zstdDecompress", e)
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: IOException) {
            throw IllegalArgumentException(
                "zstdDecompress failed: corrupt or truncated zstd data " +
                    "(${e.message ?: e.javaClass.simpleName})",
                e,
            )
        } catch (e: RuntimeException) {
            throw IllegalArgumentException(
                "zstdDecompress failed: corrupt or truncated zstd data " +
                    "(${e.message ?: e.javaClass.simpleName})",
                e,
            )
        }
    }

    fun deflate(input: ByteArray, maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES): ByteArray {
        checkInput(input, "deflate")
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ false)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count == 0 && !deflater.finished()) {
                    throw IllegalArgumentException("deflate failed: compressor made no progress")
                }
                out.write(buffer, 0, count)
                checkOutput(out.size(), maxOutputBytes, "deflate")
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun inflate(input: ByteArray, maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES): ByteArray {
        checkInput(input, "inflate")
        if (input.isEmpty()) {
            throw IllegalArgumentException("inflate failed: input is empty (not zlib data)")
        }
        val inflater = Inflater(/* nowrap = */ false)
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val count = try {
                    inflater.inflate(buffer)
                } catch (e: DataFormatException) {
                    throw IllegalArgumentException(
                        "inflate failed: corrupt zlib data (${e.message ?: "bad format"})",
                        e,
                    )
                }
                if (count == 0 && inflater.finished()) {
                    // Empty payload: the stream ends without producing bytes.
                    break
                }
                if (count == 0) {
                    // No progress: either truncated input or a dictionary is
                    // required (Node inflateSync rejects both as well).
                    throw IllegalArgumentException(
                        when {
                            inflater.needsDictionary() ->
                                "inflate failed: zlib stream requires a preset dictionary"
                            inflater.needsInput() ->
                                "inflate failed: truncated zlib data"
                            else -> "inflate failed: corrupt zlib data"
                        },
                    )
                }
                out.write(buffer, 0, count)
                checkOutput(out.size(), maxOutputBytes, "inflate")
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun readCapped(
        stream: ZstdInputStream,
        maxOutputBytes: Int,
        operation: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            out.write(buffer, 0, count)
            checkOutput(out.size(), maxOutputBytes, operation)
        }
        return out.toByteArray()
    }

    /** `maxOutputLength` <= 0 means the default; anything above the hard cap is clamped. */
    private fun effectiveMax(maxOutputLength: Int, operation: String): Int = when {
        maxOutputLength == 0 -> DEFAULT_MAX_OUTPUT_BYTES
        maxOutputLength < 0 -> throw IllegalArgumentException(
            "$operation: maxOutputLength must be a positive number of bytes",
        )
        else -> maxOutputLength.coerceAtMost(MAX_OUTPUT_BYTES)
    }

    private fun checkInput(input: ByteArray, operation: String) {
        if (input.size > MAX_INPUT_BYTES) {
            throw IllegalArgumentException(
                "$operation: input of ${input.size} bytes exceeds the " +
                    "$MAX_INPUT_BYTES byte limit",
            )
        }
    }

    private fun checkOutput(size: Int, maxOutputBytes: Int, operation: String) {
        if (size > maxOutputBytes) {
            throw IllegalArgumentException(
                "$operation: output exceeds maxOutputLength of $maxOutputBytes bytes",
            )
        }
    }

    private fun nativeUnavailable(operation: String, cause: LinkageError): IllegalStateException =
        IllegalStateException(
            "$operation unavailable: zstd native library could not be loaded " +
                "(${cause.message ?: cause.javaClass.simpleName})",
            cause,
        )

    private fun decode(value: String, operation: String): ByteArray =
        try {
            if (value.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$operation: invalid base64 data", e)
        }

    private fun encode(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)
}
