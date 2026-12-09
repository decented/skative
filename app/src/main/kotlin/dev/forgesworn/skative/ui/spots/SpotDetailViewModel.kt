package dev.forgesworn.skative.ui.spots

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.IcsEvent
import dev.forgesworn.skative.core.IcsFeed
import dev.forgesworn.skative.core.OpeningHours
import dev.forgesworn.skative.core.Sessions
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotAuthorTier
import dev.forgesworn.skative.core.CoachAttestation
import dev.forgesworn.skative.core.CoachTrust
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.SpotBrands
import dev.forgesworn.skative.core.SpotBuilders
import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.core.SpotSession
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.EventAttendance
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.SpotFlagView
import dev.forgesworn.skative.data.SpotFlagReplyView
import dev.forgesworn.skative.data.SponsorshipRepository
import dev.forgesworn.skative.data.SpotOwner
import dev.forgesworn.skative.protocol.FilterItem
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.SkativeVerifiers
import dev.forgesworn.skative.protocol.SpotFlagReason
import dev.forgesworn.skative.social.FirstOnSkative
import dev.forgesworn.skative.social.FriendsAtSpot
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.ClipFlag
import dev.forgesworn.skative.ui.player.PlayerDeck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A verified owner, with whatever name this device can put to the key. */
data class SpotOwnerUi(
    val owner: SpotOwner,
    /** Their display name where the rider knows them, else a short key. */
    val name: String,
) {
    val isMe: Boolean get() = name == "you"
}

/**
 * One rider on a brand's team (decisions-v0.2 §17).
 *
 * [proof] is carried onto the screen rather than resolved away, because the
 * two proofs mean different things over time: an attestation is signed and
 * survives the brand's site going down, and a well-known listing is only as
 * current as this device's last daily read of it.
 */
data class BrandTeamUi(
    val pubkey: String,
    /** Their display name where the rider knows them, else a short key. */
    val name: String,
    val level: String?,
    val since: String?,
    /** ATTESTATION or WELL_KNOWN. */
    val proof: String,
)

/**
 * One clip tagged with a brand, from wherever this device holds it (§17).
 *
 * Three sources with one shape: the rider's own scrapbook, a friend's
 * gift-wrapped or public claim, and a row of the open feed. Which one it came
 * from decides where a tap goes, and nothing else -- a brand's page is a list
 * of clips, not three lists of provenance.
 */
data class BrandClipUi(
    val key: String,
    val title: String,
    val imageUrl: String? = null,
    val localPath: String? = null,
    val authorPubkey: String? = null,
    val source: Source,
    /** The report filter's verdict, for somebody else's clip: a Blur covers the thumbnail. Null for the rider's own. */
    val flag: ClipFlag? = null,
    /**
     * Where a tap goes: the player, opening on exactly this clip. Null when
     * no deck can open exactly it, and then the thumbnail is not tappable: a
     * friend's train has no player deck.
     */
    val open: PlayerDeck? = null,
) {
    enum class Source { MINE, FRIEND, FEED }
}

/** One rider pushing a brand: how many of the open feed's clips name it (§17). */
data class BrandRiderUi(val pubkey: String, val name: String, val clips: Int)

/**
 * One trick's earliest landed claim at this spot, ready to show (§25e).
 *
 * [FirstOnSkative] hands back a pubkey or nothing; this is that resolved to a
 * name the same way [SpotOwnerUi] is -- the rider's own claim reads as "you",
 * a friend's as their display name where the device has one, and anyone else
 * by their short key.
 */
data class FirstOnSkativeUi(
    val sportId: String,
    val trickId: String,
    val label: String,
    val riderName: String,
    val date: String,
)

/** One earlier version of the spot record, for the "who said what" list. */
data class SpotHistoryUi(
    val author: String,
    val tier: SpotAuthorTier,
    val name: String,
    val createdAt: Long,
)

data class SpotDetailUiState(
    val loading: Boolean = true,
    val spot: Spot? = null,
    val photos: List<String> = emptyList(),
    val flags: List<SpotFlagView> = emptyList(),
    val history: List<SpotHistoryUi> = emptyList(),
    val myClaims: List<ClaimDetail> = emptyList(),
    /** Each of [myClaims]' sticker, by claim id: what its card shows. */
    val myStickerPaths: Map<String, String> = emptyMap(),
    val friendsNearby: List<RemoteClaim> = emptyList(),
    /** The report filter's verdict per [friendsNearby] address: a note, or a Blur the row covers. Hidden claims are not listed. */
    val friendVerdicts: Map<String, Verdict> = emptyMap(),
    /**
     * Whether [friendsNearby] matched on the spot's exact id (a Friends claim,
     * or a Public claim its author opted in on) rather than only on the 5 km
     * geohash prefix every claim can carry. The screen's label has to say
     * which -- "at this spot" is a stronger claim than "near here".
     */
    val friendsMatchedBySpotId: Boolean = false,
    /** One line per trick: the earliest landed claim at this spot, own or a friend's Public one (§25e). */
    val firstOnSkative: List<FirstOnSkativeUi> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    /** The rider has a kind 30581 of their own out there, so they can take it back. */
    val hasOwnRecord: Boolean = false,
    val me: String = "",
    /** Who has proved this spot is theirs, and the name to show for them (§12). */
    val owners: List<SpotOwnerUi> = emptyList(),
    /** Answers to the flags, keyed by the flag's event id. */
    val flagReplies: List<SpotFlagReplyView> = emptyList(),
    /** What is on here today, from the weekly timetable (§12). */
    val today: List<SpotSession> = emptyList(),
    /** The park's ICS feed, expanded. Empty when it has none, or when it would not load. */
    val upcoming: List<IcsEvent> = emptyList(),
    /** The businesses this park credits with building it (§13). */
    val builtBy: List<Spot> = emptyList(),
    /** The parks crediting this business, when the spot on screen is one (§13). */
    val builtParks: List<Spot> = emptyList(),
    /** The spots this coach's own listing says it covers (§21a). */
    val coachCovers: List<Spot> = emptyList(),
    /**
     * The coaches whose own listing names this spot (§21a).
     *
     * Their word, not the venue's. §21d's "attested by the venue" is a
     * separate list and is worded differently, because the difference between
     * the two is the whole point of attesting anything.
     */
    val coachesHere: List<Spot> = emptyList(),
    /**
     * Everything anybody has said about coaches, unfiltered (§21d).
     *
     * Unfiltered on purpose: whether one counts is a fact about its signer
     * against [ownersBySpot] and the pinned verifier list *now*, so the rules
     * are applied by [CoachTrust] where the screen reads them and not on the
     * way into this state.
     */
    val coachAttestations: List<CoachAttestation> = emptyList(),
    /** Every verified owner on the device, spot id to pubkeys: [CoachTrust]'s input. */
    val ownersBySpot: Map<String, List<String>> = emptyMap(),
    /** Whether a coach's contact link may be shown to this identity (§21c). */
    val contactAllowed: Boolean = true,
    /** The spots this rider is a verified owner of, for "Attest: coaches here" (§21d). */
    val myOwnedSpots: List<Spot> = emptyList(),
    /**
     * The directory as this device holds it, for turning an id or a pubkey
     * back into a name.
     *
     * The same list `SpotsRepository` already shares with every other screen,
     * held by reference rather than copied: an attestation names a spot id and
     * a coach is a pubkey, and both have to become a row somebody can tap.
     */
    val directory: List<Spot> = emptyList(),
    /** The rider has already said this coach coached them, per spot id (§21d). */
    val saidCoachedMeAt: Set<String> = emptySet(),
    /** The brands this shop's record says it stocks (§17). */
    val carries: List<Spot> = emptyList(),
    /** The shops whose records say they stock this brand, nearest first (§17). */
    val stockedBy: List<Spot> = emptyList(),
    /**
     * The stockists the **brand's own domain** names (§17's `stockists`).
     *
     * Shown above [stockedBy] and labelled apart from it: control of the
     * domain is the proof, so these are the brand's word and the others are
     * the shops'.
     */
    val verifiedStockists: List<Spot> = emptyList(),
    /** Everybody a proof says rides for this brand (§17's "Team"). */
    val team: List<BrandTeamUi> = emptyList(),
    /** Clips tagged with this brand, within what this device is allowed to show (§17). */
    val taggedClips: List<BrandClipUi> = emptyList(),
    /** Public-feed authors ranked by how many of their clips name this brand (§17). */
    val ridersPushing: List<BrandRiderUi> = emptyList(),
    /**
     * Riders who have asked to ride for this brand (§17's kind 30586).
     *
     * Only ever non-empty on the device of the brand's **verified owner** --
     * the repository refuses to write a request for a brand this rider does
     * not own, so this is not a list that has to be hidden after the fact.
     */
    val requests: List<dev.forgesworn.skative.data.db.SponsorRequestEntity> = emptyList(),
    /** What the brand's verified owner has announced (§17's "Events by this brand"). */
    val brandEvents: EventListing = EventListing(emptyList(), emptyList()),
    /** What is on here: jams, comps, lessons (§13). Upcoming first; past collapsed. */
    val events: EventListing = EventListing(emptyList(), emptyList()),
    val eventAttendance: Map<String, EventAttendance> = emptyMap(),
) {
    /** Whether this listing is a builder or a supplier rather than a place to skate (§13). */
    val isBusiness: Boolean get() = spot?.let { SpotBuilders.isBusiness(it.kind) } == true

    /** Whether this listing is a brand: what is under the rider, not where they are (§17). */
    val isBrand: Boolean get() = spot?.let { SpotBrands.isBrand(it.kind) } == true

    /** Whether this listing is a coach: a person who teaches, not a place (§21a). */
    val isCoach: Boolean get() = spot?.let { SpotCoaches.isCoach(it.kind) } == true

    /**
     * The coach's own key: whoever has proved this listing is theirs (§12).
     *
     * There is no other way for the app to learn it, and that is the point --
     * an attestation is about a *pubkey*, so a coach who has never claimed
     * their listing has nothing for a venue's word to attach to, and the
     * screen says so rather than showing an empty badge row.
     */
    val coachPubkey: String? get() = if (!isCoach) null else owners.firstOrNull()?.owner?.pubkey?.lowercase()

    /** The spot ids a verified owner has attested this coach works at (§21d). */
    val venueAttestedSpotIds: List<String>
        get() = coachPubkey?.let { CoachTrust.venuesAttesting(it, coachAttestations, ownersBySpot) }.orEmpty()

    /** How many riders say this coach coached them, anywhere (§21d). */
    val coachedRiderCount: Int
        get() = coachPubkey?.let { CoachTrust.coachedRiderCount(it, coachAttestations) } ?: 0

    /** The award a pinned verifier has seen, or null. Never self-declared (§21d). */
    val qualification: CoachAttestation?
        get() = coachPubkey?.let {
            CoachTrust.qualification(
                coachPubkey = it,
                attestations = coachAttestations,
                isPinnedVerifier = SkativeVerifiers::isPinned,
                nowSeconds = java.time.Instant.now().epochSecond,
            )
        }

    /** The DBS a pinned verifier has seen, or null (§21d). */
    val dbs: CoachAttestation?
        get() = coachPubkey?.let {
            CoachTrust.dbs(it, coachAttestations, SkativeVerifiers::isPinned)
        }

    /**
     * The coaches a verified owner of *this spot* has attested work here
     * (§21d's "Coaching here"), as the pubkeys the listings resolve from.
     */
    val attestedCoachKeysHere: List<String>
        get() = spot?.let { CoachTrust.coachesAttestedAt(it.id, coachAttestations, ownersBySpot) }.orEmpty()

    /**
     * The venue-attested spots, as listings a rider can tap (§21d).
     *
     * An id the directory does not hold is dropped rather than shown as a
     * blank row: a venue this device has never heard of attesting for a coach
     * is a true statement it cannot render, and a line with no name on it is
     * not a better answer than one fewer line.
     */
    val attestedVenues: List<Spot>
        get() {
            val byId = directory.associateBy { it.id.lowercase() }
            return venueAttestedSpotIds.mapNotNull { byId[it.lowercase()] }
        }

    /**
     * The coach listings a verified owner of this spot has attested (§21d).
     *
     * A coach is a pubkey on the wire and a listing on the screen, and the
     * bridge between them is §12's ownership: the coach whose *claimed*
     * listing that key owns. A key with no claimed listing is a coach this
     * device cannot name, so it is not shown.
     */
    val attestedCoachesHere: List<Spot>
        get() {
            val keys = attestedCoachKeysHere.toSet()
            if (keys.isEmpty()) return emptyList()
            return directory
                .filter { SpotCoaches.isCoach(it.kind) }
                .filter { coach -> ownersBySpot[coach.id].orEmpty().any { it in keys } }
                .sortedBy { it.name.lowercase() }
        }

    /**
     * The upcoming lessons here, which is the other half of "Coaching here"
     * (§21f).
     *
     * Read off [events] rather than fetched again: they are already grouped by
     * day and already have their attendance, and a second list would be a
     * second thing to keep in step with the cancellations.
     */
    val lessonsHere: List<dev.forgesworn.skative.core.SpotEvent>
        get() = events.upcoming
            .flatMap { it.events }
            .filter { it.type?.equals(EventVocabulary.TYPE_LESSON, ignoreCase = true) == true }

    /**
     * "What's on" (§13), with [lessonsHere] taken out.
     *
     * A lesson is drawn once, under "Coaching here" (§21f): [events] and
     * [lessonsHere] both read off the same upcoming list, so without this a
     * rider whose park has a lesson in the diary was shown it twice -- once
     * here, once there, four rows apart, with the identical LazyColumn key,
     * which crashed the page. Grouped by day like [events], with any day left
     * empty by the subtraction dropped rather than drawn as a blank header.
     */
    val whatsOnEvents: List<dev.forgesworn.skative.core.EventDay>
        get() {
            val lessonAddresses = lessonsHere.map { it.address }.toSet()
            return events.upcoming
                .map { day -> day.copy(events = day.events.filterNot { it.address in lessonAddresses }) }
                .filter { it.events.isNotEmpty() }
        }

    /**
     * Whether the listing has no ground to stand on, so the actions that
     * assume one are not offered.
     *
     * Nobody lands a trick at a deck company's registered office any more than
     * at a ramp manufacturer's, so a brand is refused "Add a clip here" for
     * exactly [isBusiness]'s reason -- but it is not a builder, and it must
     * not inherit "Parks built".
     */
    val isPlaceless: Boolean get() = isBusiness || isBrand || isCoach

    /**
     * Whether this listing is a *business* in §13's sense, which is what the
     * "Cheapskate" label is scoped to.
     *
     * Wider than [isBusiness]: a shop is a business too. Narrower than "has an
     * owner": a council-run park that has claimed its listing is not somebody
     * anybody should be teasing about money.
     */
    val isBusinessListing: Boolean
        get() = isBusiness ||
            isBrand ||
            isCoach ||
            spot?.kind == dev.forgesworn.skative.core.SpotVocabulary.KIND_SHOP

    /** The `hours` string, read if it can be read (§12). */
    val hours: OpeningHours? get() = spot?.hours?.let { OpeningHours.parse(it) }

    /** Whether the rider is a verified owner here, which is what unlocks replying to flags. */
    val iAmOwner: Boolean get() = owners.any { it.owner.pubkey.equals(me, ignoreCase = true) }

    /**
     * Whether the place is open right now, or null when the hours string is
     * one this build cannot read -- which the screen must say rather than
     * quietly rendering "Closed".
     */
    /**
     * Read against the *spot's* clock, never the device's (§12).
     *
     * `opening_hours` has no zone in it, so the reader has to supply one --
     * and the rider's own is wrong the moment they have travelled. A rider in
     * Spain asking whether their local park is open wants London's answer.
     */
    val openNow: Boolean? get() = hours?.isOpenAt(java.time.Instant.now(), zone)

    /** The spot's own zone, falling back to the seed's. */
    val zone: java.time.ZoneId get() = dev.forgesworn.skative.core.SpotZone.of(spot?.tz)
}

/**
 * One spot: what is known about it, who said so, and the four things a rider
 * standing in front of it can do -- flag it, edit it, photograph it, or land
 * a clip there (decisions-v0.2 §12).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SpotDetailViewModel(
    application: Application,
    private val spotId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val _state = MutableStateFlow(SpotDetailUiState())
    val state: StateFlow<SpotDetailUiState> = _state.asStateFlow()

    /** Which calendar URL has already been fetched, so a recompose does not refetch it. */
    private var loadedCalendarUrl: String? = null

    /** What the main flow's combine actually fetched, before it is folded onto `current` (see [init]). */
    private data class SpotDetailFetch(
        val spot: Spot?,
        val photos: List<String>,
        val flags: List<SpotFlagView>,
        val claims: List<ClaimDetail>,
        val friendsNearby: List<RemoteClaim>,
        val friendVerdicts: Map<String, Verdict>,
        val friendsMatchedBySpotId: Boolean,
        val firstOnSkative: List<FirstOnSkativeUi>,
        val today: List<SpotSession>,
    )

    init {
        viewModelScope.launch {
            combine(
                container.spots.observeSpot(spotId),
                container.spots.observeFlags(spotId),
                container.scrapbook.observeClaimsAtSpot(spotId),
            ) { spot, flags, claims -> Triple(spot, flags, claims) }
                .flatMapLatest { (spot, flags, claims) ->
                    // A claim's exact spot id, when it has one, beats the
                    // geohash prefix every claim can carry (§4, extended): the
                    // spot id names this exact spot, the prefix only ~5 km
                    // around it. FriendsAtSpot decides which the screen shows.
                    // Both lists go through the report filter (decision 13): Hide takes a
                    // claim out, Blur keeps it with its reason for the row to cover.
                    val atSpot: Flow<List<Pair<RemoteClaim, Verdict>>> =
                        if (spot == null) {
                            flowOf(emptyList())
                        } else {
                            container.reportFilter.filter(container.feed.observeAtSpot(spot.id)) { ReportItems.filterItem(it) }
                        }
                    val prefix = spot?.geohash?.take(SkativeClaim.MAX_GEOHASH_PRECISION)
                    val nearby: Flow<List<Pair<RemoteClaim, Verdict>>> = if (prefix.isNullOrBlank()) {
                        flowOf(emptyList())
                    } else {
                        container.reportFilter.filter(container.feed.observeNear(prefix)) { ReportItems.filterItem(it) }
                    }
                    combine(atSpot, nearby) { judgedAtSpot, judgedNear ->
                        val bySpotId = judgedAtSpot.map { it.first }
                        val verdicts = (judgedAtSpot + judgedNear).associate { (claim, verdict) -> claim.address to verdict }
                        Triple(bySpotId, FriendsAtSpot.choose(bySpotId, judgedNear.map { it.first }), verdicts)
                    }
                        .map { (bySpotId, resolved, verdicts) ->
                            SpotDetailFetch(
                                spot = spot,
                                photos = spot?.photos.orEmpty(),
                                flags = flags,
                                claims = claims,
                                friendsNearby = resolved.claims,
                                friendVerdicts = verdicts,
                                friendsMatchedBySpotId = resolved.matchedBySpotId,
                                // Never `resolved.claims`/`near`: those can be
                                // the 5 km geohash fallback, and "first on
                                // Skative" is a claim about this exact spot,
                                // never about a circle around it (§25e).
                                firstOnSkative = firstOnSkative(claims.map { it.claim }, bySpotId),
                                today = spot?.let { Sessions.today(it, java.time.LocalDate.now()) }.orEmpty(),
                            )
                        }
                }
                .collect { fetch ->
                    // current.copy(...) of only what this emission changes,
                    // not the other way round (small opportunities, review
                    // round 6): the old code built a fresh SpotDetailUiState
                    // here and hand-copied every *other* field off `current`
                    // to preserve it -- 28 of them, by name. Every field was
                    // accounted for on the day that was written; a field
                    // added later and left off that list would be silently
                    // wiped on every spot emission, which a forward copy of
                    // the few fields that actually change cannot do.
                    _state.update { current ->
                        current.copy(
                            loading = false,
                            spot = fetch.spot,
                            photos = fetch.photos,
                            flags = fetch.flags,
                            // The rider's own clips are theirs: not shown logged out.
                            myClaims = if (container.signers.loggedIn) fetch.claims else emptyList(),
                            myStickerPaths = if (container.signers.loggedIn) {
                                fetch.claims.associate { it.claim.id to container.mediaStorage.stickerFile(it.claim.clipId).absolutePath }
                            } else {
                                emptyMap()
                            },
                            friendsNearby = fetch.friendsNearby,
                            friendVerdicts = fetch.friendVerdicts,
                            friendsMatchedBySpotId = fetch.friendsMatchedBySpotId,
                            firstOnSkative = fetch.firstOnSkative,
                            today = fetch.today,
                        )
                    }
                    // Not `fetch.spot?.calendarUrl`: a stranger can set that, and
                    // fetching it on open tells them who looked (M15).
                    loadCalendar(fetch.spot?.let { runCatching { container.spots.fetchableCalendarUrl(it.id) }.getOrNull() })
                }
        }
        refreshHistory()
        observeOwners()
        observeFlagReplies()
        observeBuilderLinks()
        observeCoachLinks()
        observeCoachAttestations()
        observeContactGate()
        observeBrandLinks()
        observeBrandTeam()
        observeSponsorRequests()
        observeBrandClips()
        observeBrandEvents()
        observeEvents()
        viewModelScope.launch {
            _state.update { it.copy(me = container.signers.activePubkey.value.orEmpty().lowercase()) }
        }
    }

    /**
     * Fetches the spot's ICS feed, once per URL.
     *
     * Quiet on every failure: a calendar that will not load leaves the screen
     * without an "Upcoming sessions" section, which is what a park with no
     * calendar looks like anyway. Nothing about a third-party file being down
     * is the rider's problem to dismiss.
     */
    private fun loadCalendar(url: String?) {
        val wanted = url?.trim()?.takeIf { it.isNotEmpty() }
        if (wanted == loadedCalendarUrl) return
        loadedCalendarUrl = wanted
        if (wanted == null) {
            _state.update { it.copy(upcoming = emptyList()) }
            return
        }
        viewModelScope.launch {
            val events = runCatching {
                IcsFeed.upcoming(container.calendars.events(wanted), java.time.Instant.now(), limit = 5)
            }.getOrDefault(emptyList())
            _state.update { it.copy(upcoming = events) }
        }
    }

    /**
     * "First on Skative: <trick> by <rider>, <date>" -- one line per trick,
     * named where the device can name them (§25e).
     *
     * [ownAtSpot] is `myClaims` from the same emission, not a fresh read: the
     * rider's whole claim carries what [FirstOnSkative] needs. [bySpotId] is
     * the exact-match list [FriendsAtSpot] also reads, never the geohash
     * fallback -- see the call site.
     */
    private suspend fun firstOnSkative(
        ownAtSpot: List<Claim>,
        bySpotId: List<RemoteClaim>,
    ): List<FirstOnSkativeUi> {
        val me = container.signers.activePubkey.value.orEmpty().lowercase()
        // A rider's own Public claim can echo back as a remote row too
        // (RemoteClaimDao.observeAtSpot's allow-list is "me or a friend") --
        // FirstOnSkative drops it there so the own side is what wins.
        val entries = FirstOnSkative.choose(ownAtSpot, bySpotId, me)
        if (entries.isEmpty()) return emptyList()
        val known = runCatching { container.friends.friends() }.getOrDefault(emptyList())
        return entries.map { entry ->
            FirstOnSkativeUi(
                sportId = entry.sportId,
                trickId = entry.trickId,
                label = entry.label,
                riderName = when {
                    entry.riderPubkey == null -> "you"
                    else -> known.firstOrNull { it.pubkey.equals(entry.riderPubkey, ignoreCase = true) }
                        ?.displayName
                        ?: shortKey(entry.riderPubkey)
                },
                date = entry.date,
            )
        }
    }

    /**
     * Who owns this spot, named where the device can name them.
     *
     * A friend gets their display name, the rider gets "you", and anybody else
     * gets a short key -- which is honest: the app knows the key is verified
     * against a domain, and knows nothing at all about whose face is behind it.
     */
    private fun observeOwners() {
        viewModelScope.launch {
            container.spots.observeOwners(spotId).collect { owners ->
                val me = container.signers.activePubkey.value.orEmpty().lowercase()
                val known = runCatching { container.friends.friends() }.getOrDefault(emptyList())
                _state.update { state ->
                    state.copy(
                        owners = owners.map { owner ->
                            SpotOwnerUi(
                                owner = owner,
                                name = when {
                                    owner.pubkey.equals(me, ignoreCase = true) -> "you"
                                    else -> known.firstOrNull { it.pubkey.equals(owner.pubkey, ignoreCase = true) }
                                        ?.displayName
                                        ?: shortKey(owner.pubkey)
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    /**
     * Both directions of the builder link (§13).
     *
     * A park shows who built it; a builder shows what it has built. Exactly
     * one of the two is ever populated for a given record, and both come out
     * of one scan of the directory -- see [SpotsRepository.observeBuilderLinks].
     */
    private fun observeBuilderLinks() {
        viewModelScope.launch {
            container.spots.observeBuilderLinks(spotId).collect { links ->
                _state.update { it.copy(builtBy = links.builtBy, builtParks = links.builtParks) }
            }
        }
    }

    /**
     * §21d's attestations, and the ownership table they are judged against.
     *
     * Both in one collector, because every rule that reads one reads the
     * other: an attestation from a pubkey that is not a verified owner of the
     * spot it names says nothing, and which pubkeys those are changes as
     * claims land.
     */
    private fun observeCoachAttestations() {
        viewModelScope.launch {
            combine(
                container.coaches.observeAttestations(),
                container.spots.observeOwnersBySpot(),
                container.spots.observeSpots(),
            ) { attestations, owners, directory -> Triple(attestations, owners, directory) }
                .collect { (attestations, owners, directory) ->
                    val me = container.signers.activePubkey.value.orEmpty().lowercase()
                    val mine = directory.filter { spot ->
                        owners[spot.id].orEmpty().any { it.equals(me, ignoreCase = true) }
                    }
                    _state.update {
                        it.copy(
                            coachAttestations = attestations,
                            ownersBySpot = owners,
                            myOwnedSpots = mine,
                            directory = directory,
                            saidCoachedMeAt = attestations
                                .filter { attestation ->
                                    attestation.type == dev.forgesworn.skative.core.CoachAttestationTypes.COACHED_BY &&
                                        attestation.issuerPubkey.equals(me, ignoreCase = true)
                                }
                                .mapNotNull { attestation -> attestation.spotId }
                                .toSet(),
                        )
                    }
                }
        }
    }

    /**
     * Whether a coach's contact link may be put in front of this identity
     * (§21c).
     *
     * A guardian's autonomy stage is the only thing that closes it -- a rider
     * who has turned the open feed off has said nothing about coaching -- and
     * that distinction lives in [dev.forgesworn.skative.data.FeedGateway].
     */
    private fun observeContactGate() {
        viewModelScope.launch {
            container.feedGate.coachContact.collect { allowed ->
                _state.update { it.copy(contactAllowed = allowed) }
            }
        }
    }

    /**
     * A venue's verified owner saying a coach works there (§21d).
     *
     * The repository refuses this from anyone who is not a verified owner of
     * that spot, so the failure a rider can see here is the honest one rather
     * than a record nobody would believe.
     */
    fun attestCoachesHere(coachPubkey: String, spotId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            val outcome = runCatching { container.coaches.attestCoachesAt(coachPubkey, spotId) }
            _state.update {
                it.copy(
                    busy = false,
                    message = outcome.fold(
                        onSuccess = { _ -> "Said so. It shows on their listing as attested by the venue." },
                        onFailure = { failure -> failure.message ?: "That could not be sent." },
                    ),
                )
            }
        }
    }

    /** A rider saying this coach coached them, at a spot (§21d). */
    fun sayCoachedMe(coachPubkey: String, spotId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            val outcome = runCatching { container.coaches.attestCoachedBy(coachPubkey, spotId) }
            _state.update {
                it.copy(
                    busy = false,
                    message = outcome.fold(
                        onSuccess = { _ -> "Thanks. It counts towards how many riders say so." },
                        onFailure = { failure -> failure.message ?: "That could not be sent." },
                    ),
                )
            }
        }
    }

    /**
     * Both directions of the coach link (§21a).
     *
     * A coach shows the spots they cover; a spot shows the coaches who say
     * they work there. Exactly one of the two is ever populated, and both come
     * out of one scan of the directory -- see
     * [dev.forgesworn.skative.data.SpotsRepository.observeCoachLinks].
     */
    private fun observeCoachLinks() {
        viewModelScope.launch {
            container.spots.observeCoachLinks(spotId).collect { links ->
                _state.update { it.copy(coachCovers = links.covers, coachesHere = links.coachesHere) }
            }
        }
    }

    /**
     * What is on at this spot (§13).
     *
     * Grouped and partitioned by [EventListing] in the reader's own zone, the
     * same way the Events tab does it, so "today" means the same thing on both
     * screens.
     */
    private fun observeEvents() {
        viewModelScope.launch {
            combine(
                container.events.observeAtSpot(spotId),
                container.events.observeAllAttendance(),
                container.mutes.observeMuted(),
            ) { all, attendance, muted ->
                // The rider's NIP-51 mutes apply to events too (review M16).
                val events = dev.forgesworn.skative.ui.events.EventTrust.withoutMuted(all, muted)
                EventListing.of(events, java.time.Instant.now(), java.time.ZoneId.systemDefault()) to attendance
            }.collect { (listing, attendance) ->
                _state.update { it.copy(events = listing, eventAttendance = attendance) }
            }
        }
    }

    /**
     * Both directions of §17's `carries` link, and the brand's own word about
     * its stockists.
     *
     * The rider's geohash is read once, here, and only if the permission has
     * *already* been granted -- opening a brand page is not a moment to ask
     * for location, and the answer only decides an order. It is never written
     * anywhere and never leaves this view model, exactly as the Spots tab's is
     * not.
     */
    private fun observeBrandLinks() {
        viewModelScope.launch {
            val here = runCatching {
                if (CoarseLocation.granted(getApplication())) CoarseLocation.geohash(getApplication()) else null
            }.getOrNull()
            container.spots.observeBrandLinks(spotId, here).collect { links ->
                _state.update { it.copy(carries = links.carries, stockedBy = links.stockedBy) }
            }
        }
        // The `stockists` a claimed brand's own domain names, resolved against
        // the directory. A cache read, never a fetch from a screen: §17 has
        // the file re-read daily by SponsorshipSync, and this shows whatever
        // that last brought back.
        viewModelScope.launch {
            combine(
                container.sponsorships.observeVerifiedStockists(spotId),
                container.spots.observeSpots(),
            ) { ids, spots ->
                val byId = spots.associateBy { it.id.lowercase() }
                // The ids come out of a brand's own well-known file, so
                // nothing stops it naming the same shop twice; one shop is one
                // row, and two rows for it would be two lazy items under one
                // key.
                ids.mapNotNull { byId[it.trim().lowercase()] }.distinctBy { it.id }
            }.collect { stockists ->
                _state.update { it.copy(verifiedStockists = stockists) }
            }
        }
    }

    /**
     * The brand's team (§17).
     *
     * Read straight off the resolved rows, which is the point: nothing on
     * this screen re-decides who rides for whom, so a rider cannot appear
     * here by saying so. Named where this device can name them -- the rider
     * themselves, then a friend's display name, then a short key, which is
     * honest about knowing the sponsorship is proved and nothing about whose
     * face is behind the key.
     */
    private fun observeBrandTeam() {
        viewModelScope.launch {
            container.sponsorships.observeTeam(spotId).collect { rows ->
                val me = container.signers.activePubkey.value.orEmpty().lowercase()
                val known = runCatching { container.friends.friends() }.getOrDefault(emptyList())
                _state.update { state ->
                    state.copy(
                        team = rows.map { row ->
                            BrandTeamUi(
                                pubkey = row.riderPubkey,
                                name = when {
                                    row.riderPubkey.equals(me, ignoreCase = true) -> "you"
                                    else -> known.firstOrNull { it.pubkey.equals(row.riderPubkey, ignoreCase = true) }
                                        ?.displayName
                                        ?: shortKey(row.riderPubkey)
                                },
                                level = row.level,
                                since = row.since,
                                proof = row.proof,
                            )
                        },
                    )
                }
            }
        }
    }

    /**
     * The clips tagged with this brand, and the riders pushing it (§17).
     *
     * Three sources in one pass, and the visibility rule is simply that this
     * is what the device already holds: the rider's own scrapbook, the
     * friends' claims that were shared with them, and the open feed's rows.
     * Nothing is fetched to fill this section -- a brand page does not go
     * asking relays for clips the rider was not shown.
     *
     * "Riders pushing" is deliberately the **public** feed only, as §17 says.
     * Ranking friends by how often they tag a brand would publish a pattern
     * in clips that were shared privately, to a page anybody can open.
     */
    private fun observeBrandClips() {
        viewModelScope.launch {
            combine(
                container.scrapbook.observeAllClaims(),
                // Each of the three sources goes through the report filter (decision 13):
                // Hide drops a clip, Blur keeps it for its thumbnail to be covered.
                container.friends.observeFriends().flatMapLatest { roster ->
                    container.reportFilter.filter(
                        container.database.remoteClaimDao().observeTaggedWithBrandForContacts(roster.map { it.pubkey }, container.signers.activePubkey.value.orEmpty(), spotId),
                    ) { row -> FilterItem(ReportItems.key(row.address, null) ?: row.address, row.authorPubkey, row.contentWarningU18) }
                },
                combine(container.feedAccess, container.mutes.observeMuted()) { access, muted ->
                    access?.isOpen to muted
                }.flatMapLatest { (open, muted) ->
                    if (open != true) kotlinx.coroutines.flow.flowOf(emptyList())
                    else container.reportFilter.filter(container.everyoneFeed.observeBrand(spotId, muted)) { ReportItems.filterItem(it) }
                },
                container.database.profileDao().observeAll(),
                container.friends.observeFriends().flatMapLatest { roster ->
                    // A friend's train is keyed by its clip's blob hash, as in the Friends feed.
                    container.reportFilter.filter(
                        container.database.remoteTrainDao().observeTaggedWithBrandForContacts(roster.map { it.pubkey }, spotId),
                    ) { row -> FilterItem(row.clipHash.lowercase(), row.authorPubkey) }
                },
            ) { mine, judgedFriends, judgedFeed, profiles, judgedTrains ->
                val feed = judgedFeed.map { it.first }
                val ours = mine
                    .filter { detail -> detail.claim.brandIds.any { it.equals(spotId, ignoreCase = true) } }
                    .map { detail ->
                        BrandClipUi(
                            key = "mine-${detail.claim.id}",
                            title = detail.claim.label,
                            localPath = detail.clip?.thumbnailPath,
                            source = BrandClipUi.Source.MINE,
                            open = PlayerDeck.clip(detail.claim.id),
                        )
                    }
                val theirs = judgedFriends.map { (row, verdict) ->
                    BrandClipUi(
                        key = "friend-${row.address}",
                        title = row.label ?: row.trickId,
                        imageUrl = row.imageUrl?.takeIf { row.contentKeyHex == null },
                        authorPubkey = row.authorPubkey,
                        source = BrandClipUi.Source.FRIEND,
                        flag = ClipFlag(ReportItems.key(row.address, null) ?: row.address, verdict, row.contentWarningU18),
                        open = PlayerDeck.friends(row.address),
                    )
                }
                // §15: a friend's Friends train tagged with this brand. Its
                // sticker is encrypted, so no url, as for a keyed claim above.
                val runs = judgedTrains.map { (row, verdict) ->
                    BrandClipUi(
                        key = "train-${row.id}",
                        title = row.title,
                        authorPubkey = row.authorPubkey,
                        source = BrandClipUi.Source.FRIEND,
                        flag = ClipFlag(row.clipHash.lowercase(), verdict),
                    )
                }
                val open = judgedFeed.map { (row, verdict) ->
                    BrandClipUi(
                        key = "feed-${row.id}",
                        title = row.title.ifBlank { "Untitled clip" },
                        imageUrl = row.imageUrl,
                        authorPubkey = row.authorPubkey,
                        source = BrandClipUi.Source.FEED,
                        open = row.videoUrl?.takeIf { it.isNotBlank() }?.let { PlayerDeck.publicClip(row.id) },
                        flag = ClipFlag(ReportItems.key(row), verdict, row.contentWarningU18),
                    )
                }
                val names = profiles.associate { it.pubkey to it.displayName }
                val riders = feed
                    .groupingBy { it.authorPubkey }
                    .eachCount()
                    .map { (pubkey, count) ->
                        BrandRiderUi(
                            pubkey = pubkey,
                            name = names[pubkey]?.takeIf { it.isNotBlank() } ?: shortKey(pubkey),
                            clips = count,
                        )
                    }
                    .sortedWith(compareByDescending<BrandRiderUi> { it.clips }.thenBy { it.name.lowercase() })
                    .take(RIDERS_PUSHING_LIMIT)
                (ours + theirs + runs + open) to riders
            }.collect { (clips, riders) ->
                _state.update { it.copy(taggedClips = clips, ridersPushing = riders) }
            }
        }
    }

    /** The asks a brand's owner has received, newest first (§17). */
    private fun observeSponsorRequests() {
        viewModelScope.launch {
            container.sponsorships.observeRequests(spotId).collect { rows ->
                _state.update { it.copy(requests = rows) }
            }
        }
    }

    /**
     * Says yes: publishes the brand's own attestation about the rider (§17).
     *
     * This is the event that actually puts somebody on a team, and it is
     * signed by the owner because that is the only thing another device will
     * believe. The request row is marked approved locally so the list stops
     * offering it, whatever the relays do next.
     */
    fun approveRequest(id: String, level: String?) {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = runCatching {
                val request = container.sponsorships.request(id) ?: error("that request is gone")
                // Checked again here, not only in the row that drew the
                // button: the inbox survives an identity switch on disk, and
                // §17's one sentence is that only a brand says who rides for
                // it.
                val me = container.signers.activePubkey.value.orEmpty().lowercase()
                val owners = container.spots.owners(request.brandId).map { it.pubkey.lowercase() }
                if (me.isBlank() || me !in owners) error("only this brand's owner can approve that")
                container.publisher.publishSponsorAttestation(
                    brandId = request.brandId,
                    riderPubkey = request.riderPubkey,
                    level = level,
                    ownerPubkey = me,
                )
                container.outbox.kick()
                container.sponsorships.setRequestState(id, SponsorshipRepository.STATE_APPROVED)
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (outcome.isSuccess) {
                        "Queued. They appear on your team once it reaches a relay."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That could not be approved."
                    },
                )
            }
        }
    }

    /**
     * Says nothing.
     *
     * Ignoring publishes no event at all: §17's request is private, so a
     * refusal is private too, and a rider who is told nothing has not been
     * told no in public.
     */
    fun ignoreRequest(id: String) {
        viewModelScope.launch {
            runCatching { container.sponsorships.setRequestState(id, SponsorshipRepository.STATE_IGNORED) }
        }
    }

    /**
     * What this brand has announced (§17).
     *
     * A brand is a key: its events are the ones its **verified owner**
     * published, so an unclaimed listing has none however many jams name it in
     * their titles.
     */
    private fun observeBrandEvents() {
        viewModelScope.launch {
            container.spots.observeOwners(spotId)
                .flatMapLatest { owners -> container.events.observeByAuthors(owners.map { it.pubkey }) }
                .collect { events ->
                    _state.update {
                        it.copy(
                            brandEvents = EventListing.of(
                                events,
                                java.time.Instant.now(),
                                java.time.ZoneId.systemDefault(),
                            ),
                        )
                    }
                }
        }
    }

    private fun observeFlagReplies() {
        viewModelScope.launch {
            container.spots.observeFlagReplies(spotId).collect { replies ->
                _state.update { it.copy(flagReplies = replies) }
            }
        }
    }

    /** An owner's answer to a flag (§12). Only useful on a flag that has been published. */
    fun replyToFlag(flagEventId: String, note: String) {
        viewModelScope.launch {
            val outcome = runCatching { container.spots.replyToFlag(spotId, flagEventId, note) }
            _state.update {
                it.copy(
                    message = if (outcome.isSuccess) {
                        "Reply saved. It goes out with the next publish."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That reply could not be saved."
                    },
                )
            }
        }
    }

    fun refreshHistory() {
        viewModelScope.launch {
            val history = container.spots.history(spotId).map {
                SpotHistoryUi(
                    author = it.author,
                    tier = it.tier,
                    name = it.spot.name,
                    createdAt = it.createdAt,
                )
            }
            _state.update {
                it.copy(history = history, hasOwnRecord = runCatching { container.spots.hasOwnRecord(spotId) }.getOrDefault(false))
            }
        }
    }

    /** Takes back the rider's own published record. Their local copy of the spot stays. */
    fun withdrawRecord() {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = runCatching { container.spots.withdrawRecord(spotId) }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (outcome.isSuccess) {
                        "The relays have been asked to drop your record. Your own copy stays."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That could not be withdrawn."
                    },
                )
            }
            refreshHistory()
        }
    }

    /** Takes back one of the rider's own flags. */
    fun removeFlag(flagId: String) {
        viewModelScope.launch {
            runCatching { container.spots.removeFlag(flagId) }
            _state.update { it.copy(message = "Flag withdrawn.") }
        }
    }

    fun flag(reason: SpotFlagReason, note: String) {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = runCatching { container.spots.flag(spotId, reason, note.trim()) }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (outcome.isSuccess) {
                        "Flagged. It goes out to the relays next time you have signal."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That flag could not be saved."
                    },
                )
            }
        }
    }

    /**
     * Copies the picked image into the app's cache and queues the upload.
     *
     * Copied rather than referenced, because a photo-picker URI stops
     * resolving once the picker session ends and the outbox may not run for
     * hours.
     */
    fun addPhoto(uri: Uri) {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = runCatching {
                val file = withContext(Dispatchers.IO) {
                    val destination = File(container.storage.cacheDir, "spot-photos").apply { mkdirs() }
                        .resolve("${UUID.randomUUID()}.jpg")
                    getApplication<Application>().contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input) { "that image could not be opened" }
                        destination.outputStream().use { output -> input.copyTo(output) }
                    }
                    destination
                }
                container.spots.addPhoto(spotId, file)
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = if (outcome.isSuccess) {
                        "Photo queued. It uploads in the clear — a park is a public place."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That photo could not be queued."
                    },
                )
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        /** As many riders as a brand's page should rank: a leaderboard, not a census. */
        private const val RIDERS_PUSHING_LIMIT = 12

        fun factory(application: Application, spotId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SpotDetailViewModel(application, spotId) as T
            }
    }
}
