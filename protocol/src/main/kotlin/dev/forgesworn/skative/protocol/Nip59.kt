package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** A gift wrap that could not be opened, or that lied about who sent it. */
class Nip59Exception(message: String) : Exception(message)

/**
 * NIP-59 gift wrap: the delivery mechanism for the Friends tier and for
 * vouches on non-public claims (decisions v0.2 sections 2 and 4).
 *
 * Three layers, each hiding something different:
 *
 * - the **rumor** is the real event, unsigned, so that a recipient who leaks it
 *   cannot prove the sender wrote it;
 * - the **seal** (kind 13) is signed by the sender and encrypted to the
 *   recipient, so only the recipient learns who sent it;
 * - the **wrap** (kind 1059) is signed by a key generated for this one
 *   delivery, so the relay sees a stranger publishing to a recipient and
 *   learns nothing about the sender.
 *
 * Timestamps on the seal and the wrap are each independently backdated by a
 * random amount inside two days. The rumor keeps the true time -- it is the
 * only layer whose time means anything, and it is the layer nobody but the
 * recipient can read.
 */
object Nip59 {

    const val SEAL_KIND: Int = SkativeKinds.SEAL
    const val WRAP_KIND: Int = SkativeKinds.GIFT_WRAP

    /** NIP-59's backdating window: up to two days into the past. */
    const val BACKDATE_WINDOW_SECONDS: Long = 172_800

    private val JSON = Json { ignoreUnknownKeys = true }

    /**
     * Wraps [rumor] from [sender] to [recipientPubkey].
     *
     * [backdate] returns the number of seconds to subtract; it is drawn
     * independently for the seal and the wrap, because reusing one value across
     * both layers reintroduces exactly the correlation the backdating exists to
     * break.
     */
    suspend fun wrap(
        rumor: UnsignedEvent,
        senderSigner: Signer,
        recipientPubkey: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
        backdate: () -> Long = { randomBackdate() },
        ephemeralKey: LocalSigner = KeyGen.randomSigner(),
    ): NostrEvent {
        val sealContent = senderSigner.nip44Encrypt(
            recipientPubkey,
            rumor.toRumorJson(senderSigner.pubkeyHex).toString(),
        )
        val seal = senderSigner.sign(
            UnsignedEvent(
                kind = SEAL_KIND,
                createdAt = nowSeconds - backdate(),
                // NIP-59: a seal's tags MUST be empty. Anything here would leak
                // past the one layer that hides the sender.
                tags = emptyList(),
                content = sealContent,
            ),
        )
        val wrapContent = ephemeralKey.nip44Encrypt(recipientPubkey, seal.toCompactJson())
        return ephemeralKey.sign(
            UnsignedEvent(
                kind = WRAP_KIND,
                createdAt = nowSeconds - backdate(),
                tags = listOf(listOf("p", recipientPubkey)),
                content = wrapContent,
            ),
        )
    }

    /**
     * Opens [wrap] with [recipientSigner], returning the rumor and the pubkey
     * that actually sent it.
     *
     * The seal's author is the sender, and the rumor names its own author: if
     * those disagree, someone has re-sealed a rumor they did not write in order
     * to make a third party appear to have said it. That is the one forgery an
     * unsigned rumor makes possible, so it is checked here rather than left to
     * callers.
     */
    suspend fun unwrap(wrap: NostrEvent, recipientSigner: Signer): Pair<UnsignedEvent, String> {
        if (wrap.kind != WRAP_KIND) throw Nip59Exception("not a gift wrap: kind ${wrap.kind}")
        if (!wrap.verify()) throw Nip59Exception("the gift wrap's signature does not check out")

        val sealJson = runCatching { recipientSigner.nip44Decrypt(wrap.pubkey, wrap.content) }
            .getOrElse { throw Nip59Exception("the gift wrap is not addressed to this identity") }
        val seal = runCatching { NostrEvent.fromJson(JSON.parseToJsonElement(sealJson).jsonObject) }
            .getOrElse { throw Nip59Exception("the gift wrap does not contain an event") }

        if (seal.kind != SEAL_KIND) throw Nip59Exception("not a seal: kind ${seal.kind}")
        if (seal.tags.isNotEmpty()) throw Nip59Exception("a seal must carry no tags")
        if (!seal.verify()) throw Nip59Exception("the seal's signature does not check out")

        val rumorJson = runCatching { recipientSigner.nip44Decrypt(seal.pubkey, seal.content) }
            .getOrElse { throw Nip59Exception("the seal is not addressed to this identity") }
        val (rumor, rumorAuthor) = runCatching {
            UnsignedEvent.rumorFromJson(JSON.parseToJsonElement(rumorJson).jsonObject)
        }.getOrElse { throw Nip59Exception("the seal does not contain a well-formed rumor") }

        if (!rumorAuthor.hexEquals(seal.pubkey)) {
            throw Nip59Exception("the rumor claims an author the seal was not signed by")
        }
        return rumor to rumorAuthor.normaliseHex()
    }

    /** [unwrap] for the inbox loop, where one bad wrap must not stop the rest. */
    suspend fun unwrapOrNull(wrap: NostrEvent, recipientSigner: Signer): Pair<UnsignedEvent, String>? =
        try {
            unwrap(wrap, recipientSigner)
        } catch (_: Exception) {
            null
        }

    /** The recipient a wrap is addressed to, from its `p` tag. */
    fun recipientOf(wrap: NostrEvent): String? = wrap.tagValue("p")

    private fun randomBackdate(): Long {
        // Rejection-free: four bytes give a uniform draw over the window with a
        // bias too small to matter at this scale, and no dependency on a shared
        // Random instance that a test would have to reach into.
        val bytes = Entropy.bytes(4)
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xff)
        return value % BACKDATE_WINDOW_SECONDS
    }
}
