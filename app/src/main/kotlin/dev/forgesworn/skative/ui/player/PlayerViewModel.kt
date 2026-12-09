package dev.forgesworn.skative.ui.player

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.data.db.outcome
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.TrainChapters
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ClaimMapping
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.VouchStorage
import dev.forgesworn.skative.ui.feed.FeedChip
import dev.forgesworn.skative.ui.feed.FeedShelves
import dev.forgesworn.skative.ui.trick.TrickShelves
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.core.ProgressionSettings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import java.io.File

/**
 * One page of the player: the clip, and the little that is drawn over it.
 *
 * Everything the overlay says is resolved here rather than on the page,
 * because a page is composed and thrown away as the rider swipes and a
 * catalogue lookup per frame is not a thing to do behind a video.
 *
 * [id] is whatever names this page in its own pile -- a claim id for the
 * rider's own clip, a claim address for a friend's, an event id for the
 * Everyone feed -- and it is the pager's key, so it has to be stable and
 * unique within the deck and nothing more.
 */
data class PlayerClipUi(
    val id: String,
    /** Where the bytes come from: a file, a fetch that has not happened, a stream. */
    val video: PlayerVideo,
    /** Whose sheet a tap on the overlay opens. */
    val sheet: SheetTarget,
    /** The clip's own dimensions, when they were measured: what the surface is fitted to. */
    val width: Int?,
    val height: Int?,
    val title: String,
    val contextName: String,
    val outcome: Outcome,
    val spotName: String?,
    val date: String,
    val filmedByName: String?,
    val vouchCount: Int,
    /**
     * Every clip of this clip's variant, newest first, itself included.
     *
     * What the "N more of this trick" chip counts (§20b); a tap on it opens
     * the Variant origin (navigation overhaul §4). Just this clip on somebody
     * else's deck: "the same trick elsewhere" is a question about the rider's
     * own progression, and their friend's variants are not theirs to page
     * through.
     */
    val sameTrickIds: List<String>,
    /**
     * "SKATE vs Ada, move 3", for a clip that is a move in a game
     * (decisions-v0.2 §19).
     *
     * On the overlay rather than only in the sheet, because a move is an
     * ordinary claim and will turn up in the Bag, the Timeline and the
     * trick's own history among clips that are not moves -- and "why is
     * there a kickflip I do not remember filming" has one answer, which the
     * overlay should give without a tap. Null for every other clip.
     */
    val gameLine: String? = null,
    /** The game the overlay names, so the sheet can go back to it. */
    val gameId: String? = null,
    /**
     * Who is on screen when, for a train (§42): an accepted train claim, or a
     * friend's train. Empty for every other clip, and for an offer from
     * before §42, which plays without banners.
     */
    val chapters: List<ChapterUi> = emptyList(),
    /**
     * The report filter's verdict on somebody else's clip (decision 13): a Blur
     * puts a cover over the video, with the reason and Show. Null on the
     * rider's own clips, which are never filtered for them.
     */
    val flag: dev.forgesworn.skative.ui.common.ClipFlag? = null,
    /**
     * Where playback opens, in the file: the rider's own segment of a whole
     * train they accepted, with the lead-in a tap back on the chapter bar.
     */
    val startAtMs: Long = 0,
    /** The variant this clip is a take of: what the chip opens. Null on somebody else's clip. */
    val variantKey: String? = null,
    /**
     * A still of the clip, as a file path: drawn until the video's first
     * frame, and on a neighbouring row's clip, which holds no player (§4).
     */
    val poster: String? = null,
    val isPart: Boolean = false,
) {
    /** How many *other* clips of this trick there are: the chip's number. */
    val otherClipsOfTrick: Int get() = (sameTrickIds.size - 1).coerceAtLeast(0)
}

data class PlayerUiState(
    val loading: Boolean = true,
    /** Every clip the deck holds, in row order. Empty once every clip in it is gone. */
    val deck: List<PlayerClipUi> = emptyList(),
    /** Where to open within [startShelf], resolved once so a later database write cannot move the page. */
    val startIndex: Int = 0,
    /** Every clip the rows name, by id: what a page is drawn from. */
    val byId: Map<String, PlayerClipUi> = emptyMap(),
    /**
     * The rows, in screen order (navigation overhaul §2). A deck that is one
     * row -- every origin that is not rows yet -- is [deck] as its one row.
     */
    val shelves: List<Shelf> = listOf(Shelf(ONE_ROW, "", deck.map { it.id })).filter { it.items.isNotEmpty() },
    /** The row [startIndex] is in. */
    val startShelf: Int = 0,
    /** The small line over the row's title: where the rows were opened from (§3). */
    val crumb: String = "",
) {
    companion object {
        /** The id of the one row of a deck that has only one. */
        const val ONE_ROW: String = "deck"
    }
}

/**
 * The player's deck, resolved from a descriptor (decisions-v0.2 §20b).
 *
 * The list of clips is never passed through navigation; this rebuilds it from
 * the database every time, so a clip deleted from the sheet leaves the deck
 * underneath the rider rather than playing a file that is gone.
 *
 * Three piles feed it and they live in three different tables -- the rider's
 * scrapbook, their friends' claims, and the open feed's cache -- so the
 * collection is chosen once, here, by the deck's kind. Everything downstream
 * of [PlayerClipUi] is the same for all three, which is what §20b asked for.
 */
class PlayerViewModel(
    application: Application,
    private val deck: PlayerDeck,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val clips = RemoteClipCache(
        cacheDir = File(container.storage.cacheDir, RemoteClipCache.DIRECTORY),
        blossom = container.blossom,
    )

    /**
     * Measures a friend's clip once it is on this device (§20b).
     *
     * A remote claim carries no `dim` on the wire, so a fetched clip had no
     * size to seed the letterbox box with and every one of them drew its first
     * frames stretched down the screen. The file is in the cache by then;
     * reading it is cheaper than showing that.
     */
    private val frames = FrameExtractor.forFiles()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /** Fetches of friends' clips, keyed by claim address, merged into the deck. */
    private val fetches = MutableStateFlow<Map<String, Fetch>>(emptyMap())

    /**
     * Whether the question "is the claim this deck opened on anywhere?" has
     * been answered.
     *
     * False until the claim is found in `remote_claims` or the relay fetch
     * below has finished trying. [RemoteDeckFlow] keeps an empty deck loading
     * until then, because an empty deck is the screen's signal to leave and a
     * relay that has not answered yet is not an answer.
     */
    private val startSettled = MutableStateFlow(false)

    /** Set once, on the first resolution: after that the rider owns the page. */
    private var startResolved = false

    /**
     * Where the rider is in the rows (§2, §4).
     *
     * Held here rather than in the screen so it outlives the screen: the
     * "N more of this trick" chip pushes another player, and Back has to come
     * back to the exact clip it left. Snapshot state rather than a flow, so a
     * swipe's commit and the page offset it resets land in the same frame.
     */
    var cursor: ShelfCursor? by mutableStateOf(null)
        private set

    /** The rider's move; nothing at an edge, because nothing wraps. */
    fun move(move: ShelfMove) {
        cursor = cursor?.move(move)
    }

    /** A new state, and the cursor carried over to its rows. */
    private fun publish(state: PlayerUiState) {
        _state.value = state
        if (state.loading) return
        cursor = cursor?.rebase(state.shelves) ?: ShelfCursor.at(state.shelves, state.startShelf, state.startIndex)
    }

    private val bagTitles = BagShelves.Titles.from(application.resources)

    /** The feed's day rows' words, in the device's own date order (§3). */
    private val dayTitles = FeedShelves.Titles.from(application)

    init {
        when (deck.kind) {
            DeckKind.FRIENDS, DeckKind.FEED -> collectFriends()
            DeckKind.EVERYONE, DeckKind.PUBLIC_CLIP -> collectEveryone()
            else -> collectOwn()
        }
    }

    // ---- the rider's own clips --------------------------------------------

    private fun collectOwn() {
        viewModelScope.launch {
            container.scrapbook.observeAllClaims()
                .combine(container.database.vouchDao().observeAll()) { claims, vouches ->
                    claims to vouches
                }
                // The in-the-bag rule decides which Bag row a variant is in,
                // so the Bag's rows move when the rider changes it.
                .combine(container.progressionPreferences.settings) { (claims, vouches), settings ->
                    Triple(claims, vouches, settings)
                }
                .map { (claims, vouches, settings) -> buildState(claims, vouches, settings) }
                // Off the main thread: a deck is a whole sport, every page is
                // resolved when any claim changes, and the counts below read
                // the database. None of that belongs in a frame.
                .flowOn(Dispatchers.Default)
                .collect { state -> publish(state) }
        }
    }

    private suspend fun buildState(
        claims: List<ClaimDetail>,
        vouches: List<VouchEntity>,
        settings: ProgressionSettings,
    ): PlayerUiState {
        // Grouped once, not per clip: "the same trick elsewhere" asked of
        // every page of a deck of every clip in a sport is a scan and a sort
        // per page, which is the same list sorted a hundred times.
        val byVariant = claims
            .groupBy { it.claim.variantKey.storageKey() }
            .mapValues { (_, group) -> group.sortedByDescending { it.claim.performedAt }.map { it.claim.id } }
        val counts = vouchCounts(claims, vouches)
        // Only for the labels, and only where they read the pile's first
        // clip: an origin whose rows name themselves would otherwise build
        // its rows twice per emission (B2 review P3-6).
        val resolved = if (DeckResolver.labelsReadPile(deck.kind)) DeckResolver.resolve(deck, claims) else emptyList()
        val (title, crumb) = ownLabels(resolved)
        val shelves = DeckResolver.shelves(deck, claims, DeckResolver.BagInputs(settings, bagTitles, trickInputs()), title)
        val byClaim = claims.associateBy { it.claim.id }
        val shown = shelves.flatMap { it.items }.distinct().mapNotNull { byClaim[it] }
        val ui = shown.associate { detail -> detail.claim.id to toUi(detail, byVariant, counts) }
        val (startShelf, startIndex) = startOnce { ShelfCursor.startPosition(shelves, deck.shelf, deck.startId) }
        return PlayerUiState(
            loading = false,
            deck = shown.mapNotNull { ui[it.claim.id] },
            startIndex = startIndex,
            byId = ui,
            shelves = shelves,
            startShelf = startShelf,
            crumb = crumb,
        )
    }

    /** The trick page's row names: the catalogue's words for a variant, and "Clip history". */
    private suspend fun trickInputs(): DeckResolver.TrickInputs {
        val history = getApplication<Application>().getString(dev.forgesworn.skative.R.string.clip_history)
        if (deck.kind != DeckKind.TRICK) return DeckResolver.TrickInputs(historyTitle = history)
        val sport = TrickShelves.parseKey(deck.key)?.first ?: return DeckResolver.TrickInputs(historyTitle = history)
        return DeckResolver.TrickInputs(history, TrickShelves.labels(container.catalogue.catalogue(sport)))
    }

    /**
     * The one row's title and the crumb, for the rider's own decks (§3).
     *
     * The Bag's own rows bring their titles with them; every other origin is
     * one row, named for what it is, under the place it was opened from.
     */
    private suspend fun ownLabels(resolved: List<ClaimDetail>): Pair<String, String> {
        val app = getApplication<Application>()
        val first = resolved.firstOrNull()
        val bagCrumb = app.getString(
            dev.forgesworn.skative.R.string.player_crumb_bag,
            dev.forgesworn.skative.core.Sport.fromIdOrNull(deck.key)?.displayName ?: deck.key,
        )
        val timeline = app.getString(dev.forgesworn.skative.R.string.player_crumb_timeline)
        val bagMap = app.getString(dev.forgesworn.skative.R.string.player_crumb_bag_map)
        return when (deck.kind) {
            DeckKind.BAG -> "" to bagCrumb
            DeckKind.RECENT -> bagTitles.latest to bagCrumb
            DeckKind.BAILS -> bagTitles.bails to bagCrumb
            DeckKind.SKETCHY -> bagTitles.sketchy to bagCrumb
            DeckKind.VARIANT -> {
                // The trick over the variant: "Kickflip", then "Switch · Ledge".
                val catalogue = first?.let { container.catalogue.catalogue(it.claim.sport) }
                val claim = first?.claim
                val label = claim?.let { c ->
                    (c.modifierIds.mapNotNull { catalogue?.modifier(it)?.name } +
                        (catalogue?.context(c.contextId)?.name ?: c.contextId)).joinToString(" · ")
                }.orEmpty()
                label to (claim?.let { catalogue?.trick(it.trickId)?.name ?: it.trickId }.orEmpty())
            }
            DeckKind.SESSION -> listOfNotNull(
                first?.let { SessionGrouper.localDate(it.claim.performedAt) },
                first?.spotLabel,
            ).joinToString(" · ") to timeline
            DeckKind.DAY -> deck.key to timeline
            // The Timeline's rows bring their headings with them.
            DeckKind.TIMELINE -> "" to timeline
            DeckKind.SEARCH -> app.getString(dev.forgesworn.skative.R.string.search_your_clips) to
                app.getString(dev.forgesworn.skative.R.string.player_crumb_search)
            // The trick page's rows bring their labels; the crumb is the trick.
            DeckKind.TRICK -> "" to (TrickShelves.parseKey(deck.key)?.let { (sport, trickId) ->
                container.catalogue.catalogue(sport).trick(trickId)?.name ?: trickId
            } ?: deck.key)
            DeckKind.SPOT -> {
                val name = container.spots.spot(deck.key)?.name ?: first?.spotLabel ?: deck.key
                if (deck.fromBagMap) {
                    name to bagMap
                } else {
                    app.getString(dev.forgesworn.skative.R.string.player_row_your_clips_here) to name
                }
            }
            DeckKind.NO_SPOT -> app.getString(dev.forgesworn.skative.R.string.spot_none) to bagMap
            DeckKind.CLIP -> {
                val title = first?.let { detail ->
                    detail.claim.label.takeIf { it.isNotBlank() }
                        ?: container.catalogue.catalogue(detail.claim.sport).trick(detail.claim.trickId)?.name
                        ?: detail.claim.trickId
                }.orEmpty()
                val crumb = when (ClipOrigin.fromId(deck.shelf)) {
                    ClipOrigin.TRAIN -> app.getString(dev.forgesworn.skative.R.string.player_crumb_train)
                    ClipOrigin.LINE -> app.getString(dev.forgesworn.skative.R.string.player_crumb_line)
                    ClipOrigin.GAME -> app.getString(
                        dev.forgesworn.skative.R.string.player_crumb_game,
                        first?.let { GameWords.forSport(it.claim.sport) } ?: "SKATE",
                    )
                    ClipOrigin.SEARCH -> app.getString(dev.forgesworn.skative.R.string.player_crumb_search)
                    null -> app.getString(dev.forgesworn.skative.R.string.player_crumb_clip)
                }
                title to crumb
            }
            DeckKind.FRIENDS, DeckKind.EVERYONE, DeckKind.PUBLIC_CLIP, DeckKind.FEED -> "" to ""
        }
    }

    /**
     * How many vouches still stand on each of the rider's claims.
     *
     * The same two rules the sheet applies, because a number over a video that
     * disagrees with the list under it is worse than no number: a vouch whose
     * validity window has run out does not count ([VouchStorage.isActive]), and
     * neither does one bound to a hash the claim has moved on from -- the
     * sheet draws those as "stale, the claim changed after this".
     *
     * Keyed on the whole `30580:<pubkey>:<d>` address rather than the id at the
     * end of it, so a stranger's claim that happened to pick the same `d` tag
     * cannot be counted here. Only addresses whose author is this rider are
     * looked at at all.
     *
     * The hash is computed only for claims that actually have a vouch row, so
     * the usual case -- a scrapbook with no vouches in it yet -- costs one
     * `isEmpty`.
     */
    private suspend fun vouchCounts(
        claims: List<ClaimDetail>,
        vouches: List<VouchEntity>,
    ): Map<String, Int> {
        if (vouches.isEmpty()) return emptyMap()
        val mine = container.signers.activePubkey.value.orEmpty().lowercase()
        val byId = claims.associateBy { it.claim.id }
        val nowSeconds = System.currentTimeMillis() / 1000
        val counts = mutableMapOf<String, Int>()
        vouches.groupBy { it.claimAddress }.forEach { (address, rows) ->
            val parsed = SkativeClaim.parseAddress(address) ?: return@forEach
            val (kind, author, claimId) = parsed
            if (kind != SkativeClaim.KIND || author.lowercase() != mine) return@forEach
            val detail = byId[claimId] ?: return@forEach
            // The address is this rider's and this claim's (checked above),
            // so a §42 source hash is only ever honoured for its own claim.
            val wire = wireOf(detail)
            counts[claimId] = rows.count { row ->
                VouchStorage.isActive(row, nowSeconds) && wire.acceptsVouchHash(row.claimContentHash)
            }
        }
        return counts
    }

    /**
     * The hash a vouch has to match to still stand, for one claim.
     *
     * Recomputed from the claim as it is now, exactly as the sheet does, which
     * is what makes an edited claim's old vouches stop counting. The spot is
     * deliberately not looked up: it is outside [SkativeClaim.contentHash] --
     * only the trick, its context and modifiers, the date and the clip's hash
     * are in there -- so fetching it per claim would be a directory read for
     * a field the digest never sees.
     */
    private suspend fun wireOf(detail: ClaimDetail): SkativeClaim {
        val publication = container.database.claimPublicationDao().byId(detail.claim.id)
        return ClaimMapping.toWire(
            claim = detail.claim,
            clip = detail.clip,
            spot = null,
            blobHash = publication?.blobSha256,
            blobUrls = emptyList(),
        )
    }

    private suspend fun toUi(
        detail: ClaimDetail,
        byVariant: Map<String, List<String>>,
        vouchCounts: Map<String, Int>,
    ): PlayerClipUi {
        val claim = detail.claim
        val catalogue = container.catalogue.catalogue(claim.sport)
        // §19: whether this clip is a move in a game, which the claim itself
        // does not know -- the four tags live beside it, not on it.
        val move = container.database.gameMoveDao().byClaim(claim.id)
        // §42: an accepted train offer's file is the whole train, and the
        // claim -- the viewer's own part -- is a range inside it.
        val clip = detail.clip
        val chapters = TrainBanner.chapters(
            TrainChapters.decode(clip?.chapters),
            ownStartMs = clip?.fileStartMs?.let { clip.rangeStartInFileMs },
            ownEndMs = clip?.fileStartMs?.let { clip.rangeEndInFileMs },
        )
        return PlayerClipUi(
            chapters = chapters,
            startAtMs = clip?.fileStartMs ?: 0,
            id = claim.id,
            video = detail.clip?.filePath?.let { PlayerVideo.Local(it) } ?: PlayerVideo.None,
            sheet = SheetTarget.Own(claim.id),
            width = detail.clip?.width,
            height = detail.clip?.height,
            title = claim.label.takeIf { it.isNotBlank() }
                ?: catalogue.trick(claim.trickId)?.name
                ?: claim.trickId,
            contextName = catalogue.context(claim.contextId)?.name ?: claim.contextId,
            outcome = claim.outcome,
            // The claim's own spot, with the session's only as a fallback:
            // the map of the rider's tricks places a clip by its own tag
            // (§20c), and the overlay must not name a park the map is
            // counting under "no spot".
            spotName = detail.spotLabel,
            date = SessionGrouper.localDate(claim.performedAt),
            // The same rule the clip screen used: a name where this device
            // knows it, and an npub stub where it does not (§15).
            filmedByName = claim.filmedByPubkey?.let { pubkey ->
                container.friends.friend(pubkey)?.displayName
                    ?: (Nip19.encodeNpub(pubkey).take(14) + "…")
            },
            vouchCount = vouchCounts[claim.id] ?: 0,
            sameTrickIds = byVariant[claim.variantKey.storageKey()] ?: listOf(claim.id),
            variantKey = claim.variantKey.storageKey(),
            // The full frame where there is one, else the square sticker.
            poster = clip?.id?.let { clipId ->
                container.mediaStorage.thumbFile(clipId).takeIf { it.exists() }
                    ?: container.mediaStorage.stickerFile(clipId).takeIf { it.exists() }
            }?.absolutePath,
            gameLine = move?.let { row ->
                val game = container.games.game(row.gameId)?.game
                val opponent = game?.otherRider(container.games.me())
                val name = opponent?.let { key ->
                    container.friends.friend(key)?.displayName ?: (Nip19.encodeNpub(key).take(14) + "…")
                }.orEmpty()
                getApplication<Application>().getString(
                    dev.forgesworn.skative.R.string.game_clip_part_of,
                    name,
                    row.moveIndex + 1,
                    game?.let(GameWords::displayName) ?: GameWords.forSport(claim.sport),
                )
            },
            gameId = move?.gameId,
        )
    }

    // ---- friends' clips (§20b) --------------------------------------------

    private fun collectFriends() {
        viewModelScope.launch {
            RemoteDeckFlow.states(
                deck = deck,
                feed = container.reportFilter.filter(container.feed.observeFeed()) { ReportItems.filterItem(it) },
                opened = container.feed.observeClaim(deck.startId).flatMapLatest { claim ->
                    if (claim == null) {
                        flowOf(null)
                    } else {
                        container.reportFilter.verdictFor(ReportItems.filterItem(claim)).map { claim to it }
                    }
                },
                fetches = fetches,
                startSettled = startSettled,
                start = { shelves, settled ->
                    startOnce(settled) { ShelfCursor.startPosition(shelves, deck.shelf, deck.startId) }
                },
                toUi = { claim, fetch -> toUi(claim, fetch) },
                shelves = { feed, opened, resolved -> friendsShelves(feed, opened, resolved) },
            )
                .map { state -> state.copy(crumb = friendsCrumb()) }
                // Off the main thread: every page of the deck is resolved
                // against the database, and none of that belongs in a frame.
                .flowOn(Dispatchers.Default)
                .collect { state -> publish(state) }
        }
        // A claim opened from the Everyone feed is not on this device: nothing
        // has ever stored a stranger's 30580. Fetching it here rather than at
        // the tap keeps "View claim" one screen either way, and the fetch is a
        // no-op for the friends' claims that are already mirrored.
        //
        // Only a friend's claim, or anybody's while the open feed is open
        // (review P2-3): a deck reached some other way -- a crafted intent --
        // does not get to make the relays hand over a stranger's claim.
        //
        // Whichever way it goes, the deck is told the question is settled --
        // in the `finally`, so a relay that times out, refuses or throws still
        // releases the spinner rather than leaving it turning forever.
        viewModelScope.launch {
            try {
                if (container.database.remoteClaimDao().byAddress(deck.startId) != null) return@launch
                // A gate that never answers is a closed one.
                val feedOpen = withTimeoutOrNull(READY_TIMEOUT_MS) {
                    container.feedAccess.filterNotNull().first().isOpen
                } == true
                val allowed = runCatching {
                    PublicClaimFetch.allowed(deck.startId, feedOpen) { author ->
                        container.friends.friends().any { it.pubkey.equals(author, ignoreCase = true) }
                    }
                }.getOrDefault(false)
                if (!allowed) return@launch
                runCatching {
                    container.relayPool.awaitReady(READY_TIMEOUT_MS)
                    container.feed.fetchPublicClaim(deck.startId)
                }
            } finally {
                startSettled.value = true
            }
        }
    }

    private suspend fun toUi(claim: RemoteClaim, fetch: Fetch?): PlayerClipUi {
        val cached = fetch?.path ?: clips.cached(claim)?.absolutePath
        // Measured off the file, because the wire never said: a friend's clip
        // arrives with no `dim` at all, and a page built with no size draws it
        // stretched to the whole box until the decoder answers.
        val measured = cached?.let { frames.sizeOf(File(it)) }
        return PlayerClipUi(
            isPart = claim.isPart,
            // §42: a friend's train names its riders as it plays. Nobody is
            // "You" here: a train rumor carries no keys, so this device cannot
            // tell which part, if any, is the viewer's.
            chapters = TrainBanner.chapters(claim.chapters),
            id = claim.address,
            video = when {
                cached != null -> PlayerVideo.Local(cached)
                claim.clipUrl == null -> PlayerVideo.None
                else -> PlayerVideo.Fetchable(
                    address = claim.address,
                    encrypted = claim.isEncrypted,
                    progressPercent = fetch?.percent,
                    error = fetch?.error,
                )
            },
            sheet = SheetTarget.Remote(claim.address, claim.authorPubkey),
            width = measured?.first,
            height = measured?.second,
            title = claim.title,
            contextName = "",
            outcome = ClaimMapping.localOutcome(claim.outcome),
            spotName = null,
            date = claim.performed.orEmpty(),
            // Whose clip it is, in the line the rider's own clips use for who
            // held the camera: on somebody else's deck that is the question
            // being answered, and there is only one name to give.
            filmedByName = container.friends.friend(claim.authorPubkey)?.displayName
                ?: (Nip19.encodeNpub(claim.authorPubkey).take(14) + "…"),
            vouchCount = 0,
            sameTrickIds = listOf(claim.address),
            // The feed card's own picture: what the neighbouring rows draw,
            // which hold no player (§4). Only a sticker this device has
            // already opened -- building the deck starts no download.
            poster = RemotePosters.friend(claim, container.remoteStickers.cached(claim)),
        )
    }

    /**
     * Fetches a friend's clip, on the rider's tap and never before it.
     *
     * It is a download of somebody else's video onto their phone over whatever
     * connection they are on, so the app does not start one on their behalf
     * just because a page scrolled past.
     */
    fun fetch(address: String) {
        if (fetches.value[address]?.percent != null) return
        viewModelScope.launch {
            val claim = container.feed.observeClaim(address).first() ?: return@launch
            fetches.update { it + (address to Fetch(percent = 0)) }
            runCatching {
                clips.fetch(claim) { percent ->
                    fetches.update { it + (address to Fetch(percent = percent)) }
                }
            }.onSuccess { path ->
                fetches.update { it + (address to Fetch(path = path)) }
            }.onFailure { failure ->
                fetches.update { it + (address to Fetch(error = failure.message ?: "That did not download.")) }
            }
        }
    }

    // ---- the Everyone feed (§14, §20b) ------------------------------------

    @Suppress("OPT_IN_USAGE")
    private fun collectEveryone() {
        val chip = FeedChip.fromKey(deck.key)
        viewModelScope.launch {
            // The mute list is part of the query, so a mute has to restart it
            // rather than filter what a finished one returned: muting the
            // author of the clip on screen takes the page out from under the
            // rider, which is exactly what the old screen did by leaving.
            //
            // The gate first (review P3-2): a closed feed is an empty deck,
            // and the player leaves on its empty-deck rule -- whatever the
            // cache still holds before the container's clear lands, and
            // whichever way the entry was reached (a restored back stack, say).
            // Null is "not answered yet", which is not "closed": waited out.
            container.feedAccess
                .filterNotNull()
                .map { it.isOpen }
                .distinctUntilChanged()
                .flatMapLatest { open ->
                    if (!open) {
                        flowOf(emptyList<Pair<PublicFeedEntity, Verdict>>())
                    } else {
                        container.mutes.observeMuted().flatMapLatest { muted ->
                            // The report filter after the mute: Hide takes a clip out of the deck, Blur covers it.
                            val rows = if (deck.kind == DeckKind.PUBLIC_CLIP) {
                                container.everyoneFeed.observeClip(deck.key, muted)
                            } else {
                                container.everyoneFeed.observe(chip.sport, chip.bailsOnly, chip.sketchyOnly, muted, deck.everyoneLimit)
                            }
                            container.reportFilter.filter(rows) { ReportItems.filterItem(it) }
                        }
                    }
                }
                .map { page ->
                    everyoneState(page).copy(
                        crumb = getApplication<Application>().getString(
                            dev.forgesworn.skative.R.string.player_crumb_everyone,
                        ),
                    )
                }
                .flowOn(Dispatchers.Default)
                .collect { state -> publish(state) }
        }
    }

    private suspend fun everyoneState(judged: List<Pair<PublicFeedEntity, Verdict>>): PlayerUiState {
        val verdicts = judged.associate { (row, verdict) -> row.id to verdict }
        // The day rows the Feed tab draws, from the same page of the same
        // query: the chip is in the query, the rows are FeedShelves' (§3).
        val shelves = DeckResolver.everyoneShelves(judged.map { it.first }, FeedShelves.Calendar.now(), dayTitles)
        val named = shelves.flatMap { it.items }.toSet()
        val resolved = DeckResolver.everyone(judged.map { it.first }).filter { it.id in named }
        val profiles = container.database.profileDao().let { dao ->
            resolved.mapNotNull { row -> dao.byPubkey(row.authorPubkey) }.associateBy { it.pubkey }
        }
        val ui = resolved.map { row ->
            PlayerClipUi(
                isPart = row.partChapters != null,
                id = row.id,
                video = row.videoUrl?.let { PlayerVideo.Stream(it) } ?: PlayerVideo.None,
                sheet = SheetTarget.Feed(row.id, row.authorPubkey),
                // The event's own `imeta dim`, so the very first frame is the
                // right shape rather than whatever the surface started at.
                width = row.dim?.split('x')?.getOrNull(0)?.toIntOrNull(),
                height = row.dim?.split('x')?.getOrNull(1)?.toIntOrNull(),
                title = row.title.ifBlank { "Untitled clip" },
                contextName = "",
                outcome = ClaimMapping.localOutcome(row.outcome()),
                spotName = null,
                date = "",
                filmedByName = profiles[row.authorPubkey]?.displayName?.takeIf { it.isNotBlank() }
                    ?: (Nip19.encodeNpub(row.authorPubkey).take(14) + "…"),
                vouchCount = 0,
                sameTrickIds = listOf(row.id),
                // The card's poster frame, for the neighbouring rows (§4).
                poster = RemotePosters.everyone(row),
                flag = dev.forgesworn.skative.ui.common.ClipFlag(
                    itemKey = ReportItems.key(row),
                    verdict = verdicts[row.id] ?: Verdict.Show,
                    contentWarningU18 = row.contentWarningU18,
                ),
            )
        }
        val byId = ui.associateBy { it.id }
        val (startShelf, startIndex) = startOnce { ShelfCursor.startPosition(shelves, deck.shelf, deck.startId) }
        return PlayerUiState(
            loading = false,
            deck = shelves.flatMap { it.items }.mapNotNull { byId[it] },
            startIndex = startIndex,
            byId = byId,
            shelves = shelves,
            startShelf = startShelf,
        )
    }

    /**
     * The start page, decided on the first resolution and never moved
     * afterwards.
     *
     * [resolvable] is how a remote deck says "not yet": a deck whose own claim
     * is still being fetched would otherwise fix the page on the empty list it
     * had first, and the clip the rider actually tapped would arrive to find
     * the deck already opened somewhere else.
     */
    private fun startOnce(resolvable: Boolean = true, resolve: () -> Pair<Int, Int>): Pair<Int, Int> =
        if (startResolved || !resolvable) {
            _state.value.startShelf to _state.value.startIndex
        } else {
            resolve().also { startResolved = true }
        }

    /**
     * A friends' deck's rows (§3): the Feed's day rows under its chip -- or
     * the one clip it opened on, when no row holds it -- or a friend's own
     * page's one row, "Recent clips". Both from [FeedShelves], the functions
     * the Feed tab and the Friend page draw their rows with.
     */
    private fun friendsShelves(feed: List<RemoteClaim>, opened: RemoteClaim?, resolved: List<RemoteClaim>): List<Shelf> =
        DeckResolver.friendShelves(
            deck = deck,
            feed = feed,
            opened = opened,
            resolved = resolved,
            calendar = FeedShelves.Calendar.now(),
            titles = dayTitles,
            recentTitle = getApplication<Application>().getString(dev.forgesworn.skative.R.string.player_row_recent_clips),
        )

    /** The friends' deck's crumb: "Feed", or the friend's name over their own page's row. */
    private suspend fun friendsCrumb(): String {
        if (deck.isFeed) {
            return getApplication<Application>().getString(dev.forgesworn.skative.R.string.player_crumb_feed)
        }
        return container.friends.friend(deck.key)?.displayName
            ?: (Nip19.encodeNpub(deck.key).take(14) + "…")
    }

    companion object {
        private const val READY_TIMEOUT_MS = 5_000L

        fun factory(application: Application, deck: PlayerDeck): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    PlayerViewModel(application, deck) as T
            }
    }
}
