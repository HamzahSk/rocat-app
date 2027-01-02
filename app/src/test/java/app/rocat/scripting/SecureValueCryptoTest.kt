package app.rocat.scripting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * JVM tests for the `RoCat.secureStorage` crypto format. The Android
 * Keystore provider cannot run here, so these use a plain generated AES
 * key through the same [SecureKeyProvider] seam the app uses.
 */
class SecureValueCryptoTest {

    private val key = generateAesKey()
    private val crypto = AesGcmSecureValueCrypto(SecureKeyProvider { key })

    @Test
    fun `roundtrip preserves value including unicode and empty`() {
        val aad = "script-a\ntoken"
        assertEquals("s3cret-value", crypto.decrypt(crypto.encrypt("s3cret-value", aad), aad))
        assertEquals("héllo 🔐", crypto.decrypt(crypto.encrypt("héllo 🔐", aad), aad))
        assertEquals("", crypto.decrypt(crypto.encrypt("", aad), aad))
    }

    @Test
    fun `stored format is v1 iv ciphertext and never contains plaintext`() {
        val stored = crypto.encrypt("my-password-123", "script-a\npassword")
        val parts = stored.split(":")
        assertEquals(3, parts.size)
        assertEquals("v1", parts[0])
        assertEquals(12, Base64.getDecoder().decode(parts[1]).size)
        assertTrue(Base64.getDecoder().decode(parts[2]).isNotEmpty())
        assertFalse(stored.contains("my-password-123"))
    }

    @Test
    fun `every encryption uses a fresh iv`() {
        val aad = "script-a\ntoken"
        val first = crypto.encrypt("same", aad)
        val second = crypto.encrypt("same", aad)
        assertNotEquals(first, second)
        assertEquals("same", crypto.decrypt(first, aad))
        assertEquals("same", crypto.decrypt(second, aad))
    }

    @Test
    fun `tampered ciphertext or iv decrypts to null`() {
        val aad = "script-a\ntoken"
        val stored = crypto.encrypt("s3cret", aad)
        val parts = stored.split(":").toMutableList()

        val cipherBytes = Base64.getDecoder().decode(parts[2])
        cipherBytes[0] = (cipherBytes[0].toInt() xor 1).toByte()
        val tamperedCipher = listOf(parts[0], parts[1], Base64.getEncoder().encodeToString(cipherBytes))
            .joinToString(":")
        assertNull(crypto.decrypt(tamperedCipher, aad))

        val ivBytes = Base64.getDecoder().decode(parts[1])
        ivBytes[0] = (ivBytes[0].toInt() xor 1).toByte()
        val tamperedIv = listOf(parts[0], Base64.getEncoder().encodeToString(ivBytes), parts[2])
            .joinToString(":")
        assertNull(crypto.decrypt(tamperedIv, aad))
    }

    @Test
    fun `different key or aad decrypts to null`() {
        val stored = crypto.encrypt("s3cret", "script-a\ntoken")
        val otherKeyCrypto = AesGcmSecureValueCrypto(SecureKeyProvider { generateAesKey() })
        assertNull(otherKeyCrypto.decrypt(stored, "script-a\ntoken"))
        // AAD binding: transplanting the row to another script/key fails.
        assertNull(crypto.decrypt(stored, "script-b\ntoken"))
        assertNull(crypto.decrypt(stored, "script-a\nother"))
    }

    @Test
    fun `malformed stored values decrypt to null instead of throwing`() {
        val aad = "script-a\ntoken"
        assertNull(crypto.decrypt("", aad))
        assertNull(crypto.decrypt("plaintext", aad))
        assertNull(crypto.decrypt("v2:AAAA:AAAA", aad))
        assertNull(crypto.decrypt("v1:not-base64!:also-not!", aad))
        assertNull(crypto.decrypt("v1::", aad))
    }
}
