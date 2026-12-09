package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.PoolQueryResult
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.UnsignedEvent

/*
 * Fakes for driving a real [SignetStatusSync] from any test: the report filter
 * and report tests need the sync's own answer, not a hand-set boolean, to show
 * that what reaches them fails closed.
 */

/** Relays for a status read. [answered] false is a relay that connected and never sent its EOSE. */
class StatusTestRelays(var events: List<NostrEvent> = emptyList()) : StatusRelays {
    override var connected: Boolean = true
    var answered: Boolean = true

    /** How many one-shot reads were made. */
    var queries = 0

    override suspend fun query(filters: List<Filter>): List<NostrEvent> = events

    override suspend fun queryResult(filters: List<Filter>): PoolQueryResult {
        queries++
        return PoolQueryResult(events = if (answered) events else emptyList(), complete = answered, answered = answered)
    }

    override suspend fun subscribe(filters: List<Filter>, onEvent: (NostrEvent) -> Unit): PoolSubscription {
        events.forEach(onEvent)
        return object : PoolSubscription {
            override val id: String = "fake"

            override suspend fun close() = Unit
        }
    }
}

/** An in-memory [DependantStatusCache] that behaves like [FeedPreferences], event id included. */
class StatusTestCache : DependantStatusCache {
    var status: SignetDependantStatus.Status? = null
    var binding: String? = null

    /** While true, writing a status throws, as a full disk would. */
    var failWrites = false

    override suspend fun readStatus() =
        CachedDependantStatus(binding, status?.stage, status?.createdAt ?: 0, status?.eventId)

    override suspend fun bindStatus(binding: String?) {
        if (this.binding != binding) status = null
        this.binding = binding
    }

    override suspend fun setDependantStatus(status: SignetDependantStatus.Status?, rawToken: String?) {
        if (failWrites) throw java.io.IOException("disk full")
        this.status = status
    }
}

/** A rider paired over NIP-46 to a separate endpoint, as a dependant's device is. */
fun childPairedTo(guardian: LocalSigner): SignerProvider =
    SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(KeyGen.randomSigner(), "bunker://child", guardian.pubkeyHex)
    }

/** A persona whose endpoint is itself: the shape the adult inference reads. */
fun selfSigningPersona(persona: LocalSigner = KeyGen.randomSigner()): SignerProvider =
    SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(persona, "bunker://adult", persona.pubkeyHex)
    }

/** A guardian's status record for [transportPubkey], encrypted to it. [version] other than 1 is unreadable. */
suspend fun guardianStatus(
    author: LocalSigner,
    transportPubkey: String,
    stage: String,
    createdAt: Long = 1_700_000_000,
    version: Int = SignetDependantStatus.SCHEMA_VERSION,
): NostrEvent = author.sign(
    UnsignedEvent(
        kind = SignetDependantStatus.KIND,
        createdAt = createdAt,
        tags = listOf(
            listOf("d", SignetDependantStatus.D_TAG),
            listOf("p", transportPubkey),
        ),
        content = author.nip44Encrypt(transportPubkey, """{"v":$version,"stage":"$stage","updatedAt":${createdAt - 5}}"""),
    ),
)
