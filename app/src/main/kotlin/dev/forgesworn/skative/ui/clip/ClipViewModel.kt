package dev.forgesworn.skative.ui.clip

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.CatalogueSearch
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Context as TrickContext
import dev.forgesworn.skative.core.Modifier as TrickModifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.ClaimPublication
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.protocol.ClaimQrPayload
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.ClaimMapping
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.OutboxState
import dev.forgesworn.skative.social.PublishGate
import dev.forgesworn.skative.social.VouchStorage
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.ui.common.userMessage
import dev.forgesworn.skative.ui.home.StickerCardUi
import dev.forgesworn.skative.ui.spots.CoarseLocation
import dev.forgesworn.skative.ui.spots.SpotSuggestion
import dev.forgesworn.skative.ui.spots.SpotSuggestions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import dev.forgesworn.skative.social.displayNameFor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ClipUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    val deleted: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val claim: Claim? = null,
    val clip: Clip? = null,
    val session: Session? = null,
    /** What the sheet shows: the claim's own spot, or the session's as a fallback. */
    val spotName: String? = null,
    /** The claim's own spot name alone, which is what the edit starts from. */
    val claimSpotName: String = "",
    /** Who held the camera, when the claim records one (decisions-v0.2 §3, §15). */
    val filmedByName: String? = null,
    /**
     * Who has confirmed, in their own words, that they filmed this: the
     * pubkeys behind a `role` = `filmer` vouch on this claim (§3, §15).
     *
     * A set rather than a boolean because the claim's own filmer can change
     * -- the rider re-credits somebody -- and a boolean computed against the
     * old credit would go on saying "confirmed" about the new one.
     */
    val filmerConfirmations: Set<String> = emptySet(),
    val trickName: String = "",
    val contextName: String = "",
    val modifierNames: List<String> = emptyList(),
    val variantState: ProgressionState = ProgressionState.UNATTEMPTED,
    val variantClipCount: Int = 0,
    val siblings: List<StickerCardUi> = emptyList(),
    val videoPath: String? = null,
    val stickerPath: String? = null,
    // Editing
    val editingTags: Boolean = false,
    val editingSticker: Boolean = false,
    val trickQuery: String = "",
    val trickResults: List<Trick> = emptyList(),
    val contexts: List<TrickContext> = emptyList(),
    val modifierGroups: List<Pair<ModifierGroup, List<TrickModifier>>> = emptyList(),
    val draftTrickId: String? = null,
    val draftContextId: String? = null,
    val draftModifierIds: Set<String> = emptySet(),
    val draftOutcome: Outcome = Outcome.LANDED,
    /**
     * The optional note the edit would put on the claim (§31): whatever the
     * tags do not already say -- wind, which try, what went wrong.
     *
     * `Claim.caption` already exists end to end; this is the first place that
     * writes one rather than only ever showing somebody else's.
     */
    val draftCaption: String = "",
    /**
     * The spot the edit would put the clip at (§20c).
     *
     * Two fields, as in the add-clip flow: an id when the rider picked
     * something out of the directory, and the text as typed, which still
     * becomes a spot of their own if nothing is picked. Both empty means "no
     * spot", which the sheet offers as its own chip.
     */
    val draftSpotId: String? = null,
    val draftSpotName: String = "",
    val spotSuggestions: List<SpotSuggestion> = emptyList(),
    val spotHasLocation: Boolean = false,
    val draftStickerFrameMs: Long = 0,
    val draftCropSize: Float = 0.6f,
    // Sharing
    val publication: ClaimPublication? = null,
    val outboxJobs: List<OutboxJob> = emptyList(),
    val vouches: List<VouchEntity> = emptyList(),
    /** Voucher pubkey to the name the rider knows them by. */
    val voucherNames: Map<String, String> = emptyMap(),
    val currentContentHash: String? = null,
    /**
     * The claim's hash with its §42 `source` as the clip: what the filmer's
     * vouch on an accepted whole train was bound to. Null for any other claim.
     * The vouches listed are this claim's address's only, which is what
     * confines this to the one claim.
     */
    val currentSourceContentHash: String? = null,
    val myAddress: String? = null,
    val showingShareSheet: Boolean = false,
    /** The `skative-claim:v1:` payload to show as a QR, while the witness sheet is open. */
    val witnessPayload: String? = null,
    val showingEditWarning: Boolean = false,
    val shareMessage: String? = null,
    /**
     * Whether this identity may share Public at all (§4).
     *
     * False for a Signet-derived identity whose guardian has not opened it,
     * and the share sheet greys the option out and says so. The publisher
     * refuses too -- a rule enforced only in a screen is a rule the next
     * screen forgets -- but a disabled option with a reason is a better
     * answer to a rider than a tap that turns into an error.
     */
    val publicAllowed: Boolean = true,
    /**
     * The brands the rider tagged, resolved to listings (§17).
     *
     * Named "tagged" everywhere it is shown, and drawn as plain chips rather
     * than in the primary colour "Rides for" uses: one is the rider's word
     * about the clip, the other a brand's word about the rider.
     */
    val taggedBrands: List<dev.forgesworn.skative.core.Spot> = emptyList(),
    /**
     * The sessions this clip could be moved into, while the sheet is open
     * (§3). Null means the sheet is shut.
     */
    val sessionChoices: List<SessionChoiceUi>? = null,
    /**
     * The game this clip is a move in, if it is one (decisions-v0.2 §19).
     *
     * Read from the moves table rather than from the claim: a move is an
     * ordinary claim and the claim knows nothing about games, which is the
     * whole point of §19's four tags living on the side.
     */
    val gameMove: dev.forgesworn.skative.data.db.GameMoveEntity? = null,
    /** Who the game is against, for the sheet's one line about it. */
    val gameOpponentName: String? = null,
    /** The game's own word (§19b), for the same line. */
    val gameWord: String? = null,
    /** How many tricks the line this clip is part of has (§25o); 0 when it is part of none. */
    val lineTrickCount: Int = 0,
    /** The friends a "set this as a challenge" could go to. Null means the sheet is shut. */
    val challengeChoices: List<dev.forgesworn.skative.social.Friend>? = null,
    /** The live reports others made about this clip, as ReportedLine rows ("Reported as Bullying · by a friend"). */
    val reportedLines: List<ReportedLine> = emptyList(),
    /** The reports behind [reportedLines], which "Ask for a second look" is sent to. */
    val reportsAbout: List<dev.forgesworn.skative.data.db.ReportSeenEntity> = emptyList(),
    /** A second look has been asked for from this page, for the confirmation line. */
    val secondLookAsked: Boolean = false,
) {
    /** The job the outbox is working on right now. */
    val runningJob: OutboxJob? get() = outboxJobs.firstOrNull { it.state == OutboxState.RUNNING }

    /** A job that is waiting its turn, or waiting for the network to come back. */
    val queuedJob: OutboxJob? get() = outboxJobs.firstOrNull { it.state == OutboxState.PENDING }

    val activeJob: OutboxJob? get() = runningJob ?: queuedJob

    val failedJob: OutboxJob? get() = outboxJobs.firstOrNull { it.state == OutboxState.FAILED }

    /**
     * The waiting job the rider may cancel, if there is one: a first share that
     * has not been sent. Never a withdrawal (see [PublishGate.canCancelQueued]).
     */
    val cancellableJob: OutboxJob?
        get() = queuedJob?.takeIf { PublishGate.canCancelQueued(it, publication, outboxJobs) }

    val visibility: Visibility
        get() = claim?.visibility ?: Visibility.PRIVATE

    /**
     * The "Filmed by" row, and whether it is anybody's word but the rider's
     * (§3). Null when nobody is credited, which is most clips.
     */
    val filmedBy: FilmedByUi?
        get() {
            val name = filmedByName ?: return null
            val confirmed = claim?.filmedByPubkey?.lowercase() in filmerConfirmations
            return FilmedByUi(
                name = name,
                confirmed = confirmed,
                // Only when the clip has not left the phone: the filmer cannot
                // confirm a claim they have never been sent, and the Friends
                // delivery is the whole of the asking (§15, §25d). A Friends or
                // Public clip has already asked, so the row says nothing more.
                askToShare = !confirmed && visibility == Visibility.PRIVATE,
            )
        }

    val isPublished: Boolean get() = PublishGate.isLive(publication)
    /**
     * Editing the trick, context or clip of a published claim invalidates the
     * vouches bound to it (decisions-v0.2 §3), so the rider is told first.
     */
    val warnsAboutVouches: Boolean get() = claim?.publishedAt != null || isPublished
}

/**
 * The "Filmed by" row as the sheet draws it (§3).
 *
 * A credit is one rider's word about somebody who was not asked. A
 * confirmation is that somebody saying they were behind the camera, which is
 * the layer of proof that the clip was filmed by a person -- so the row says
 * which of the two it is rather than letting a credit pass for a witness.
 */
data class FilmedByUi(
    val name: String,
    val confirmed: Boolean,
    /** Whether to add the one line about sharing it so they can confirm. */
    val askToShare: Boolean,
)

/**
 * One session the clip on screen could be moved into (decisions-v0.2 §3).
 *
 * [clipCount] is here because it is the thing that makes the choice
 * meaningful: "Manchester, 12 March" says which evening, and "4 clips" says
 * how big the session the rider is about to join is.
 */
data class SessionChoiceUi(
    val sessionId: String,
    val date: String,
    val spotName: String?,
    val clipCount: Int,
    val isCurrent: Boolean,
)

/** One claim, full screen: playback, what it was, and the other clips of the same variant. */
class ClipViewModel(
    application: Application,
    private val claimId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val frames = FrameExtractor(application)

    private var vouchSubscription: PoolSubscription? = null
    private var vouchJob: kotlinx.coroutines.Job? = null

    /** The directory, the spots the rider has used lately, and where they are: the picker's inputs. */
    private var allSpots: List<dev.forgesworn.skative.core.Spot> = emptyList()
    private var recentSpotIds: List<String> = emptyList()
    private var here: String? = null

    private val _state = MutableStateFlow(ClipUiState())
    val state: StateFlow<ClipUiState> = _state.asStateFlow()

    @Suppress("OPT_IN_USAGE")
    private val variantClaims = container.scrapbook.observeClaim(claimId)
        .flatMapLatest { detail ->
            if (detail == null) flowOf(emptyList()) else container.scrapbook.observeVariant(detail.claim.variantKey)
        }

    init {
        // §4: Public is off for a Signet-derived identity until the guardian
        // opens it. Collected rather than read once, because a guardian can
        // change the stage while the app is open -- and the sheet should stop
        // greying the option out the moment they do.
        viewModelScope.launch {
            container.feedGate.publicSharing.collect { allowed ->
                _state.update { it.copy(publicAllowed = allowed) }
            }
        }
        // §17: the brand listings the claim's ids resolve to. A separate
        // collect because the directory changes on its own -- a brands seed
        // landing in a new APK should fill in the names on a clip tagged
        // before it arrived.
        viewModelScope.launch {
            container.scrapbook.observeClaim(claimId)
                .flatMapLatest { detail ->
                    val ids = detail?.claim?.brandIds.orEmpty()
                    if (ids.isEmpty()) {
                        flowOf(emptyList())
                    } else {
                        container.spots.observeSpots().map { spots ->
                            val byId = spots.associateBy { spot -> spot.id.lowercase() }
                            ids.mapNotNull { byId[it.lowercase()] }
                        }
                    }
                }
                .collect { brands -> _state.update { it.copy(taggedBrands = brands) } }
        }
        // The spot picker's directory and the spots this rider has used
        // lately. Collected rather than read once, because a spots seed can
        // land in a new APK while the sheet is open.
        viewModelScope.launch {
            container.spots.observeSpots().collect { spots ->
                allSpots = spots
                refreshSpotSuggestions()
            }
        }
        viewModelScope.launch {
            container.scrapbook.observeAllClaims().collect { claims ->
                recentSpotIds = claims
                    .sortedByDescending { it.claim.performedAt }
                    .mapNotNull { it.claim.spotId }
                    .distinct()
                refreshSpotSuggestions()
            }
        }
        viewModelScope.launch {
            container.scrapbook.observeClaim(claimId)
                .combine(container.friends.observeFriends()) { detail, friends -> detail to friends }
                .collect { (detail, friends) ->
                if (detail == null) {
                    _state.update { it.copy(loading = false, missing = !it.deleted) }
                    return@collect
                }
                val claim = detail.claim
                val lineTrickCount = claim.lineId?.let { container.lines.trickCount(it) } ?: 0
                val catalogue = container.catalogue.catalogue(claim.sport)
                // The claim's own spot, and the session's only as a
                // fallback: the map places a clip by its own tag (§20c), and
                // the sheet must not name a park the map is not counting.
                val spot = detail.spotLabel
                // A clip somebody else shot says so, by name where this device
                // knows it: a claim that arrived by accepting a clip offer has
                // a filmer, and that is worth reading off the claim rather than
                // only inferring it from the vouch underneath (§15).
                val filmedBy = claim.filmedByPubkey?.let { pubkey ->
                    displayNameFor(pubkey, friends)
                }
                _state.update {
                    it.copy(
                        loading = false,
                        missing = false,
                        claim = claim,
                        lineTrickCount = lineTrickCount,
                        clip = detail.clip,
                        session = detail.session,
                        spotName = spot,
                        claimSpotName = detail.spot?.name.orEmpty(),
                        filmedByName = filmedBy,
                        trickName = catalogue.trick(claim.trickId)?.name ?: claim.trickId,
                        contextName = catalogue.context(claim.contextId)?.name ?: claim.contextId,
                        modifierNames = claim.modifierIds.mapNotNull { id -> catalogue.modifier(id)?.name },
                        videoPath = detail.clip?.filePath,
                        stickerPath = detail.clip?.let { clip ->
                            container.mediaStorage.stickerFile(clip.id).absolutePath
                        },
                        contexts = catalogue.contexts,
                        modifierGroups = CatalogueSearch.modifiersByGroup(catalogue),
                        trickResults = CatalogueSearch.tricks(catalogue, "", limit = 30),
                        draftTrickId = it.draftTrickId ?: claim.trickId,
                        draftContextId = it.draftContextId ?: claim.contextId,
                        draftModifierIds = if (it.editingTags) it.draftModifierIds else claim.modifierIds.toSet(),
                        draftOutcome = if (it.editingTags) it.draftOutcome else claim.outcome,
                        draftCaption = if (it.editingTags) it.draftCaption else claim.caption.orEmpty(),
                        draftStickerFrameMs = if (it.editingSticker) {
                            it.draftStickerFrameMs
                        } else {
                            detail.clip?.stickerFrameMs ?: 0
                        },
                        draftCropSize = if (it.editingSticker) it.draftCropSize else detail.clip?.stickerCropSize ?: 0.6f,
                    )
                }
            }
        }

        // Who has confirmed they filmed this (§3). Watched on the claim's own
        // coordinate rather than on `myAddress`, which only exists once the
        // clip has been published: a train's clip is Private and its filmer's
        // automatic vouch is already on the device, and the row must read
        // "confirmed" for it without the rider sharing anything (§15).
        viewModelScope.launch {
            container.signers.activePubkey
                .flatMapLatest { pubkey ->
                    if (pubkey.isNullOrBlank()) {
                        flowOf(emptyList())
                    } else {
                        container.feed.observeVouches("${SkativeClaim.KIND}:${pubkey.lowercase()}:$claimId")
                    }
                }
                .collect { vouches ->
                    _state.update { it.copy(filmerConfirmations = VouchStorage.filmers(vouches)) }
                }
        }

        // Reports others made about this clip (report abuse v1a, decision 10): the rider is told.
        // Keyed by the clip's own address, which a report names whether or not it is published here.
        viewModelScope.launch {
            container.signers.activePubkey
                .flatMapLatest { pubkey ->
                    if (pubkey.isNullOrBlank()) {
                        flowOf(emptyList())
                    } else {
                        val key = ReportItems.key("${SkativeClaim.KIND}:${pubkey.lowercase()}:$claimId", null)
                        if (key == null) flowOf(emptyList()) else container.reportFilter.observeAbout(key)
                    }
                }
                .combine(container.friends.observeFriends()) { rows, friends -> rows to friends }
                .collect { (rows, friends) ->
                    val names = friends.associate { it.pubkey.lowercase() to it.displayName }
                    _state.update { it.copy(reportsAbout = rows, reportedLines = ReportedLines.of(rows) { key -> names[key.lowercase()] }) }
                }
        }

        viewModelScope.launch {
            container.database.claimPublicationDao().observe(claimId).collect { publication ->
                _state.update { it.copy(publication = publication) }
                val me = container.signers.activePubkey.value
                val address = publication?.takeIf { me != null }?.let { row ->
                    "${SkativeClaim.KIND}:$me:${row.id}"
                }
                if (address != null && address != _state.value.myAddress) {
                    _state.update { it.copy(myAddress = address) }
                    watchVouches(address)
                }
            }
        }

        viewModelScope.launch {
            container.outboxStore.observeForClaim(claimId).collect { jobs ->
                _state.update { it.copy(outboxJobs = jobs) }
            }
        }

        // §19: a clip that is a move in a game says so, and links to it.
        viewModelScope.launch {
            container.games.observeMoveForClaim(claimId)
                .combine(container.friends.observeFriends()) { move, friends -> move to friends }
                .collect { (move, friends) ->
                val game = move?.let { row -> container.games.game(row.gameId)?.game }
                val opponent = game?.otherRider(container.games.me())
                _state.update {
                    it.copy(
                        gameMove = move,
                        gameWord = game?.let(GameWords::displayName),
                        gameOpponentName = opponent?.let { key ->
                            displayNameFor(key, friends)
                        },
                    )
                }
            }
        }

        viewModelScope.launch {
            // §3's threshold is a setting, so the progression badge on a clip
            // follows it rather than assuming three.
            variantClaims
                .combine(container.progressionPreferences.settings) { details, settings -> details to settings }
                .collect { (details, settings) ->
                if (details.isEmpty()) return@collect
                val sport = details.first().claim.sport
                val catalogue = container.catalogue.catalogue(sport)
                val progression = ProgressionRules.stateFor(details.map { it.evidence() }, settings)
                val siblings = details
                    .filter { it.claim.id != claimId }
                    .sortedByDescending { it.claim.performedAt }
                    .map { detail ->
                        StickerCardUi(
                            claimId = detail.claim.id,
                            variantKey = detail.claim.id,
                            stickerPath = container.mediaStorage.stickerFile(detail.claim.clipId).absolutePath,
                            trickName = catalogue.trick(detail.claim.trickId)?.name ?: detail.claim.trickId,
                            contextName = catalogue.context(detail.claim.contextId)?.name ?: detail.claim.contextId,
                            modifierNames = emptyList(),
                            state = progression,
                            clipCount = 1,
                            performedAt = detail.claim.performedAt,
                        )
                    }
                _state.update {
                    it.copy(variantState = progression, variantClipCount = details.size, siblings = siblings)
                }
            }
        }
    }

    // --- sharing -----------------------------------------------------------

    /**
     * Opens the "move to another session" sheet, with the sessions filmed
     * within a day either side of this clip (§3).
     *
     * Loaded on open rather than observed: this is a rarely-used correction,
     * and a flow that recomputes candidate sessions on every database write
     * for the sake of a sheet that is shut costs more than it saves.
     */
    fun openSessionPicker() {
        val claim = _state.value.claim ?: return
        viewModelScope.launch {
            val sessions = container.scrapbook.sessionsAround(claim.performedAt)
            _state.update { current ->
                current.copy(
                    sessionChoices = sessions.map { session ->
                        SessionChoiceUi(
                            sessionId = session.id,
                            date = session.date,
                            spotName = session.spotName,
                            clipCount = container.scrapbook.claimCountInSession(session.id),
                            isCurrent = session.id == claim.sessionId,
                        )
                    },
                )
            }
        }
    }

    fun closeSessionPicker() = _state.update { it.copy(sessionChoices = null) }

    /** [sessionId] null starts a new session built from this clip alone. */
    fun moveToSession(sessionId: String?) {
        viewModelScope.launch {
            runCatching { container.scrapbook.moveClaimToSession(claimId, sessionId) }
                .onSuccess {
                    _state.update {
                        it.copy(
                            sessionChoices = null,
                            shareMessage = if (sessionId == null) {
                                "Moved into a session of its own."
                            } else {
                                "Moved."
                            },
                        )
                    }
                }
                .onFailure { failure ->
                    _state.update { it.copy(sessionChoices = null, shareMessage = failure.userMessage(getApplication<Application>(), R.string.clip_move_failed)) }
                }
        }
    }

    fun openShareSheet(open: Boolean) = _state.update { it.copy(showingShareSheet = open) }

    /**
     * "Get a witness": the code someone standing next to the rider scans to
     * vouch that they saw it.
     *
     * Works on a Private claim, which is the whole point (decisions v0.2
     * section 2, resolution 3): the witness signs against the content hash, so
     * nothing has to be uploaded for their word to bind to this exact claim.
     */
    fun showWitnessCode(show: Boolean) {
        if (!show) {
            _state.update { it.copy(witnessPayload = null) }
            return
        }
        viewModelScope.launch {
            val payload = runCatching { witnessPayloadNow() }.getOrNull()
            _state.update {
                if (payload == null) {
                    it.copy(error = "This claim has nothing to witness yet.")
                } else {
                    it.copy(witnessPayload = payload)
                }
            }
        }
    }

    /**
     * Sets the tier and queues the work.
     *
     * The local change is immediate because that is what the rider asked for;
     * the upload and the publish are the outbox's problem, and the status line
     * on this screen is where they report back.
     *
     * [showSpotPublicly] is the share sheet's "Show which park this was at"
     * checkbox, and only ever means anything for [Visibility.PUBLIC] -- a
     * Friends claim carries the spot regardless, gift-wrapped to friends only.
     * Persisted before the claim is queued, so the wire mapping the outbox
     * builds later already sees the rider's choice.
     */
    /**
     * "Ask for a second look" (decision 10): sends the optional [message] to
     * everyone who reported this clip, Kin and Kith and strangers alike.
     */
    fun askSecondLook(message: String) {
        val rows = _state.value.reportsAbout
        viewModelScope.launch {
            val sent = rows.count { container.reports.askSecondLook(it.id, message.trim()) }
            container.outbox.kick()
            _state.update { it.copy(secondLookAsked = sent > 0) }
        }
    }

    fun share(visibility: Visibility, showSpotPublicly: Boolean? = null, notForU18: Boolean? = null, postToNostrFeed: Boolean? = null) {
        _state.update { it.copy(showingShareSheet = false, busy = true) }
        viewModelScope.launch {
            runCatching {
                val claim = _state.value.claim
                if (claim != null) {
                    val spot = showSpotPublicly ?: claim.showSpotPublicly
                    val u18 = notForU18 ?: claim.notForU18
                    val note = postToNostrFeed ?: claim.postToNostrFeed
                    if (spot != claim.showSpotPublicly || u18 != claim.notForU18 || note != claim.postToNostrFeed) {
                        container.scrapbook.updateClaim(claim.copy(showSpotPublicly = spot, notForU18 = u18, postToNostrFeed = note))
                    }
                }
                container.publisher.share(claimId, visibility)
                container.outbox.kick()
            }.onSuccess {
                _state.update {
                    it.copy(
                        busy = false,
                        shareMessage = when (visibility) {
                            Visibility.PRIVATE ->
                                "Back to private. Shared copies are queued for withdrawal. Anyone who saved a copy keeps it."
                            Visibility.FRIENDS -> "Queued for your friends."
                            Visibility.PUBLIC -> "Queued. This clip will be readable by anyone."
                        },
                    )
                }
            }.onFailure { failure ->
                // The message and not a queued-line beside it: a share the
                // publisher refused -- §4's managed identity, say -- used to
                // set the error *and* tell the rider it was queued, which is
                // two answers to one tap and one of them untrue.
                _state.update { it.copy(busy = false, error = failure.userMessage(getApplication<Application>(), R.string.clip_share_failed)) }
            }
        }
    }

    fun retryPublish() {
        val job = _state.value.failedJob ?: _state.value.activeJob ?: return
        container.outbox.retry(job.id)
        _state.update { it.copy(shareMessage = "Retrying.") }
    }

    /** "Cancel" on a share still waiting to be sent. */
    fun cancelQueuedShare() {
        val job = _state.value.cancellableJob ?: return
        viewModelScope.launch {
            // Queueing a withdrawal needs somebody logged in, so a logged-out
            // tap is refused with its message (nothing is touched), as share() does.
            runCatching { container.publisher.cancelQueuedPublish(job.id) }
                .onSuccess { cancelled ->
                    // A cancel that queued a withdrawal must send it now, not at the next trigger.
                    if (cancelled) container.outbox.kick()
                    _state.update {
                        it.copy(shareMessage = if (cancelled) "Cancelled. This clip stays private." else "Too late to cancel that one.")
                    }
                }
                .onFailure { failure -> _state.update { it.copy(error = failure.userMessage(getApplication<Application>(), R.string.clip_cancel_share_failed)) } }
        }
    }

    fun dismissShareMessage() = _state.update { it.copy(shareMessage = null) }

    // --- editing -----------------------------------------------------------

    fun startEditingTags() {
        _state.update {
            it.copy(
                editingTags = true,
                trickQuery = it.trickName,
                draftTrickId = it.claim?.trickId,
                draftContextId = it.claim?.contextId,
                draftModifierIds = it.claim?.modifierIds?.toSet().orEmpty(),
                draftOutcome = it.claim?.outcome ?: Outcome.LANDED,
                draftCaption = it.claim?.caption.orEmpty(),
                draftSpotId = it.claim?.spotId,
                draftSpotName = it.claimSpotName,
            )
        }
        refreshSpotSuggestions()
    }

    fun startEditingSticker() = _state.update {
        it.copy(
            editingSticker = true,
            draftStickerFrameMs = it.clip?.stickerFrameMs ?: 0,
            draftCropSize = it.clip?.stickerCropSize ?: 0.6f,
        )
    }

    fun cancelEditing() = _state.update { it.copy(editingTags = false, editingSticker = false) }

    fun onTrickQueryChanged(query: String) {
        _state.update { it.copy(trickQuery = query) }
        val sport = _state.value.claim?.sport ?: return
        viewModelScope.launch {
            val results = container.catalogue.searchTricks(sport, query, 30)
            _state.update { it.copy(trickResults = results) }
        }
    }

    fun onTrickSelected(trick: Trick) = _state.update { it.copy(draftTrickId = trick.id, trickQuery = trick.name) }

    fun onContextSelected(contextId: String) = _state.update { it.copy(draftContextId = contextId) }

    fun onModifierToggled(id: String) = _state.update { current ->
        val next = if (id in current.draftModifierIds) {
            current.draftModifierIds - id
        } else {
            current.draftModifierIds + id
        }
        current.copy(draftModifierIds = next)
    }

    fun onOutcomeChanged(outcome: Outcome) = _state.update { it.copy(draftOutcome = outcome) }

    /** The note field, on the way to `saveTags` (§31). */
    fun onCaptionChanged(caption: String) = _state.update { it.copy(draftCaption = caption) }

    // --- the spot on the clip (§20c) ---------------------------------------
    //
    // The same three affordances the add-clip flow has -- type to search the
    // directory, tap a suggestion, or keep what was typed as a spot of your
    // own -- plus the one it does not need: taking the spot off again. A clip
    // filmed before the rider knew the park's name could not be placed on the
    // map afterwards, and this is what the map's own gap list asked for.

    fun onSpotNameChanged(name: String) {
        _state.update { it.copy(draftSpotName = name, draftSpotId = null) }
        refreshSpotSuggestions()
    }

    fun onSpotPicked(suggestion: SpotSuggestion) = _state.update {
        it.copy(draftSpotId = suggestion.id, draftSpotName = suggestion.name, spotSuggestions = emptyList())
    }

    /** Keeps the typed name as a spot of the rider's own, made when the edit is saved. */
    fun onKeepSpotAsNew() = _state.update { it.copy(draftSpotId = null, spotSuggestions = emptyList()) }

    /** "No spot": the clip goes back to the map's "clips with no spot" chip. */
    fun onSpotCleared() {
        _state.update { it.copy(draftSpotId = null, draftSpotName = "") }
        refreshSpotSuggestions()
    }

    fun onSpotLocationPermission(granted: Boolean) {
        if (!granted) return
        viewModelScope.launch {
            here = CoarseLocation.geohash(getApplication())
            _state.update { it.copy(spotHasLocation = here != null) }
            refreshSpotSuggestions()
        }
    }

    private fun refreshSpotSuggestions() {
        _state.update {
            it.copy(
                spotSuggestions = SpotSuggestions.of(
                    spots = allSpots,
                    typed = it.draftSpotName,
                    here = here,
                    recentSpotIds = recentSpotIds,
                ),
            )
        }
    }

    fun onStickerFrameChanged(ms: Long) = _state.update { it.copy(draftStickerFrameMs = ms) }

    fun onCropSizeChanged(size: Float) = _state.update { it.copy(draftCropSize = size.coerceIn(0.1f, 1f)) }

    /** Whether an edit to this claim ends in a re-publish: it is out, at a tier other than Private. */
    private fun ClipUiState.needsRepublish(): Boolean =
        PublishGate.isLive(publication) && (claim?.visibility ?: Visibility.PRIVATE) != Visibility.PRIVATE

    /**
     * "Mark as bail" / "Mark as landed", in one tap (§14).
     *
     * The same path a full re-tag takes -- so a published claim is republished,
     * its content hash moves and the rider is told their vouches no longer
     * stand -- rather than a quiet column write, which would leave the
     * network's copy saying the opposite of the phone's.
     */
    fun setOutcome(outcome: Outcome) {
        val claim = _state.value.claim ?: return
        if (claim.outcome == outcome) return
        _state.update {
            it.copy(
                draftTrickId = claim.trickId,
                draftContextId = claim.contextId,
                draftModifierIds = claim.modifierIds.toSet(),
                draftOutcome = outcome,
                // The spot -- and now the note -- go through the same save, so
                // both have to be seeded from the claim here: a stale blank
                // draft would quietly take the clip off the map, or blank its
                // note, on its way to being marked as a bail.
                draftSpotId = claim.spotId,
                draftSpotName = it.claimSpotName,
                draftCaption = claim.caption.orEmpty(),
            )
        }
        saveTags()
    }

    fun saveTags() {
        val snapshot = _state.value
        val claim = snapshot.claim ?: return
        val trickId = snapshot.draftTrickId ?: return
        val contextId = snapshot.draftContextId ?: return
        // What actually moved. The two are told apart because they mean
        // different things to a witness: the trick, its context, its
        // modifiers and the outcome are inside SkativeClaim.contentHash, so
        // changing any of them unpicks the vouches bound to it -- while the
        // spot and the note are deliberately outside it (see the comment on
        // contentHash), so putting a clip at the right park, or writing a
        // note on it, leaves every vouch standing.
        val retagged = isRetagged(trickId, contextId, snapshot.draftModifierIds.toList(), snapshot.draftOutcome, claim)
        val spotChanged = snapshot.draftSpotId != claim.spotId ||
            snapshot.draftSpotName.trim() != snapshot.claimSpotName.trim()
        val captionChanged = captionToWrite(snapshot.draftCaption) != claim.caption
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                // A published claim is re-queued at the end; logged out, the
                // edit is refused whole rather than saved without it.
                if (snapshot.needsRepublish()) container.publisher.requireLoggedIn()
                val catalogue = container.catalogue.catalogue(claim.sport)
                val modifierIds = snapshot.draftModifierIds.toList().sorted()
                container.scrapbook.updateClaim(
                    claim.copy(
                        trickId = trickId,
                        contextId = contextId,
                        modifierIds = modifierIds,
                        outcome = snapshot.draftOutcome,
                        label = ClaimLabel.build(catalogue, trickId, contextId, modifierIds),
                        caption = captionToWrite(snapshot.draftCaption),
                    ),
                )
                // The spot is a separate write, and after the tags, so the
                // free text the rider typed becomes a spot of their own by
                // exactly the rule the add-clip flow uses.
                container.scrapbook.setClaimSpot(
                    claimId = claim.id,
                    spotId = snapshot.draftSpotId,
                    spotName = snapshot.draftSpotName.trim().takeIf { it.isNotEmpty() },
                    // §1/§2 of the fix (bug sweep 2026-09-15): the same fix
                    // `onSpotLocationPermission` already holds for ranking
                    // suggestions, now also stamping or back-filling the spot.
                    here = here,
                )
                // A published claim that has been re-tagged is a different
                // claim as far as its vouches are concerned: the content hash
                // has moved, so the old ones no longer stand and the new
                // version has to go out under the new hash. A spot that has
                // moved does not touch the hash, but the published event still
                // names the old park, so it is re-published just the same.
                if (PublishGate.isLive(snapshot.publication)) {
                    val tier = snapshot.claim?.visibility ?: Visibility.PRIVATE
                    if (tier != Visibility.PRIVATE) {
                        container.publisher.share(claim.id, tier)
                        container.outbox.kick()
                    }
                }
            }
            _state.update {
                val (error, shareMessage) = saveOutcome(
                    result = result,
                    previousShareMessage = it.shareMessage,
                    republishedMessage = republishedMessage(
                        wasPublished = PublishGate.isLive(snapshot.publication),
                        retagged = retagged,
                        spotChanged = spotChanged,
                        captionChanged = captionChanged,
                    ),
                )
                it.copy(busy = false, editingTags = false, error = error, shareMessage = shareMessage)
            }
        }
    }

    fun saveSticker() {
        val snapshot = _state.value
        val clip = snapshot.clip ?: return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                if (snapshot.needsRepublish()) container.publisher.requireLoggedIn()
                val updated = clip.copy(
                    stickerFrameMs = snapshot.draftStickerFrameMs,
                    stickerCropSize = snapshot.draftCropSize,
                )
                frames.rewriteSticker(updated, container.mediaStorage)
                container.scrapbook.updateClip(updated)

                // A published claim's sticker is on the network, and re-cutting
                // one does not move the clip's sha256 -- so the re-publish
                // path's blob reuse handed the old `stickerUrl` straight back
                // and everyone else went on seeing the frame the rider had
                // just replaced, with no way to push the new one. Clearing the
                // stored url is what unpicks that: the reuse gate carries the
                // sticker url off the row, so a row that names none cannot
                // republish one. Then the same re-queue [saveTags] does.
                val published = container.database.claimPublicationDao().byId(claimId)
                if (published != null && PublishGate.isLive(published)) {
                    container.database.claimPublicationDao().setBlob(
                        id = claimId,
                        blobSha256 = published.blobSha256,
                        blobUrl = published.blobUrl,
                        stickerUrl = null,
                        contentKeyHex = published.contentKeyHex,
                        publishedClipSha256 = published.publishedClipSha256,
                        blobServer = published.blobServer,
                    )
                    val tier = snapshot.claim?.visibility ?: Visibility.PRIVATE
                    if (tier != Visibility.PRIVATE) {
                        container.publisher.share(claimId, tier)
                        container.outbox.kick()
                    }
                }
            }
            _state.update {
                val (error, shareMessage) = saveOutcome(
                    result = result,
                    previousShareMessage = it.shareMessage,
                    republishedMessage = if (!PublishGate.isLive(snapshot.publication)) {
                        null
                    } else {
                        "Re-published with the new sticker frame."
                    },
                )
                it.copy(busy = false, editingSticker = false, error = error, shareMessage = shareMessage)
            }
        }
    }

    fun delete() {
        _state.update { it.copy(busy = true, deleted = true) }
        viewModelScope.launch {
            runCatching {
                // Not just a local delete: a shared claim is on relays that
                // have to be asked to drop it, and that request has to be
                // queued before the rider's next signal.
                container.publisher.deleteClaim(claimId)
                container.outbox.kick()
            }
                .onFailure { failure ->
                    _state.update { it.copy(busy = false, deleted = false, error = failure.userMessage(getApplication<Application>(), R.string.clip_delete_failed)) }
                }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    /**
     * Opens a subscription for vouches on this claim and mirrors them into the
     * state, alongside the hash they would have to match to still stand.
     */
    private fun watchVouches(address: String) {
        // One launch, closing before assigning. Two coroutines raced: the
        // close ran on one and the assignment on another, so two quick calls
        // -- a re-tag, a tier change -- could overwrite the field before the
        // first REQ had been closed, and leak it for the life of the process.
        val previous = vouchSubscription
        vouchSubscription = null
        viewModelScope.launch {
            runCatching { previous?.close() }
            runCatching { vouchSubscription = container.feed.watchClaim(address, container.appScope) }
        }
        vouchJob?.cancel()
        vouchJob = viewModelScope.launch {
            container.feed.observeVouches(address)
                .combine(container.friends.observeFriends()) { vouches, friends -> vouches to friends }
                .collect { (vouches, friends) ->
                // A vouch is somebody's word, so it is shown under their name
                // when the rider knows one. A bare pubkey says nothing about
                // whether the word is worth anything.
                val names = vouches.associate { vouch ->
                    vouch.voucherPubkey.lowercase() to displayNameFor(vouch.voucherPubkey, friends)
                }
                val wire = wireNow()
                _state.update {
                    it.copy(
                        vouches = vouches,
                        voucherNames = names,
                        currentContentHash = wire?.contentHash(),
                        currentSourceContentHash = wire?.sourceContentHash(),
                    )
                }
            }
        }
    }

    /**
     * The hash a vouch has to match to still stand.
     *
     * Recomputed from the claim as it is now rather than read off the stored
     * event: that is precisely what makes an edited claim's old vouches show as
     * stale (decisions-v0.2 §3).
     */
    private suspend fun contentHashNow(): String? = wireNow()?.contentHash()

    /**
     * The file "Send clip" hands to another app (§42): the clip's own file,
     * or -- for an accepted whole train -- a cut of the rider's segment, since
     * the train goes no further than the filmer sent it. Null when the cut
     * failed; the caller says the send did not work.
     */
    suspend fun sendableClipFile(clip: dev.forgesworn.skative.core.Clip): java.io.File? {
        val file = java.io.File(clip.filePath)
        if (clip.fileStartMs == null) return file
        val output = java.io.File(container.storage.cacheForSharing("sent-segments"), "${clip.id}.mp4")
        return runCatching {
            dev.forgesworn.skative.media.ClipTrimmer(getApplication())
                .trim(android.net.Uri.fromFile(file), clip.rangeStartInFileMs, clip.rangeEndInFileMs, output)
        }.getOrNull()
    }

    /** The claim as it would go on the wire right now, whether or not it ever will. */
    private suspend fun wireNow(): SkativeClaim? {
        val detail = container.scrapbook.claim(claimId) ?: return null
        val publication = container.database.claimPublicationDao().byId(claimId)
        val spot = detail.claim.spotId?.let { id ->
            container.scrapbook.observeSpots().first().firstOrNull { it.id == id }
        }
        return ClaimMapping.toWire(
            claim = detail.claim,
            clip = detail.clip,
            spot = spot,
            blobHash = publication?.blobSha256,
            blobUrls = listOfNotNull(publication?.blobUrl),
            stickerUrl = publication?.stickerUrl,
        )
    }

    private suspend fun witnessPayloadNow(): String? {
        val wire = wireNow() ?: return null
        return ClaimQrPayload.of(
            claim = wire,
            pubkeyHex = container.signers.activePubkey.value ?: return null,
            name = container.identity.profile.value.displayName,
        ).encode()
    }

    override fun onCleared() {
        vouchJob?.cancel()
        val subscription = vouchSubscription
        if (subscription != null) {
            container.appScope.launch { runCatching { subscription.close() } }
        }
        super.onCleared()
    }

    // ---- the game of SKATE by post (decisions-v0.2 §19) -------------------

    /** Opens the friend picker for "set this as a SKATE challenge", or closes it. */
    fun openChallengePicker(open: Boolean) {
        viewModelScope.launch {
            _state.update {
                it.copy(challengeChoices = if (open) container.friends.friends() else null)
            }
        }
    }

    /**
     * Opens a game with this clip as the set (§19).
     *
     * On the container's scope: the sheet closes in the same tap, and a game
     * half-opened by a cancelled coroutine would be a challenge the opponent
     * never receives with a row on this phone saying they did.
     */
    fun challengeWithThisClip(pubkey: String) {
        _state.update { it.copy(challengeChoices = null, busy = true) }
        container.appScope.launch {
            runCatching { container.games.startGameFromClip(pubkey, claimId) }
                .onSuccess {
                    container.outbox.kick()
                    _state.update { it.copy(busy = false, shareMessage = "Challenge sent.") }
                }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.userMessage(getApplication<Application>(), R.string.challenge_failed)) } }
        }
    }

    companion object {
        fun factory(application: Application, claimId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ClipViewModel(application, claimId) as T
            }
    }
}

/**
 * The error and the share message after a `saveTags`/`saveSticker` save,
 * kept mutually exclusive (review round 6): a save that fails must not leave
 * the previous save's "Re-published" showing behind the error, and a save
 * that succeeds always clears whatever error an earlier one left.
 *
 * [republishedMessage] is null when there is nothing to say about a
 * republish -- the claim was never published -- in which case a successful
 * save leaves [previousShareMessage] as it was rather than clearing it.
 */
/**
 * What `saveTags` writes for the note (§31): the draft trimmed, blank counted
 * as no note at all -- exactly how every claim's caption has always been
 * carried, written or not. A caption already holding this same trimmed text
 * comes back unchanged, so an edit that touched nothing else does not
 * perturb it.
 */
internal fun captionToWrite(draftCaption: String): String? = draftCaption.trim().takeIf { it.isNotEmpty() }

/**
 * Whether the edit changes what a vouch is a statement about (§3): the trick,
 * its context, its modifiers or the outcome -- exactly the fields inside
 * `SkativeClaim.contentHash`. The spot and the note are deliberately outside
 * that hash (see its own doc comment, and `SkativeClaimTest`'s "excludes"
 * case), so neither belongs here: an edit that only changes the spot, the
 * note, or both, must read as no retag at all -- not "vouches given for the
 * old version no longer count" for a version that did not change.
 */
internal fun isRetagged(
    trickId: String,
    contextId: String,
    modifierIds: List<String>,
    outcome: Outcome,
    claim: Claim,
): Boolean = trickId != claim.trickId ||
    contextId != claim.contextId ||
    modifierIds.sorted() != claim.modifierIds.sorted() ||
    outcome != claim.outcome

/**
 * The message `saveTags` shows after a republish (§31), honest about exactly
 * what moved rather than always naming the spot: a caption-only edit used to
 * say "Re-published with the new spot" beside a save that never touched the
 * spot, because the spot was the only thing the old "not retagged" branch had
 * ever had to talk about.
 *
 * Null when the claim was never published, in which case [saveOutcome] leaves
 * whatever share message was already showing.
 */
internal fun republishedMessage(
    wasPublished: Boolean,
    retagged: Boolean,
    spotChanged: Boolean,
    captionChanged: Boolean,
): String? = when {
    !wasPublished -> null
    retagged -> "Re-published. Vouches given for the old version no longer count."
    spotChanged && captionChanged -> "Re-published with the new spot and note. Your vouches still count."
    spotChanged -> "Re-published with the new spot. Your vouches still count."
    captionChanged -> "Re-published with the new note. Your vouches still count."
    else -> "Re-published. Your vouches still count."
}

internal fun saveOutcome(
    result: Result<Unit>,
    previousShareMessage: String?,
    republishedMessage: String?,
): Pair<String?, String?> = if (result.isFailure) {
    result.exceptionOrNull()?.message to null
} else {
    null to (republishedMessage ?: previousShareMessage)
}
