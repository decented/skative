package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.ContactsSigner
import dev.forgesworn.signet.contacts.RelaySubscription
import dev.forgesworn.signet.contacts.adapters.PoolRelayIo
import dev.forgesworn.signet.contacts.adapters.RelayPool
import dev.forgesworn.signet.contacts.wire.NostrFilter
import dev.forgesworn.signet.contacts.wire.SignedNostrEvent
import dev.forgesworn.signet.contacts.wire.UnsignedNostrEvent
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignetNotConnected
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.Nip46Timeout
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.PublishResult
import dev.forgesworn.skative.protocol.RelayClient
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.matches
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Pins every operation to the login that opened this contacts session.
 *
 * [awaitSignet] is asked once when My Signet is not answering (not attached,
 * or silent past the request timeout): it may wake the session and wait for
 * it, and returns whether it is back. Worth it because the SDK gives each
 * pairing answer exactly one decrypt: a My Signet that had gone quiet for a
 * moment (a pending approval timing out marks it unreachable) used to cost
 * the rider the whole approval, and Skative sat on "Waiting for My Signet"
 * until it gave up. It is asked at most once per instance: the SDK may try
 * several stale answers from earlier attempts first, and each must not buy
 * its own wait. The default never waits.
 */
internal class Nip46ContactsSigner(
    private val signers: SignerProvider,
    override val pubkey: String,
    private val awaitSignet: suspend () -> Boolean = { false },
) : ContactsSigner {
    private val waited = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun signer(): dev.forgesworn.skative.protocol.Signer {
        if (signers.activePubkey.value != pubkey) throw NotLoggedIn()
        if (!signers.signetReachable.value) throw SignetNotConnected()
        return signers.requireSigner().also { check(it.pubkeyHex == pubkey) }
    }

    override suspend fun signEvent(event: UnsignedNostrEvent): SignedNostrEvent {
        require(event.pubkey == pubkey)
        val signed = logged("sign_event") { signer().sign(UnsignedEvent(event.kind, event.createdAt, event.tags, event.content)) }
        check(Events.verify(signed) && signed.pubkey == pubkey && signed.kind == event.kind &&
            signed.createdAt == event.createdAt && signed.tags == event.tags && signed.content == event.content)
        if (signers.activePubkey.value != pubkey) throw NotLoggedIn()
        return signed.toContacts()
    }

    override suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String =
        logged("nip44_encrypt") { signer().nip44Encrypt(peerPubkey, plaintext) }.also {
            if (signers.activePubkey.value != pubkey) throw NotLoggedIn()
        }

    override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
        logged("nip44_decrypt") { signer().nip44Decrypt(peerPubkey, ciphertext) }.also {
            if (signers.activePubkey.value != pubkey) throw NotLoggedIn()
        }

    /**
     * The contacts SDK swallows a signer failure (it just moves on to the
     * next candidate), so without this line a My Signet that refused or
     * never answered left nothing to go on. The reason only: never the
     * ciphertext or a result.
     */
    private suspend fun <T> logged(method: String, block: suspend () -> T): T = try {
        try {
            block()
        } catch (quiet: Exception) {
            // Only silence is worth a second try; a refusal or a changed
            // login is final.
            if (quiet !is SignetNotConnected && quiet !is Nip46Timeout) throw quiet
            if (waited.getAndSet(true)) throw quiet
            log("$method: My Signet not answering, waiting for it once")
            if (!awaitSignet()) throw quiet
            block()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Class name only: an SDK serialization exception's message can
        // quote the decrypted JSON.
        log("$method failed: ${failure.javaClass.simpleName}")
        throw failure
    }

    private fun log(message: String) {
        runCatching { android.util.Log.w(TAG, message) }
    }

    private companion object {
        const val TAG = "SignetContacts"
    }
}

internal fun NostrEvent.toContacts() = SignedNostrEvent(id, kind, pubkey, createdAt, tags, content, sig)
internal fun SignedNostrEvent.toSkative() = NostrEvent(kind, createdAt, tags, content, pubkey, id, sig)
internal fun NostrFilter.toSkative() = Filter(
    kinds = kinds, authors = authors, limit = limit, since = since, until = until,
    tags = tags.mapKeys { it.key.removePrefix("#") },
)

/** Contact grant endpoints are separate from Skative's configured public-feed relays. */
internal class ContactsRelayPool(
    private val scope: CoroutineScope,
    private val transport: (String) -> RelayTransport,
) : RelayPool {
    private suspend fun <T> onRelay(url: String, block: suspend (RelayClient) -> T): T {
        val client = RelayClient(transport(url), scope)
        try {
            client.connect()
            return block(client)
        } finally {
            withContext(NonCancellable) { client.close() }
        }
    }

    override suspend fun get(relay: String, filter: NostrFilter) =
        query(relay, filter).maxWithOrNull(compareBy<SignedNostrEvent> { it.createdAt }.thenByDescending { it.id })

    override suspend fun query(relay: String, filter: NostrFilter): List<SignedNostrEvent> =
        onRelay(relay) { it.query(listOf(filter.toSkative()), timeoutMillis = 5_000)
            .filter { event -> filter.matchesContact(event) }.map(NostrEvent::toContacts) }

    override suspend fun publish(relay: String, event: SignedNostrEvent) {
        onRelay(relay) { check(it.publish(event.toSkative(), timeoutMillis = 5_000) is PublishResult.Accepted) }
    }

    override fun subscribe(relays: List<String>, filter: NostrFilter, onEvent: (SignedNostrEvent) -> Unit): RelaySubscription {
        val jobs = relays.map { url ->
            scope.launch {
                try {
                    onRelay(url) { client ->
                        withTimeout(8_000) {
                            client.subscribe(listOf(filter.toSkative())) { event ->
                                if (filter.matchesContact(event)) onEvent(event.toContacts())
                            }
                        }
                        awaitCancellation()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // SDK polling can still recover a dropped live connection.
                }
            }
        }
        return RelaySubscription { jobs.forEach { it.cancel() } }
    }

    fun io() = PoolRelayIo(this, verify = { Events.verify(it.toSkative()) })
}

/** Enforce relay filters locally before newest-selection or delivery. */
internal fun NostrFilter.matchesContact(event: NostrEvent): Boolean =
    (authors?.any { event.pubkey.startsWith(it) } != false) &&
        toSkative().copy(authors = null).matches(event)
