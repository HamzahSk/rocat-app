package app.rocat.scripting

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Supplies the AES key for [AesGcmSecureValueCrypto]. The app implementation
 * is backed by the Android Keystore ([AndroidKeystoreSecureKeyProvider]);
 * JVM unit tests supply a plain generated AES key, so the crypto format is
 * testable without Android.
 */
fun interface SecureKeyProvider {
    /** The (possibly lazily created) AES key. May throw when unavailable. */
    fun key(): SecretKey
}

/**
 * AES-GCM encryption for `RoCat.secureStorage` values.
 *
 * Stored format (single string, safe for the Room settings table):
 *
 *     v1:<base64 IV>:<base64 ciphertext+128-bit GCM tag>
 *
 * The IV is generated fresh by the cipher for every value (12 bytes for
 * GCM) — with an Android Keystore key created with randomized encryption
 * required, the caller must not supply the IV, so [encrypt] reads it back
 * from the initialized cipher. [associatedData] (script id + key name,
 * supplied by the caller) is authenticated but not stored, which binds a
 * ciphertext to its script/key: transplanting a row to another script or
 * key fails authentication.
 *
 * [decrypt] returns `null` on ANY failure — malformed format, wrong key,
 * tampered bytes — and never throws, so a corrupted row reads as "absent"
 * instead of crashing the script. Plaintext is never logged here.
 */
class AesGcmSecureValueCrypto(
    private val keyProvider: SecureKeyProvider,
) {

    /** Encrypts [plaintext]; throws only when the key/cipher is unavailable. */
    fun encrypt(plaintext: String, associatedData: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // No IV supplied: the provider generates a fresh random one. This is
        // required for Android Keystore keys with randomized encryption.
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.key())
        cipher.updateAAD(associatedData.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv ?: error("Cipher produced no IV")
        val encoder = Base64.getEncoder()
        return VERSION + ":" + encoder.encodeToString(iv) + ":" + encoder.encodeToString(ciphertext)
    }

    /** Decrypts a value written by [encrypt], or `null` when it does not authenticate. */
    fun decrypt(stored: String, associatedData: String): String? = try {
        val parts = stored.split(":")
        if (parts.size != 3 || parts[0] != VERSION) {
            null
        } else {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(parts[1])
            val ciphertext = decoder.decode(parts[2])
            if (iv.isEmpty() || ciphertext.isEmpty()) {
                null
            } else {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    keyProvider.key(),
                    GCMParameterSpec(GCM_TAG_BITS, iv),
                )
                cipher.updateAAD(associatedData.toByteArray(Charsets.UTF_8))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }
        }
    } catch (_: Throwable) {
        // Tamper / wrong key / malformed Base64 / keystore gone: absent, not a crash.
        null
    }

    private companion object {
        const val VERSION = "v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

/** Generates a fresh AES key; used by JVM tests (the app uses the Keystore). */
internal fun generateAesKey(bits: Int = 256): SecretKey =
    javax.crypto.KeyGenerator.getInstance("AES").apply {
        init(bits, SecureRandom())
    }.generateKey()
