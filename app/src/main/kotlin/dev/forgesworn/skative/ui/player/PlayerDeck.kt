package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.ui.feed.FeedShelves
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.search.SearchShelves
import dev.forgesworn.skative.ui.spots.SpotShelves
import dev.forgesworn.skative.ui.timeline.TimelineShelves
import dev.forgesworn.skative.ui.trick.TrickShelves

/**
 * Which pile of clips the player is paging through (decisions-v0.2 §20b).
 *
 * A **deck** is an ordered list of clips and a start index, and every
 * thumbnail in the app opens the player on the deck it belongs to. What
 * travels through navigation is not the list -- a route argument is a string
 * in a back stack that outlives the process, and a list of claim ids in one
 * would be stale the moment a clip is deleted -- but this descriptor: what
 * kind of pile, which one, and which clip was tapped. [DeckResolver] turns it
 * back into clips from the database each time, so the deck is always what the
 * scrapbook says it is now.
 */
enum class DeckKind(val routeValue: String) {
    /** Every clip of one trick variant, newest first: the trick's history. */
    VARIANT("variant"),

    /** One session, in the order it was filmed. */
    SESSION("session"),

    /** Every clip the rider has assigned to one spot, newest first. */
    SPOT("spot"),

    /**
     * A sport's clips that name no spot at all, newest first.
     *
     * The other side of §20c's map: the pins are the clips it can place, and
     * this is the chip that opens the ones it cannot. Keyed by sport, because
     * the Bag it is opened from is.
     */
    NO_SPOT("no-spot"),

    /** One day of the Timeline, newest first. */
    DAY("day"),

    /** A sport's Fails & Bails section: both not-landed outcomes (§20a). */
    BAILS("bails"),

    /** A sport's Sketchy section: its own row, beside Bails (§30). */
    SKETCHY("sketchy"),

    /** A sport's newest clips, which is what the Bag's top row shows. */
    RECENT("recent"),

    /**
     * The Bag, as rows (navigation overhaul §3): keyed by sport, with the
     * route's `shelf` naming the row that was tapped. The rows are
     * [dev.forgesworn.skative.ui.home.BagShelves.shelves], the same function
     * the Bag draws them with. [RECENT], [BAILS] and [SKETCHY] are what the
     * Bag opened before rows, and still resolve for an old back stack.
     */
    BAG("bag"),

    /**
     * One clip on its own.
     *
     * The honest answer where a thumbnail belongs to no pile the player can
     * rebuild -- a search result, a train's "open clip" -- rather than a deck
     * invented on the spot that would page the rider somewhere they never
     * asked to go.
     */
    CLIP("clip"),

    /**
     * Friends' clips: the ones shared with this rider, newest first (§20b).
     *
     * Not the rider's own scrapbook at all -- these are `remote_claims`, and
     * each one is a blob that has to be fetched and decrypted before there is
     * anything to play. Keyed by the author's pubkey, or [ALL] for the whole
     * Friends feed.
     */
    FRIENDS("friends"),

    /**
     * The Everyone feed, newest first (§14, §20b).
     *
     * Streamed from each event's own `imeta` url and never written to the
     * scrapbook. Keyed by the feed chip that was showing, so the deck the
     * rider pages through is the list they were looking at rather than a
     * different one that happens to contain the clip they tapped.
     */
    EVERYONE("everyone"),

    /** One cached public event opened from a brand page. */
    PUBLIC_CLIP("public-clip"),

    /**
     * The Feed tab's Friends feed, as its rows of days (navigation overhaul
     * §3): keyed by the chip that was showing ([dev.forgesworn.skative.ui.feed.FeedChip]'s
     * name), with the route's `shelf` naming the day row that was tapped. The
     * rows are [dev.forgesworn.skative.ui.feed.FeedShelves.friends], the same
     * function the Feed tab draws them with. [FRIENDS] keyed [PlayerDeck.ALL]
     * is what the feed opened before rows, and resolves as this.
     */
    FEED("feed"),

    /**
     * The Timeline, as rows (navigation overhaul §3): one row per session,
     * newest first. Keyed by the filters the Timeline was showing
     * ([dev.forgesworn.skative.ui.timeline.TimelineShelves.Scope.key]), with
     * the route's `shelf` naming the session row that was tapped. The rows are
     * [dev.forgesworn.skative.ui.timeline.TimelineShelves.rows], the same
     * function the Timeline draws them with. [SESSION] and [DAY] are what the
     * Timeline opened before rows, and still resolve for an old back stack.
     */
    TIMELINE("timeline"),

    /**
     * The trick page, as rows (navigation overhaul §3): keyed by the sport and
     * trick ([dev.forgesworn.skative.ui.trick.TrickShelves.key]), with the
     * route's `shelf` naming the row that was tapped -- a variant, or the
     * clip history. The rows are [dev.forgesworn.skative.ui.trick.TrickShelves.shelves],
     * the same function the page draws them with. [VARIANT] is one variant's
     * clips, which "N more of this trick" opens.
     */
    TRICK("trick"),

    /**
     * Search's "Your clips" row (navigation overhaul §3): keyed by the query,
     * so the player finds the clips the search found. The row is
     * [dev.forgesworn.skative.ui.search.SearchShelves], the same function the
     * Search screen draws it with. A [CLIP] deck of the [ClipOrigin.SEARCH]
     * origin is what a search result opened before rows.
     */
    SEARCH("search"),
    ;

    /** Whether this deck's clips belong to somebody else. */
    val isRemote: Boolean get() = this == FRIENDS || this == EVERYONE || this == FEED

    companion object {
        fun fromRoute(value: String?): DeckKind? = entries.firstOrNull { it.routeValue == value }
    }
}

/**
 * Where a deck of one came from (§3's "single clip" origin), carried in the
 * route's `shelf` so the player's crumb can say so. An id, never display text:
 * the words are the player's to choose.
 */
enum class ClipOrigin(val id: String) {
    TRAIN("train"),
    LINE("line"),
    GAME("game"),
    SEARCH("search"),
    ;

    companion object {
        fun fromId(id: String?): ClipOrigin? = entries.firstOrNull { it.id == id }
    }
}

/**
 * A deck descriptor: the kind of pile (the origin), which one, the row that
 * was tapped and the clip that was tapped (navigation overhaul §2).
 *
 * [shelf] is null on every route built before rows, and on an origin with one
 * row: the player then opens the first row holding [startId].
 */
data class PlayerDeck(val kind: DeckKind, val key: String, val startId: String, val shelf: String? = null) {
    companion object {
        /**
         * The deck a player route's arguments name, or null for a kind this
         * build does not know. Either player pattern ([SkativeDestinations.PLAYER_ROUTES]):
         * the 0.4.3 one has no [shelf], which is the same as none. A missing
         * start is the key, as it always was.
         */
        fun fromRoute(kind: String?, key: String?, start: String?, shelf: String?): PlayerDeck? {
            val deckKind = DeckKind.fromRoute(kind) ?: return null
            val deckKey = key.orEmpty()
            return PlayerDeck(deckKind, deckKey, start?.takeIf { it.isNotBlank() } ?: deckKey, shelf?.takeIf { it.isNotBlank() })
        }

        fun variant(variantKey: String, startId: String) = PlayerDeck(DeckKind.VARIANT, variantKey, startId)

        fun session(sessionId: String, startId: String) = PlayerDeck(DeckKind.SESSION, sessionId, startId)

        fun spot(spotId: String, startId: String) = PlayerDeck(DeckKind.SPOT, spotId, startId)

        fun noSpot(sportId: String, startId: String) = PlayerDeck(DeckKind.NO_SPOT, sportId, startId)

        fun day(date: String, startId: String) = PlayerDeck(DeckKind.DAY, date, startId)

        /** Search's row of clips for [query], opening on [startId]. */
        fun search(query: String, startId: String) = PlayerDeck(DeckKind.SEARCH, query, startId, SearchShelves.CLIPS)

        /** The trick page's rows, opening on [startId] in the row [shelfId] (a variant's row id, or the history). */
        fun trick(sport: dev.forgesworn.skative.core.Sport, trickId: String, shelfId: String, startId: String) =
            PlayerDeck(DeckKind.TRICK, TrickShelves.key(sport, trickId), startId, shelfId)

        /** The Timeline's session rows under one set of filters, opening on [startId] in the row [shelfId]. */
        fun timeline(scopeKey: String, shelfId: String, startId: String) =
            PlayerDeck(DeckKind.TIMELINE, scopeKey, startId, shelfId)

        fun bails(sportId: String, startId: String) = PlayerDeck(DeckKind.BAILS, sportId, startId)

        fun sketchy(sportId: String, startId: String) = PlayerDeck(DeckKind.SKETCHY, sportId, startId)

        fun recent(sportId: String, startId: String) = PlayerDeck(DeckKind.RECENT, sportId, startId)

        /** The Bag's rows for one sport, opening on [startId] in the row [shelfId]. */
        fun bag(sportId: String, shelfId: String, startId: String) =
            PlayerDeck(DeckKind.BAG, sportId, startId, shelfId)

        /**
         * The Bag map's sheet for one spot: that sport's clips there, as the
         * sheet lists them, and only the fails and bails when the map's chip
         * says so. The spot page's own deck is [spot], with no row.
         */
        fun mapSpot(spotId: String, sportId: String, startId: String, failsAndBailsOnly: Boolean = false) =
            PlayerDeck(
                DeckKind.SPOT,
                spotId,
                startId,
                MAP_SHELF_PREFIX + sportId + if (failsAndBailsOnly) MAP_BAILS_SUFFIX else "",
            )

        fun publicClip(eventId: String) = PlayerDeck(DeckKind.PUBLIC_CLIP, eventId, eventId)

        fun clip(claimId: String, origin: ClipOrigin? = null) =
            PlayerDeck(DeckKind.CLIP, claimId, claimId, origin?.id)

        /**
         * A friend's clip, from outside the Feed tab (a game's move, a
         * notification): the Feed origin at that clip when the feed holds it,
         * else that clip on its own (navigation overhaul §3).
         */
        fun friends(startAddress: String) = feed(dev.forgesworn.skative.ui.feed.FeedChip.ALL, null, startAddress)

        /** The Feed tab's Friends feed under one chip, opening on [startAddress] in the day row [dayId]. */
        fun feed(chip: dev.forgesworn.skative.ui.feed.FeedChip, dayId: String?, startAddress: String) =
            PlayerDeck(DeckKind.FEED, chip.name, startAddress, dayId)

        /**
         * One author's clips, opening on one of them.
         *
         * The deck behind a friend's own page, and behind "View claim" on a
         * clip in the Everyone feed: a stranger's claim is fetched into
         * `remote_claims` when it is opened, so the honest pile it belongs to
         * is that author's, not the Friends feed it was never in.
         */
        fun friendsOf(pubkey: String, startAddress: String) =
            PlayerDeck(DeckKind.FRIENDS, pubkey.lowercase(), startAddress)

        /**
         * The Everyone feed as one chip is showing it, opening on one event in
         * the day row [dayId].
         *
         * [limit] is how much of the feed the screen had paged in ("Load
         * older" grows it), so the player's rows are the screen's rows rather
         * than the first page of them. Carried after the chip, `BAILS:60`,
         * and only past the first page: a key with no limit is the chip alone,
         * as every route before rows was.
         */
        fun everyone(chip: String, startEventId: String, dayId: String? = null, limit: Int? = null) =
            PlayerDeck(
                DeckKind.EVERYONE,
                chip + (limit?.takeIf { it > EVERYONE_PAGE }?.let { ":$it" } ?: ""),
                startEventId,
                dayId,
            )

        /** The Everyone feed's first page: as much as a deck reads when its key names no more. */
        const val EVERYONE_PAGE: Int = 30

        /** The most an Everyone key may ask for, whatever a route says: a route is untrusted input. */
        const val EVERYONE_MAX: Int = 600

        /** The key that means "not filtered to one author or one chip". */
        const val ALL: String = "all"

        /** A [DeckKind.SPOT] row opened from the Bag map: `map:<sport>`, then `:bails` under the chip. */
        const val MAP_SHELF_PREFIX: String = "map:"
        const val MAP_BAILS_SUFFIX: String = ":bails"
    }

    /** Whether this spot deck was opened from the Bag map's sheet rather than the spot's own page. */
    val fromBagMap: Boolean get() = kind == DeckKind.SPOT && shelf?.startsWith(MAP_SHELF_PREFIX) == true

    /** The sport a Bag map row is limited to, or null. */
    val mapSport: String?
        get() = if (fromBagMap) shelf!!.removePrefix(MAP_SHELF_PREFIX).removeSuffix(MAP_BAILS_SUFFIX) else null

    val mapFailsAndBailsOnly: Boolean get() = fromBagMap && shelf!!.endsWith(MAP_BAILS_SUFFIX)

    /** The Feed tab's Friends feed: [DeckKind.FEED], or the [DeckKind.FRIENDS] `all` of a route from before rows. */
    val isFeed: Boolean get() = kind == DeckKind.FEED || (kind == DeckKind.FRIENDS && key.equals(ALL, ignoreCase = true))

    /** The chip a feed deck was opened under. */
    val feedChip: dev.forgesworn.skative.ui.feed.FeedChip
        get() = dev.forgesworn.skative.ui.feed.FeedChip.fromKey(key)

    /** How much of the Everyone feed this deck reads: the screen's page when the key says, else the first page. */
    val everyoneLimit: Int
        get() = key.substringAfter(':', "").toIntOrNull()?.coerceIn(EVERYONE_PAGE, EVERYONE_MAX) ?: EVERYONE_PAGE
}

/** The nav route that opens the player on this deck. */
fun PlayerDeck.route(): String =
    dev.forgesworn.skative.ui.nav.SkativeDestinations.player(kind.routeValue, key, startId, shelf)

/**
 * The deck a descriptor names, and where in it to start.
 *
 * Pure, over the claim list the app already has, so the ordering rules are
 * readable and testable without a database or a screen -- the same reason
 * `BagSections` and `ProgressionRules` are pure. The orders are not arbitrary:
 * a session plays forwards, because that is the order it happened in and a
 * line makes no sense backwards; everything else is newest first, because
 * every other pile in the app is.
 */
object DeckResolver {

    fun resolve(deck: PlayerDeck, claims: List<ClaimDetail>): List<ClaimDetail> = when (deck.kind) {
        DeckKind.VARIANT -> claims
            .filter { it.claim.variantKey.storageKey() == deck.key }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.SESSION -> claims
            .filter { it.claim.sessionId == deck.key }
            .sortedBy { it.claim.performedAt }
        DeckKind.SPOT -> claims
            .filter { it.claim.spotId == deck.key }
            // From the Bag map, the sheet's clips: one sport's, and only the
            // fails and bails while the map's chip is on.
            .filter { detail -> deck.mapSport?.let { detail.claim.sport.id == it } ?: true }
            .filter { !deck.mapFailsAndBailsOnly || it.claim.outcome.isFailOrBail }
            .sortedWith(BagShelves.NEWEST_FIRST)
        // "No spot" means the rider never named one. A claim naming a spot
        // this phone has no directory record of is counted on the map's chip,
        // because the map has no coordinate to draw it at -- but it is not
        // this deck: the rider *did* say where they were, and a pile that
        // claimed otherwise would be the app disagreeing with its own tag.
        DeckKind.NO_SPOT -> claims
            .filter { it.claim.sport.id == deck.key && it.claim.spotId.isNullOrBlank() }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.DAY -> claims
            .filter { SessionGrouper.localDate(it.claim.performedAt) == deck.key }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.BAILS -> claims
            // §30: sketchy has its own section and its own deck now, so this
            // asks for bail-or-fail by name rather than `isAttempt`, which
            // would also let a sketchy into a deck its card is never shown in.
            .filter { it.claim.sport.id == deck.key && it.claim.outcome.isFailOrBail }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.SKETCHY -> claims
            .filter { it.claim.sport.id == deck.key && it.claim.outcome == Outcome.SKETCHY }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.RECENT, DeckKind.BAG -> claims
            .filter { it.claim.sport.id == deck.key }
            .sortedByDescending { it.claim.performedAt }
        DeckKind.CLIP -> claims.filter { it.claim.id == deck.key }
        // Every row's clips, in the order the rows come: the flat pile
        // behind the Timeline's session rows.
        DeckKind.TIMELINE -> {
            val byId = claims.associateBy { it.claim.id }
            TimelineShelves.shelves(claims, TimelineShelves.Scope.fromKey(deck.key))
                .flatMap { it.items }.distinct().mapNotNull { byId[it] }
        }
        DeckKind.SEARCH -> {
            val byId = claims.associateBy { it.claim.id }
            SearchShelves.clipResults(claims, deck.key).mapNotNull { byId[it.id] }
        }
        DeckKind.TRICK -> {
            val byId = claims.associateBy { it.claim.id }
            val (sport, trickId) = TrickShelves.parseKey(deck.key) ?: return emptyList()
            TrickShelves.history(TrickShelves.claimsOf(claims, sport, trickId)).map { byId.getValue(it.claim.id) }
        }
        // Somebody else's clips are not in the scrapbook at all: they are
        // resolved by [friends] and [everyone], over the tables they live in.
        DeckKind.FRIENDS, DeckKind.EVERYONE, DeckKind.PUBLIC_CLIP, DeckKind.FEED -> emptyList()
    }

    /**
     * Whether the player's row title and crumb for a rider's own deck read
     * the pile [resolve] gives (its first clip's trick, session or spot).
     * The Bag, the Timeline, the Trick page and Search bring their rows'
     * names with the rows, and resolving their pile as well built the rows a
     * second time on every emission (B2 review P3-6).
     */
    fun labelsReadPile(kind: DeckKind): Boolean =
        kind !in setOf(DeckKind.BAG, DeckKind.TIMELINE, DeckKind.TRICK, DeckKind.SEARCH)

    /**
     * Where to open the deck.
     *
     * A tapped clip that is not in the deck any more -- deleted, re-tagged out
     * of the section, moved to another session while the screen was away --
     * opens at the top rather than at nothing: the rider tapped a pile, and a
     * pile with a missing clip in it is still that pile.
     */
    fun startIndex(deck: List<ClaimDetail>, startId: String): Int =
        deck.indexOfFirst { it.claim.id == startId }.takeIf { it >= 0 } ?: 0

    /**
     * The rows a descriptor names, in screen order, non-empty only
     * (navigation overhaul §2).
     *
     * [DeckKind.BAG] is the Bag's own rows, from the function the Bag draws
     * them with. Every other kind is one row holding exactly the pile [resolve]
     * gives -- same clips, same order -- titled [title]: the origins that are
     * not rows yet open exactly as they did, and an old route still works.
     */
    fun shelves(
        deck: PlayerDeck,
        claims: List<ClaimDetail>,
        bag: BagInputs,
        title: String,
    ): List<Shelf> = when (deck.kind) {
        DeckKind.BAG -> BagShelves.shelves(claims.filter { it.claim.sport.id == deck.key }, bag.settings, bag.titles)
        DeckKind.TIMELINE -> TimelineShelves.shelves(claims, TimelineShelves.Scope.fromKey(deck.key))
        DeckKind.SEARCH -> SearchShelves.shelves(claims, deck.key, title)
        // The Spot page's one row; the Bag map's sheet (a row in the route) stays the plain pile.
        DeckKind.SPOT -> if (deck.fromBagMap) {
            listOf(Shelf(deck.shelf ?: deck.kind.routeValue, title, resolve(deck, claims).map { it.claim.id }))
                .filter { it.items.isNotEmpty() }
        } else {
            SpotShelves.yourClipsHere(claims.filter { it.claim.spotId == deck.key }, title)
        }
        DeckKind.TRICK -> TrickShelves.parseKey(deck.key)?.let { (sport, trickId) ->
            TrickShelves.shelves(
                TrickShelves.claimsOf(claims, sport, trickId),
                bag.settings,
                bag.trick.labels,
                bag.trick.historyTitle,
            )
        }.orEmpty()
        else -> listOf(Shelf(deck.shelf ?: deck.kind.routeValue, title, resolve(deck, claims).map { it.claim.id }))
            .filter { it.items.isNotEmpty() }
    }

    /** What the Bag's rows are computed with: the rider's in-the-bag rule, and the row titles. */
    data class BagInputs(
        val settings: ProgressionSettings,
        val titles: BagShelves.Titles,
        val trick: TrickInputs = TrickInputs(),
    )

    /** What the trick page's rows are named with: its variants' labels, and "Clip history". */
    data class TrickInputs(
        val historyTitle: String = "Clip history",
        val labels: TrickShelves.Labels = TrickShelves.Labels { contextId, _ -> contextId },
    )

    /**
     * The friends' clips a deck names, newest first.
     *
     * Newest first like every other pile in the app, and filtered by author
     * only when the deck names one -- the Friends feed is every friend, a
     * friend's own page is theirs. Pure, over the list the app already
     * observes, so the rule is testable without a relay.
     */
    fun friends(deck: PlayerDeck, claims: List<RemoteClaim>): List<RemoteClaim> =
        claims.filter { deck.isFeed || it.authorPubkey.equals(deck.key, ignoreCase = true) }
            .sortedByDescending { it.createdAt }

    /**
     * A friends' deck's rows, in screen order (navigation overhaul §3): the
     * remote side of [shelves].
     *
     * - **The Feed** ([PlayerDeck.isFeed]): the Feed tab's day rows under the
     *   deck's chip, from the function the tab draws them with -- or the clip
     *   the deck opened on, alone, when no row holds it.
     * - **A friend's page**: its one row, "Recent clips" ([recentTitle]).
     *
     * [feed] is the Friends feed as the screen has it, [opened] the claim the
     * deck opened on if the device has it, and [deck] what [friends] names.
     */
    fun friendShelves(
        deck: PlayerDeck,
        feed: List<RemoteClaim>,
        opened: RemoteClaim?,
        resolved: List<RemoteClaim>,
        calendar: FeedShelves.Calendar,
        titles: FeedShelves.Titles,
        recentTitle: String,
    ): List<Shelf> = if (deck.isFeed) {
        FeedShelves.feedOrigin(feed, deck.feedChip, deck.startId, opened, calendar, titles)
    } else {
        FeedShelves.friendPage(resolved, deck.key, recentTitle)
    }

    /** The Everyone deck's rows: the Feed tab's day rows, over the same page of the same query. */
    fun everyoneShelves(rows: List<PublicFeedEntity>, calendar: FeedShelves.Calendar, titles: FeedShelves.Titles): List<Shelf> =
        FeedShelves.everyone(rows, calendar, titles)

    /**
     * The Everyone feed's clips, newest first.
     *
     * The chip's filtering happens upstream, in the query the feed screen is
     * already running, so what is left here is the order and the rule that a
     * row with nothing playable is not a page: paging onto a black screen with
     * no video in it is worse than the deck being one shorter.
     */
    fun everyone(rows: List<PublicFeedEntity>): List<PublicFeedEntity> =
        rows.filter { !it.videoUrl.isNullOrBlank() }.sortedByDescending { it.createdAt }

    /**
     * Where to open a deck whose pages are named by something other than a
     * claim id -- a claim address, an event id.
     *
     * The same rule [startIndex] applies: a clip that is no longer in the pile
     * opens at the top, because the rider tapped a pile.
     */
    fun startIndexOf(ids: List<String>, startId: String): Int =
        ids.indexOfFirst { it.equals(startId, ignoreCase = true) }.takeIf { it >= 0 } ?: 0

    /**
     * The same trick, elsewhere: the other clips of this clip's variant,
     * newest first, across every spot and session (§20b).
     *
     * What the "N more of this trick" chip counts, and what the Variant
     * origin it opens pages through (navigation overhaul §3). It deliberately
     * spans everything rather than the row on screen -- "the same trick in
     * different places" is the comparison the owner asked for.
     */
    fun sameTrickElsewhere(current: ClaimDetail, claims: List<ClaimDetail>): List<ClaimDetail> {
        val key = current.claim.variantKey.storageKey()
        return claims
            .filter { it.claim.variantKey.storageKey() == key }
            .sortedByDescending { it.claim.performedAt }
    }
}
