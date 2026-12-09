package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotBrands
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.OwnershipClaim
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.SponsorAttestation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The network half of "rides for" (decisions-v0.2 §17).
 *
 * Two sources, asked for in two quite different ways, and the asymmetry is
 * §17's rather than this file's.
 *
 * **Attestations** are asked for by subject: kind 31000, `#p` = the riders
 * this device has a reason to know about -- the rider themselves, their
 * friends, and the authors whose clips are on screen -- narrowed by `#l` =
 * `dev.skative:sponsor` so a relay is not asked to send every vouch and every
 * supporter badge those people have ever collected. Not by author: the
 * signers that matter are brand owners this device may never have heard of,
 * and [SponsorshipResolver] is what checks the signer afterwards.
 *
 * **Well-known files** are not on a relay at all. They are fetched over HTTPS
 * from each claimed brand's own domain, once a day, because §17 says a client
 * that displays a sponsorship from one re-reads it daily -- which is the whole
 * difference between the two proofs.
 *
 * Nothing here decides whether anybody rides for anybody. It fetches; the
 * resolver decides.
 */
class SponsorshipSync(
    private val sponsorships: SponsorshipRepository,
    private val spots: SpotsRepository,
    private val pool: RelayPool,
    /** How a brand's `/.well-known/skative.json` is read; a lambda so a test needs no network. */
    private val fetch: suspend (String) -> String? = WellKnownFetch.overHttp(),
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null
    private var watching: List<String> = emptyList()

    /** The riders currently being asked about, so a screen can say what it is watching. */
    fun watching(): List<String> = watching

    /** Opens the subscription for [riderPubkeys]. Safe to call again as the set grows. */
    suspend fun start(scope: CoroutineScope, riderPubkeys: Collection<String>) {
        val wanted = Sponsorships.subjects(riderPubkeys)
        if (wanted.isEmpty()) return
        mutex.withLock {
            if (wanted == watching && subscriptions.isNotEmpty() && pump?.isActive == true) return
            closeLocked()
            watching = wanted
            val queue = Channel<NostrEvent>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (event in queue) runCatching { sponsorships.ingestAttestation(event) }
            }
            subscriptions += pool.subscribe(filters(wanted)) { event -> queue.trySend(event) }
        }
    }

    /** A one-shot pull, for a screen opened while the sockets were still coming up. */
    suspend fun refreshOnce(riderPubkeys: Collection<String>) {
        val wanted = Sponsorships.subjects(riderPubkeys)
        if (wanted.isEmpty()) return
        pool.query(filters(wanted)).forEach { runCatching { sponsorships.ingestAttestation(it) } }
    }

    suspend fun stop() = mutex.withLock { closeLocked() }

    /**
     * Reads the `/.well-known/skative.json` of every claimed brand whose copy
     * is a day old, and stores whatever came back.
     *
     * Only brands with a **verified owner**, because §12's flow is what proved
     * the domain is the brand's -- fetching an unclaimed listing's `website`
     * would be believing a URL anybody could have typed into a record. Every
     * failure is quiet and stamps nothing: a fetch that did not happen must
     * not be recorded as a document that said nothing, or a brand's whole team
     * would vanish for a day because a phone was in a tunnel.
     */
    suspend fun refreshWellKnown() {
        val directory = runCatching { spots.observeSpots().first() }.getOrNull() ?: return
        val claimed = claimedBrands(directory)
        if (claimed.isEmpty()) return
        val due = sponsorships.brandsToRefetch(claimed.keys)
        due.forEach { brandId ->
            val domain = claimed[brandId] ?: return@forEach
            val document = runCatching { fetch(OwnershipClaim(spotId = brandId, domain = domain).wellKnownUrl()) }
                .getOrNull() ?: return@forEach
            runCatching { sponsorships.cacheWellKnown(brandId, document) }
        }
    }

    /**
     * The claimed brand listings on this device, mapped to the domain to read.
     *
     * The domain is the one the owner's claim was verified against, never the
     * listing's `website`: that comes off the merged spot row, which a
     * stranger's newer record can rewrite, and a stranger who could point the
     * fetch at their own site could vouch any rider onto a real brand's team.
     * A brand owned only on a verifier's word has no verified domain, so
     * nothing is fetched for it.
     */
    private suspend fun claimedBrands(directory: List<Spot>): Map<String, String> {
        val domains = runCatching { spots.verifiedOwnerDomains() }.getOrDefault(emptyMap())
        return directory
            .filter { SpotBrands.isBrand(it.kind) }
            .mapNotNull { brand ->
                domains[brand.id]
                    ?.let { OwnershipClaim.normaliseDomain(it) }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { brand.id to it }
            }
            .toMap()
    }

    private suspend fun closeLocked() {
        subscriptions.forEach { subscription -> runCatching { subscription.close() } }
        subscriptions = mutableListOf()
        pump?.cancel()
        pump = null
        inbound?.close()
        inbound = null
        watching = emptyList()
    }

    private fun filters(subjects: List<String>): List<Filter> = listOf(
        Filter(
            kinds = listOf(SkativeKinds.SPONSOR),
            tags = mapOf(
                "p" to subjects,
                // NIP-32's label, which SponsorAttestation emits: without it
                // this filter asks for every NIP-VA attestation ever made
                // about these people.
                "l" to listOf(SponsorAttestation.TYPE),
            ),
            limit = ATTESTATION_LIMIT,
        ),
    )

    companion object {
        private const val ATTESTATION_LIMIT = 300
    }
}
