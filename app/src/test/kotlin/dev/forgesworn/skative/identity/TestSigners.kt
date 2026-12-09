package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip46Refused
import dev.forgesworn.skative.protocol.Nip46Timeout
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.UnsignedEvent

/**
 * A [SignerProvider] logged in as [signer], for tests that publish or unwrap.
 *
 * The phone holds no key of its own any more (§45), so a test that wants a
 * rider stands in a local key for the Signet session: [SignerProvider] only
 * needs something that signs.
 */
fun loggedInSigners(
    identity: IdentityStore = IdentityStore(FakeKeyValueStore(), FakeKeyVault()),
    signer: Signer = KeyGen.randomSigner(),
): SignerProvider = SignerProvider(identity).also {
    it.useSignet(signer, bunkerUri = "bunker://${signer.pubkeyHex}?relay=wss://relay.test")
}

/**
 * A Signet session that can be made to go quiet, the way My Signet does when
 * the phone it is on sleeps: while [quiet], every call is a [Nip46Timeout].
 */
class QuietSigner(private val inner: LocalSigner = KeyGen.randomSigner()) : Signer {
    @Volatile var quiet: Boolean = false

    /** While set, and not [quiet], every call is answered with a refusal (a Reject in My Signet). */
    @Volatile var refusing: Boolean = false

    override val pubkeyHex: String get() = inner.pubkeyHex

    override suspend fun sign(unsigned: UnsignedEvent): NostrEvent = answer { inner.sign(unsigned) }

    override suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String =
        answer { inner.nip44Encrypt(peerPubkey, plaintext) }

    override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
        answer { inner.nip44Decrypt(peerPubkey, ciphertext) }

    private suspend fun <T> answer(call: suspend () -> T): T =
        when {
            quiet -> throw Nip46Timeout("the signer did not answer within 30000ms")
            refusing -> throw Nip46Refused("the signer refused 'sign_event': denied")
            else -> call()
        }
}
