package dev.forgesworn.skative.identity

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Somewhere to keep a handful of small strings. Exists only so [IdentityStore]
 * is a plain JVM class that the unit tests can drive without Robolectric;
 * on the device it is SharedPreferences and nothing more.
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

/** SharedPreferences, committed synchronously: losing the identity to a crash is not recoverable. */
class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {

    constructor(context: Context, name: String = "skative_identity") :
        this(context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE))

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val committed = prefs.edit()
            .apply { if (value == null) remove(key) else putString(key, value) }
            .commit()
        // `commit` returning false means the XML never reached the disk. The
        // caller has to know: an identity that was handed out but not written
        // down is the orphaning bug in slow motion.
        check(committed) { "could not commit \"$key\" to the identity preferences" }
    }
}

/**
 * Encryption at rest for the one secret Skative holds: the local identity's
 * secret key (decisions v0.2 section 5).
 *
 * An interface rather than a concrete class because the AndroidKeyStore does
 * not exist on the JVM, and because a future Signet-only build might not need
 * a local key at all.
 */
interface KeyVault {
    /** Encrypts [plaintext] into a self-describing blob. */
    fun wrap(plaintext: ByteArray): ByteArray

    /** Reverses [wrap]. Throws if the blob has been tampered with or the key is gone. */
    fun unwrap(blob: ByteArray): ByteArray
}

/**
 * AES-256-GCM under a key the AndroidKeyStore generates and never exports.
 *
 * The blob is `iv || ciphertext || tag`. The IV is the one the platform
 * chooses: `KeyGenParameterSpec` is built with randomised encryption required,
 * so the caller supplying its own IV is refused, which is the behaviour we
 * want -- a reused GCM nonce here would be catastrophic.
 *
 * The spec deliberately sets **no** unlock requirements, and
 * `LocalKeySurvivalTest` fails if any are added:
 *
 *  - `setUserAuthenticationRequired` / `setUnlockedDeviceRequired` would make
 *    `unwrap` throw whenever the screen is off -- which is precisely the state
 *    an unattended `adb` test run, a background outbox flush or a scheduled
 *    feed sync leaves the phone in. Skative signs in the background (the
 *    outbox, the feed's gift-wrap unwrapping) and both would break.
 *  - `setInvalidatedByBiometricEnrollment` would throw the key away the next
 *    time the rider adds a fingerprint.
 *  - `setIsStrongBoxBacked` falls back inconsistently across devices, and a
 *    key that moves provider between launches cannot open yesterday's blob.
 *
 * The threat this defends against is an attacker with the app's files, not one
 * holding the unlocked phone.
 *
 * Generation is guarded by a mutex and re-checks the keystore inside it:
 * `KeyGenerator.generateKey` on an alias that already exists *replaces* it,
 * which would strand every blob already wrapped under the old one.
 */
class AndroidKeystoreVault(private val alias: String = DEFAULT_ALIAS) : KeyVault {

    override fun wrap(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ciphertext.size).also {
            it[0] = iv.size.toByte()
            iv.copyInto(it, 1)
            ciphertext.copyInto(it, 1 + iv.size)
        }
    }

    override fun unwrap(blob: ByteArray): ByteArray {
        require(blob.isNotEmpty()) { "empty vault blob" }
        val ivSize = blob[0].toInt()
        require(ivSize in 1..16 && blob.size > 1 + ivSize) { "malformed vault blob" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(TAG_BITS, blob, 1, ivSize),
        )
        return cipher.doFinal(blob, 1 + ivSize, blob.size - 1 - ivSize)
    }

    private val keyLock = Any()

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun key(): SecretKey = cachedKey ?: synchronized(keyLock) {
        cachedKey ?: loadOrGenerate().also { cachedKey = it }
    }

    private fun loadOrGenerate(): SecretKey {
        val keystore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        // Re-checked inside the lock: two threads arriving together must not
        // both call generateKey, because the second would overwrite the first.
        (keystore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_ALIAS: String = "skative_identity_v1"
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}
