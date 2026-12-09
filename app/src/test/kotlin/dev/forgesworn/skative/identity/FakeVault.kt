package dev.forgesworn.skative.identity

/**
 * Stand-ins for the two Android surfaces [IdentityStore] hides behind
 * interfaces: SharedPreferences and the AndroidKeyStore.
 */
class FakeKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    val values: MutableMap<String, String> = initial.toMutableMap()

    override fun getString(key: String): String? = values[key]

    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

/** A vault that "encrypts" by flipping every byte: enough to prove the blob is not the key. */
class FakeKeyVault : KeyVault {
    var wrapCount: Int = 0

    override fun wrap(plaintext: ByteArray): ByteArray {
        wrapCount++
        return ByteArray(plaintext.size) { (plaintext[it].toInt() xor 0x5a).toByte() }
    }

    override fun unwrap(blob: ByteArray): ByteArray =
        ByteArray(blob.size) { (blob[it].toInt() xor 0x5a).toByte() }
}
