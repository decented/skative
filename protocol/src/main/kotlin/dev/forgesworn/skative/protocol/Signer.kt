package dev.forgesworn.skative.protocol

import fr.acinq.secp256k1.Secp256k1

/**
 * The one signing surface the rest of Skative programs against.
 *
 * Two implementations exist: [LocalSigner], holding a secret key in process,
 * and `RemoteSigner`, which forwards every call to a NIP-46 bunker (My Signet,
 * Amber, Cambium). Every method is `suspend` because the remote one is a
 * round trip over a relay with a human tapping approve at the other end --
 * making the local case suspend too keeps a single call site in the app.
 *
 * See decisions v0.2 section 5: the local identity is always available, and a
 * Signet connection replaces it without the calling code changing shape.
 */
interface Signer {
    /** The x-only public key this signer signs as, lower-case hex. */
    val pubkeyHex: String

    /** Signs [unsigned] as [pubkeyHex]. */
    suspend fun sign(unsigned: UnsignedEvent): NostrEvent

    /** NIP-44 v2 encrypt from this identity to [peerPubkey]. */
    suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String

    /** NIP-44 v2 decrypt of a payload sent by [peerPubkey] to this identity. */
    suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String
}

/**
 * A [Signer] backed by a secret key held in this process.
 *
 * The key is kept as bytes rather than a hex string so the app layer can zero
 * it; a Kotlin `String` cannot be wiped. On Android the bytes come out of an
 * Android-Keystore-encrypted blob (decisions v0.2 section 5), which is the app
 * module's job -- this class only signs.
 */
class LocalSigner(private val secretKey: ByteArray) : Signer {

    constructor(secretKeyHex: String) : this(secretKeyHex.hexToBytes())

    init {
        require(secretKey.size == 32) { "a secret key is 32 bytes" }
        require(KeyGen.isValidScalar(secretKey)) { "secret key is not a valid secp256k1 scalar" }
    }

    override val pubkeyHex: String = Schnorr.publicKeyHex(secretKey)

    /** The secret key in hex, for persisting it. Handle with the care that implies. */
    fun secretKeyHex(): String = secretKey.toHex()

    override suspend fun sign(unsigned: UnsignedEvent): NostrEvent =
        Events.sign(secretKey, unsigned.kind, unsigned.createdAt, unsigned.tags, unsigned.content)

    /** The non-suspending form, for the synchronous internals (seal, wrap, tests). */
    fun signBlocking(unsigned: UnsignedEvent, auxRand: ByteArray = Entropy.bytes(32)): NostrEvent =
        Events.sign(secretKey, unsigned.kind, unsigned.createdAt, unsigned.tags, unsigned.content, auxRand)

    override suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String =
        Nip44.encrypt(plaintext, conversationKey(peerPubkey))

    override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
        Nip44.decrypt(ciphertext, conversationKey(peerPubkey))

    /** The NIP-44 conversation key with [peerPubkey]; also what NIP-59 seals against. */
    fun conversationKey(peerPubkey: String): ByteArray =
        Nip44.conversationKey(secretKey, peerPubkey.hexToBytes())

    /**
     * SHA-256 of the ECDH shared point's x coordinate: the Signet connections
     * shared secret (see [FriendQr]). Distinct from [conversationKey], which
     * HKDF-extracts the same x with NIP-44's salt.
     */
    fun sharedSecretHex(peerPubkey: String): String =
        Digests.sha256(Schnorr.sharedPointX(secretKey, peerPubkey.hexToBytes())).toHex()
}

/** Secret-key generation, kept in one place so the validity check is never skipped. */
object KeyGen {

    private val secp: Secp256k1 by lazy { Secp256k1.get() }

    /**
     * A fresh secret key: 32 secure-random bytes, rejected and redrawn unless
     * they land in `[1, n)`. The rejection branch is astronomically unlikely on
     * secp256k1 -- it exists so that a broken entropy source producing zeros
     * fails loudly instead of minting the identity `0`.
     */
    fun random(): ByteArray {
        repeat(64) {
            val candidate = Entropy.bytes(32)
            if (isValidScalar(candidate)) return candidate
        }
        error("could not draw a valid secp256k1 secret key")
    }

    fun randomHex(): String = random().toHex()

    /** A fresh [LocalSigner] over a fresh key. */
    fun randomSigner(): LocalSigner = LocalSigner(random())

    fun isValidScalar(secretKey: ByteArray): Boolean =
        secretKey.size == 32 && runCatching { secp.secKeyVerify(secretKey) }.getOrDefault(false)
}
