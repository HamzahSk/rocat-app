package app.rocat.scripting.api

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class ScriptZlibTest {

    private val sample: ByteArray =
        ("RoCat zlib roundtrip — zstd + inflate/deflate. ".repeat(200))
            .toByteArray(Charsets.UTF_8)
    private val binary: ByteArray = Random(42).nextBytes(4096)

    @Test
    fun `zstd roundtrip`() {
        for (data in listOf(ByteArray(0), "hello".toByteArray(), sample, binary)) {
            val compressed = ScriptZlib.zstdCompress(data)
            assertArrayEquals(data, ScriptZlib.zstdDecompress(compressed))
        }
        // zstd frame magic (little-endian 0xFD2FB528).
        val compressed = ScriptZlib.zstdCompress(sample)
        assertArrayEquals(
            byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()),
            compressed.copyOfRange(0, 4),
        )
        assertTrue(compressed.size < sample.size)
    }

    @Test
    fun `deflate inflate roundtrip uses zlib wrapper format`() {
        for (data in listOf(ByteArray(0), "hello".toByteArray(), sample, binary)) {
            val compressed = ScriptZlib.deflate(data)
            assertArrayEquals(data, ScriptZlib.inflate(compressed))
        }
        // RFC 1950 header: CMF 0x78 for a 32K window, like Node deflateSync.
        assertEquals(0x78, ScriptZlib.deflate(sample)[0].toInt() and 0xFF)
    }

    @Test
    fun `base64 variants roundtrip`() {
        val encoded = Base64.getEncoder().encodeToString(sample)
        assertEquals(
            encoded,
            ScriptZlib.zstdDecompressBase64(ScriptZlib.zstdCompressBase64(encoded)),
        )
        assertEquals(
            encoded,
            ScriptZlib.inflateBase64(ScriptZlib.deflateBase64(encoded)),
        )
        assertEquals("", ScriptZlib.zstdDecompressBase64(ScriptZlib.zstdCompressBase64("")))
    }

    @Test
    fun `corrupt data throws a clear error`() {
        val garbage = "this is not compressed data at all".toByteArray()
        val zstdError = assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.zstdDecompress(garbage)
        }
        assertTrue(zstdError.message.orEmpty().contains("zstdDecompress"))
        val inflateError = assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.inflate(garbage)
        }
        assertTrue(inflateError.message.orEmpty().contains("inflate"))

        // Truncated streams are rejected, not silently partial.
        val truncatedZstd = ScriptZlib.zstdCompress(sample).copyOf(10)
        assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.zstdDecompress(truncatedZstd)
        }
        val truncatedZlib = ScriptZlib.deflate(sample).copyOf(10)
        val truncatedError = assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.inflate(truncatedZlib)
        }
        assertTrue(truncatedError.message.orEmpty().contains("inflate"))

        assertThrows(IllegalArgumentException::class.java) { ScriptZlib.inflate(ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.zstdDecompress(ByteArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.inflateBase64("!!!not-base64!!!")
        }
    }

    @Test
    fun `maxOutputLength is enforced`() {
        val zstdCompressed = ScriptZlib.zstdCompress(sample)
        val zstdError = assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.zstdDecompress(zstdCompressed, maxOutputBytes = 64)
        }
        assertTrue(zstdError.message.orEmpty().contains("maxOutputLength"))

        val deflated = ScriptZlib.deflate(sample)
        val inflateError = assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.inflate(deflated, maxOutputBytes = 64)
        }
        assertTrue(inflateError.message.orEmpty().contains("maxOutputLength"))

        // The base64 entry points accept the same option (zlib shim path).
        val encoded = Base64.getEncoder().encodeToString(zstdCompressed)
        assertThrows(IllegalArgumentException::class.java) {
            ScriptZlib.zstdDecompressBase64(encoded, maxOutputLength = 64)
        }
        // A generous cap still roundtrips.
        assertArrayEquals(
            sample,
            ScriptZlib.zstdDecompress(zstdCompressed, maxOutputBytes = sample.size),
        )
    }
}
