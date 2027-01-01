package app.rocat.scripting

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * [SecureKeyProvider] backed by the Android Keystore: one AES-256-GCM key
 * per app under [KEY_ALIAS], created on first use and never leaving the
 * Keystore (on devices with a TEE/StrongBox it is hardware-bound). All
 * scripts share this app key; per-script isolation comes from the storage
 * rows being keyed by script id plus the AAD binding in
 * [AesGcmSecureValueCrypto] — a script can only reach its own rows through
 * its bridge.
 *
 * Randomized encryption stays required (the platform default), so callers
 * cannot pin an IV; [AesGcmSecureValueCrypto.encrypt] lets the cipher pick
 * a fresh IV per value.
 */
class AndroidKeystoreSecureKeyProvider(
    private val alias: String = KEY_ALIAS,
) : SecureKeyProvider {

    @Volatile
    private var cached: SecretKey? = null

    @Synchronized
    override fun key(): SecretKey {
        cached?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
        val key = existing ?: generateKey()
        cached = key
        return key
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "rocat_secure_storage_v1"
    }
}
