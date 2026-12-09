package dev.forgesworn.skative.ui.trick

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.Difficulty
import dev.forgesworn.skative.core.LinkKind
import dev.forgesworn.skative.core.SavedTutorial
import dev.forgesworn.skative.core.TutorialOrder
import dev.forgesworn.skative.core.UploadedTutorial
import dev.forgesworn.skative.core.TutorialVariantDefault
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.social.SaveTutorialResult
import dev.forgesworn.skative.social.UploadedTutorialItem
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.player.Shelf
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.TrickGoal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import dev.forgesworn.skative.data.db.storageKey
import kotlinx.coroutines.launch

/** One variant (context + modifiers) of the trick the rider has claimed. */
data class VariantUi(
    val contextId: String,
    val contextName: String,
    val modifierNames: List<String>,
    val state: ProgressionState,
    val clipCount: Int,
    val stickerPath: String,
    val mostRecentClaimId: String,
    /** The deck a tap opens: this variant's clips (§20b). */
    val variantKey: String,
    /** The id of this variant's row, on the page and in the player ([TrickShelves]). */
    val rowId: String = TrickShelves.variantRowId(variantKey),
)

/** One clip of the trick, as a card in a row of the page: a variant's, or the clip history. */
data class TrickClipUi(
    val claimId: String,
    val stickerPath: String,
    val performedAt: Long,
    val outcome: Outcome,
    val contextName: String,
)

/** A context the trick lists that the rider hasn't landed it on yet. */
data class NextVariantUi(val contextId: String, val contextName: String)

data class RelatedTrickUi(val trickId: String, val name: String)

data class ClipHistoryItemUi(
    val claimId: String,
    val contextName: String,
    val stickerPath: String,
    val performedAt: Long,
    /** The variant this clip belongs to: the deck its thumbnail opens (§20b). */
    val variantKey: String = "",
    val outcome: Outcome = Outcome.LANDED,
)

/**
 * One coach a rider could ask about this trick (decisions-v0.2 §21f).
 *
 * A row and a link, and nothing else. Skative does not rank coaches, does not
 * rate them and does not put them in touch with anybody -- tapping one opens
 * their listing, where §21d's attestations say what other people have said.
 */
data class TrickCoachUi(
    val spotId: String,
    val name: String,
    /** "One to one · Group, needs 3", or null when the listing did not say. */
    val formats: String?,
    /** The park the rider actually skates at that this coach covers. */
    val at: String,
)

/** One row of the trick page's Tutorials section (§41, §32a). No thumbnail: nothing contacts Google until a tap. */
data class TutorialRowUi(
    val key: String,
    /** The rider's own row's id; null for a friends' group, which has no menu. */
    val rowId: String?,
    val url: String,
    val title: String,
    val isPlaylist: Boolean,
    /** "Saved by Sam, Alex" or "Saved by 3 friends"; null for the rider's own. */
    val savedBy: String?,
    /** The variant, when it is not plain flat ground. Own rows only. */
    val variantLabel: String?,
    val shared: Boolean,
)

data class TutorialOptionUi(val id: String, val name: String)

/** The Tutorials section, and what the save sheet offers. */
data class TutorialsUiState(
    /** §32a's order: the rider's uploads, their links, friends' uploads, friends' links. */
    val rows: List<TutorialListItem> = emptyList(),
    val contexts: List<TutorialOptionUi> = emptyList(),
    val modifiers: List<TutorialOptionUi> = emptyList(),
    val defaultContextId: String = "flat",
)

data class TrickUiState(
    val sport: Sport,
    val trickId: String,
    val loading: Boolean = true,
    val found: Boolean = true,
    val name: String = "",
    val aliases: List<String> = emptyList(),
    val difficulty: Int = 0,
    val description: String = "",
    val yourVariants: List<VariantUi> = emptyList(),
    val nextVariants: List<NextVariantUi> = emptyList(),
    val relatedTricks: List<RelatedTrickUi> = emptyList(),
    val prerequisites: List<RelatedTrickUi> = emptyList(),
    val clipHistory: List<ClipHistoryItemUi> = emptyList(),
    /**
     * The page's rows, in screen order: each variant, then the clip history
     * ([TrickShelves.shelves]). The page draws its rows from these, and the
     * player pages the same ones; [clips] holds the cards by clip id.
     */
    val shelves: List<Shelf> = emptyList(),
    val clips: Map<String, TrickClipUi> = emptyMap(),
    val workingOnThis: Boolean = false,
    /**
     * Coaches who cover a spot this rider has actually used (§21f).
     *
     * Only shown while [workingOnThis]: §21f puts this "on a trick the rider
     * is working on", and a coaching line under every trick in the catalogue
     * would be an advert rather than an answer.
     */
    val coaches: List<TrickCoachUi> = emptyList(),
) {
    /**
     * The catalogue's difficulty as a rider can read it (`catalogue/schema.json`
     * declares it `minimum: 1, maximum: 10`).
     *
     * It used to be printed as `"★".repeat(difficulty)` against five stars, so
     * everything from 5 upwards came out five filled stars -- 311 of the 463
     * tricks in the three catalogues, two thirds of every sport, all looking
     * exactly as hard as each other. A hardflip (7), a 900 (10) and a backside
     * air (6) read the same. The rating is the only thing on this screen that
     * tells a rider how far off something is, so it says the number out loud
     * and keeps the five marks beside it as a rough bar, each mark worth two
     * points of the ten.
     *
     * Null when the trick carries no rating: five empty marks would be a
     * claim, and no rating is not one.
     */
    val difficultyLabel: String?
        get() = difficultyOutOfTen?.let { "Difficulty $it/10 ${difficultyMarks()}" }

    /** The same thing in words, for a screen reader. */
    val difficultyDescription: String?
        get() = difficultyOutOfTen?.let { "Difficulty $it out of 10" }

    private val difficultyOutOfTen: Int?
        get() = difficulty.takeIf { it in 1..10 }

    private fun difficultyMarks(): String = Difficulty.marks(difficulty)
}

/**
 * The trick discovery screen (spec §35): what's already achieved, what's a
 * realistic next step, and the trick's place in the catalogue's web of
 * relations.
 */
class TrickViewModel(
    application: Application,
    private val sport: Sport,
    private val trickId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(TrickUiState(sport = sport, trickId = trickId))
    val state: StateFlow<TrickUiState> = _state.asStateFlow()

    private val _tutorials = MutableStateFlow(TutorialsUiState())

    /** Saving a link is the rider's own, so it needs somebody logged in (a logged-out visitor sees no section). */
    val loggedIn: StateFlow<Boolean> = container.signers.activePubkey
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, container.signers.activePubkey.value != null)

    /** Own saves first, then friends' by how many saved them (§32a). Kept apart from [state], which is rebuilt whole. */
    val tutorials: StateFlow<TutorialsUiState> = _tutorials.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                container.tutorials.observeForTrick(sport, trickId),
                // Uploads go through the report filter like any friend's content: Hide is gone (and from
                // every count), Blur is listed with its flag line.
                TutorialUploads.judged(container.reportFilter, container.tutorialVideos.observeForTrick(sport, trickId)),
                container.friends.observeFriends(),
                container.scrapbook.observeClaims(sport),
            ) { saved, uploads, friends, claims -> listOf(saved, uploads, friends, claims) }
                .collect { (saved, uploads, friends, claims) ->
                    @Suppress("UNCHECKED_CAST")
                    publishTutorials(
                        saved as List<SavedTutorial>,
                        uploads as List<Pair<UploadedTutorialItem, Verdict>>,
                        friends as List<Friend>,
                        claims as List<ClaimDetail>,
                    )
                }
        }
        viewModelScope.launch {
            combine(
                container.scrapbook.observeClaims(sport),
                container.scrapbook.observeGoals(sport),
                // §3's threshold is a setting, so it has to be observed here
                // too or this screen would disagree with the bag.
                container.progressionPreferences.settings,
                // §21f's "Get coached": the directory, so the spots the rider
                // has landed things at can be turned into the coaches who
                // cover them. Observed rather than read once, because a coach
                // seed landing in a new APK should fill the line in while the
                // screen is open.
                container.spots.observeSpots(),
            ) { claims, goals, settings, spots -> listOf(claims, goals, settings, spots) }
                .collect { (claims, goals, settings, spots) ->
                    @Suppress("UNCHECKED_CAST")
                    _state.value = buildState(
                        claims as List<ClaimDetail>,
                        goals as List<TrickGoal>,
                        settings as ProgressionSettings,
                        spots as List<Spot>,
                    )
                }
        }
    }

    private suspend fun publishTutorials(
        saved: List<SavedTutorial>,
        uploads: List<Pair<UploadedTutorialItem, Verdict>>,
        friends: List<Friend>,
        claims: List<ClaimDetail>,
    ) {
        val catalogue = container.catalogue.catalogue(sport)
        val trick = catalogue.trick(trickId)
        val names = friends.associate { it.pubkey.lowercase() to it.displayName }
        val sections = TutorialUploads.sections(saved, uploads)
        val verdicts = uploads.associate { (item, verdict) -> item.tutorial.address to (item to verdict) }
        fun uploadRows(list: List<UploadedTutorial>) = list.mapNotNull { upload ->
            val (item, verdict) = verdicts[upload.address] ?: return@mapNotNull null
            TutorialListItem.Upload(
                TutorialUploads.row(
                    item,
                    verdict,
                    authorName = upload.fromPubkey?.let { names[it.lowercase()] ?: shortIdentifier(it) },
                    variantLabel = TutorialUploads.plainVariantLabel(catalogue, upload.contextId, upload.modifierIds),
                ),
            )
        }
        val ownLinks = sections.own.map { row ->
            TutorialListItem.Link(
                TutorialRowUi(
                    key = "own:${row.id}",
                    rowId = row.id,
                    url = row.url,
                    title = row.title,
                    isPlaylist = row.kind == LinkKind.PLAYLIST,
                    savedBy = null,
                    variantLabel = TutorialUploads.plainVariantLabel(catalogue, row.contextId, row.modifierIds),
                    shared = row.shared,
                ),
            )
        }
        val friendLinks = sections.friends.map { group ->
            TutorialListItem.Link(
                TutorialRowUi(
                    key = "friends:${group.url}",
                    rowId = null,
                    url = group.url,
                    title = group.title,
                    isPlaylist = group.kind == LinkKind.PLAYLIST,
                    savedBy = TutorialOrder.savedBy(group.savers.map { names[it.lowercase()] ?: shortIdentifier(it) }),
                    variantLabel = null,
                    shared = false,
                ),
            )
        }
        val contexts = trick?.contexts.orEmpty()
        _tutorials.value = TutorialsUiState(
            rows = uploadRows(sections.ownUploads) + ownLinks + uploadRows(sections.friendUploads) + friendLinks,
            contexts = contexts.map { TutorialOptionUi(it, catalogue.context(it)?.name ?: it) },
            modifiers = catalogue.modifiers.map { TutorialOptionUi(it.id, it.name) },
            defaultContextId = TutorialVariantDefault.context(
                contexts,
                claims.filter { it.claim.trickId == trickId }.map { it.claim.contextId },
            ) ?: "flat",
        )
    }

    /** The title YouTube gives [link], or null: the one request made at save time (§32c). */
    suspend fun fetchTutorialTitle(link: CleanResult.Ok): String? = container.youTubeOEmbed.title(link)

    fun saveTutorial(
        link: CleanResult.Ok,
        title: String,
        contextId: String,
        modifierIds: List<String>,
        share: Boolean,
        onResult: (SaveTutorialResult) -> Unit = {},
    ) {
        viewModelScope.launch {
            onResult(container.tutorials.save(link, title, sport, trickId, contextId, modifierIds, share))
        }
    }

    fun editTutorial(id: String, title: String, shared: Boolean) {
        viewModelScope.launch { container.tutorials.edit(id, title, shared) }
    }

    fun deleteTutorial(id: String) {
        viewModelScope.launch { container.tutorials.delete(id) }
    }

    fun toggleWorkingOnThis() {
        viewModelScope.launch {
            val current = _state.value
            if (current.workingOnThis) {
                // Clear every goal recorded for this trick, whatever context it was set on.
                goalsForTrick().forEach { container.scrapbook.clearGoal(sport, it.trickId, it.contextId) }
            } else {
                val trick = container.catalogue.trick(sport, trickId) ?: return@launch
                val contextId = if ("flat" in trick.contexts) "flat" else trick.contexts.firstOrNull() ?: return@launch
                container.scrapbook.setGoal(sport, trickId, contextId)
            }
        }
    }

    private suspend fun goalsForTrick(): List<TrickGoal> =
        container.scrapbook.observeGoals(sport).first().filter { it.trickId == trickId }

    private suspend fun buildState(
        claims: List<ClaimDetail>,
        goals: List<TrickGoal>,
        settings: ProgressionSettings,
        directory: List<Spot>,
    ): TrickUiState {
        val catalogue = container.catalogue.catalogue(sport)
        val trick = catalogue.trick(trickId)
            ?: return TrickUiState(sport = sport, trickId = trickId, loading = false, found = false)
        val storage = container.mediaStorage

        val trickClaims = TrickShelves.claimsOf(claims, sport, trickId)
        val labels = TrickShelves.labels(catalogue)
        val shelves = TrickShelves.shelves(trickClaims, settings, labels, getApplication<Application>().getString(R.string.clip_history))
        val variants = TrickShelves.variants(trickClaims, settings)
        val yourVariants = variants.map { variant ->
            val newest = variant.newest.claim
            VariantUi(
                contextId = variant.contextId,
                contextName = catalogue.context(variant.contextId)?.name ?: variant.contextId,
                modifierNames = variant.modifierIds.mapNotNull { catalogue.modifier(it)?.name },
                state = variant.state,
                clipCount = variant.details.size,
                stickerPath = storage.stickerFile(newest.clipId).absolutePath,
                mostRecentClaimId = newest.id,
                variantKey = variant.key,
            )
        }
        val clips = trickClaims.associate { detail ->
            detail.claim.id to TrickClipUi(
                claimId = detail.claim.id,
                stickerPath = storage.stickerFile(detail.claim.clipId).absolutePath,
                performedAt = detail.claim.performedAt,
                outcome = detail.claim.outcome,
                contextName = catalogue.context(detail.claim.contextId)?.name ?: detail.claim.contextId,
            )
        }
        val achievedContexts = variants.map { it.contextId }.toSet()
        val usedContextsAnyTrick = claims.map { it.claim.contextId }.toSet()
        val nextVariants = trick.contexts
            .filter { it !in achievedContexts }
            .sortedWith(
                compareByDescending<String> { it in usedContextsAnyTrick }.thenBy { catalogue.context(it)?.name ?: it },
            )
            .map { NextVariantUi(it, catalogue.context(it)?.name ?: it) }

        val related = trick.related.mapNotNull { id -> catalogue.trick(id)?.let { RelatedTrickUi(id, it.name) } }
        val prerequisites = trick.prerequisites.mapNotNull { id -> catalogue.trick(id)?.let { RelatedTrickUi(id, it.name) } }

        val clipHistory = TrickShelves.history(trickClaims)
            .map { detail ->
                ClipHistoryItemUi(
                    claimId = detail.claim.id,
                    contextName = catalogue.context(detail.claim.contextId)?.name ?: detail.claim.contextId,
                    stickerPath = storage.stickerFile(detail.claim.clipId).absolutePath,
                    performedAt = detail.claim.performedAt,
                    variantKey = detail.claim.variantKey.storageKey(),
                    outcome = detail.claim.outcome,
                )
            }

        return TrickUiState(
            sport = sport,
            trickId = trickId,
            loading = false,
            found = true,
            name = trick.name,
            aliases = trick.aliases,
            difficulty = trick.difficulty,
            description = trick.description,
            yourVariants = yourVariants,
            nextVariants = nextVariants,
            relatedTricks = related,
            prerequisites = prerequisites,
            clipHistory = clipHistory,
            shelves = shelves,
            clips = clips,
            workingOnThis = goals.any { it.trickId == trickId },
            coaches = if (goals.any { it.trickId == trickId }) coachesFor(claims, directory) else emptyList(),
        )
    }

    /**
     * §21f: "a 'Get coached' line on a trick the rider is working on, listing
     * coaches who cover a spot the rider has used".
     *
     * The spots come from the rider's own claims and nowhere near a relay --
     * this is a lookup in the local directory against a local list of places
     * they have landed things, and nothing about it is published or asked for.
     *
     * A coach that lists sports is filtered to this one: a BMX coach under a
     * skate trick is noise, and a coach that lists none is shown, because a
     * listing nobody has finished is still a listing.
     */
    private fun coachesFor(claims: List<ClaimDetail>, directory: List<Spot>): List<TrickCoachUi> {
        val used = claims.mapNotNull { it.claim.spotId?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        if (used.isEmpty()) return emptyList()
        val byId = directory.associateBy { it.id.lowercase() }
        return SpotCoaches.coveringAnyOf(directory, used)
            .filter { coach -> coach.sports.isEmpty() || coach.sports.any { it.equals(sport.id, ignoreCase = true) } }
            .mapNotNull { coach ->
                // Named after the park the rider knows, not after the whole
                // list: "covers Baldwins Lane" is the sentence that explains
                // why this coach is on this screen at all.
                val at = coach.covers.firstOrNull { it.lowercase() in used.map(String::lowercase) }
                    ?.let { byId[it.lowercase()]?.name }
                    ?: return@mapNotNull null
                TrickCoachUi(
                    spotId = coach.id,
                    name = coach.name,
                    formats = SpotCoaches.formatLine(coach),
                    at = at,
                )
            }
    }

    companion object {
        fun factory(application: Application, sport: Sport, trickId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TrickViewModel(application, sport, trickId) as T
            }
    }
}
