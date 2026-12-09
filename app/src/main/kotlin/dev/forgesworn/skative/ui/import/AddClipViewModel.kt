package dev.forgesworn.skative.ui.import

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Context as TrickContext
import dev.forgesworn.skative.core.Modifier as TrickModifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.ClipTrimmer
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.FrameSession
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.StickerCrop
import dev.forgesworn.skative.media.VideoImporter
import dev.forgesworn.skative.media.VideoPoster
import dev.forgesworn.skative.media.roll.TakeChoice
import dev.forgesworn.skative.ui.spots.SpotSuggestion
import dev.forgesworn.skative.ui.spots.SpotSuggestions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** The steps of the add-clip stepper, in order. */
enum class AddClipStep { PICK, TRIM, STICKER, TAG }

data class AddClipUiState(
    val sport: Sport,
    val step: AddClipStep = AddClipStep.PICK,
    val busy: Boolean = false,
    val sourceUri: Uri? = null,
    val source: SourceVideo? = null,
    // ---- candidates: look before you import (§7) -------------------------
    /**
     * The videos the picker handed back, as content URI strings.
     *
     * Strings and not `android.net.Uri` for the same reason
     * [SourceVideo.contentUri] is a string: it is what a content URI is on the
     * wire, it survives a comparison, and it keeps every decision the pick step
     * makes to ordinary Kotlin -- no Robolectric to test what a back gesture
     * does to a shortlist.
     *
     * Nothing here has been imported. Under §7 the sha256 of the whole file
     * and the metadata read *are* the import, and a rider who picked the wrong
     * one of four near-identical tries should not have paid for either.
     */
    val candidates: List<String> = emptyList(),
    /** The candidate the preview player is looping. */
    val selectedCandidate: String? = null,
    /** One decoded frame and duration per candidate, so the strip is not four open files. */
    val candidateFrames: Map<String, VideoPoster> = emptyMap(),
    // ----------------------------------------------------------------------
    val trimStartMs: Long = 0,
    val trimEndMs: Long = 0,
    /**
     * The stretch of the source the trim bar is *showing* -- not what is
     * selected, which is [trimStartMs]..[trimEndMs] (§25l).
     *
     * The slider's value range, the filmstrip's twelve frames and the scrub
     * all read from this, so a pinch that narrows it stretches the region
     * between the handles across the width and a three second cut out of a
     * three minute video can be made without the two handles landing in the
     * same pixel. Both zero means "not set", which [viewWindow] reads as the
     * whole source -- the full range, which is what the trim step opens on.
     */
    val viewStartMs: Long = 0,
    val viewEndMs: Long = 0,
    /**
     * The rider's own quarter turn, clockwise, on top of whatever the file claims.
     *
     * A phone that starts recording pointed at the ground has no gravity to
     * read and writes its guess into the file; every player honours it, and
     * the trick comes out on its side or upside down. This is the button that
     * says otherwise, and what it chooses is baked into the exported clip.
     */
    val rotation: Int = ClipRotation.NONE,
    val filmstrip: List<Bitmap> = emptyList(),
    /** Absolute position in the source video, converted to a clip offset on save. */
    val stickerFrameMs: Long = 0,
    val stickerPreview: Bitmap? = null,
    /**
     * The shape of the last sticker frame that was decoded, which is not the
     * same thing as [stickerPreview]'s: a preview can be null while the next
     * one decodes, and the crop still has to be clamped against a real frame
     * and the preview box still has to keep its shape. Zero until the first
     * frame lands.
     */
    val stickerFrameWidth: Int = 0,
    val stickerFrameHeight: Int = 0,
    /**
     * Whether [stickerPreview] is the settled frame or the coarse one decoded
     * while the scrub slider is still moving. The step swaps a coarse frame in
     * hard, so the picture keeps up with the finger, and fades the settled one
     * in, so the frame changing under a finger that has stopped does not read
     * as a jump.
     */
    val stickerPreviewPrecise: Boolean = false,
    /**
     * Where the sticker square sits, centred until the rider drags it.
     *
     * The frame's shape decides the centre, so these are replaced the moment a
     * source is picked; 0.2 is only the answer for a square one.
     */
    val cropX: Float = 0.2f,
    val cropY: Float = 0.2f,
    val cropSize: Float = StickerCrop.DEFAULT_SIZE,
    /** §16's "Your rolls" shelf: what the roll camera has kept, newest first. */
    val rolls: List<RollShelfItem> = emptyList(),
    /** How many quick keeps are waiting in To sort (§38b); the shelf links there when any are. */
    val toSortCount: Int = 0,
    val trickQuery: String = "",
    val trickResults: List<Trick> = emptyList(),
    /**
     * Trick ids the rider already has a claim for in this sport, landed or
     * bailed -- a bail is still evidence of attempting it. The tag step's
     * browse view puts these first in a "Yours" group, ahead of the rest of
     * the catalogue, without a second database read: it is derived from the
     * same [dev.forgesworn.skative.data.ScrapbookRepository.observeAllClaims]
     * collection [AddClipViewModel] already keeps for recent spots.
     */
    val yourTrickIds: Set<String> = emptySet(),
    val trick: Trick? = null,
    val contexts: List<TrickContext> = emptyList(),
    val preferredContextCount: Int = 0,
    val contextId: String? = null,
    val modifierGroups: List<Pair<ModifierGroup, List<TrickModifier>>> = emptyList(),
    val modifierIds: Set<String> = emptySet(),
    val outcome: Outcome = Outcome.LANDED,
    /**
     * The optional note on the trick (§31): whatever the tags do not already
     * say -- wind, which try, what went wrong. Blank saves as no caption at
     * all, same as every claim before this had one.
     */
    val caption: String = "",
    /** What is in the spot field: the picked spot's name, or free text. */
    val spotName: String = "",
    /** The picked spot, when the rider chose one from the directory. */
    val spotId: String? = null,
    val spotSuggestions: List<SpotSuggestion> = emptyList(),
    /** The brands the rider has tagged: whose board, whose wheels (§17). */
    val brandIds: List<String> = emptyList(),
    /** What the brand field currently holds. */
    val brandQuery: String = "",
    /** Every brand listing on the device, for the picker. */
    val brandListings: List<dev.forgesworn.skative.core.Spot> = emptyList(),
    /**
     * Who held the camera, when the rider wants them credited (GOAL Phase 1's
     * optional "filmed by").
     *
     * A friend's pubkey, or null for nobody. **A credit and nothing else**: it
     * queues no vouch, no offer and no publish. The filmer's automatic
     * witnessed-in-person vouch is a train's, and only a train's (§15) -- there
     * the app knows the filmer shot the clip because it watched them tag it.
     * Here it is the rider's own word about somebody who is not in the room,
     * and a vouch issued on one rider's say-so is not a witness.
     */
    val filmedByPubkey: String? = null,
    /** The friends this device knows, for the "Filmed by" picker. */
    val friends: List<dev.forgesworn.skative.social.Friend> = emptyList(),
    val spotLocationAsked: Boolean = false,
    val spotHasLocation: Boolean = false,
    val performedAt: Long = System.currentTimeMillis(),
    /**
     * Whether the video being tagged is a take this app still holds
     * (decisions-v0.2 §25m): a Keep that was written into the app's own
     * storage rather than the rider's gallery.
     *
     * What it gates is the one row on the save step: a picker import's source
     * is the rider's own file in their own gallery (§7) and nothing here ever
     * offers to do anything with it.
     */
    val takeInHand: Boolean = false,
    /** §25m's remembered answer: keep the full take in the gallery, or discard it. */
    val keepTakeInGallery: Boolean = false,
    /**
     * What happened to the take, when it was not what the rider asked for
     * (§25m).
     *
     * The clip is saved either way -- this is never a failure of the save --
     * so it is said on the way out rather than on a screen that is already
     * leaving: the add-clip screen shows it as the scrapbook comes back.
     */
    val takeNotice: String? = null,
    val saving: Boolean = false,
    val progress: Float = 0f,
    val progressStep: SaveStage? = null,
    val error: String? = null,
    val savedClaimId: String? = null,
) {
    val trimDurationMs: Long get() = (trimEndMs - trimStartMs).coerceAtLeast(0)

    /**
     * How long the source runs, as the trim bar has to treat it.
     *
     * Some files report no duration at all, and a selection can outrun a
     * duration that was read badly; the bar must still span whatever is
     * selected rather than collapsing to a point. This is the expression the
     * slider's value range always used, named once so the window maths and the
     * slider cannot disagree about where the end is.
     */
    val sourceDurationMs: Long get() = maxOf(source?.durationMs ?: 0L, trimEndMs, 1L)

    /** [viewStartMs]..[viewEndMs], clamped into the source -- the whole of it until a pinch says otherwise. */
    val viewWindow: TrimWindow
        get() = if (viewEndMs > viewStartMs) {
            TrimWindow.of(viewStartMs, viewEndMs, sourceDurationMs)
        } else {
            TrimWindow.full(sourceDurationMs)
        }

    /** The source as the rider has turned it: what the exported clip will be shaped like. */
    val turnedSourceSize: Pair<Int, Int>?
        get() = source?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { MediaGeometry.orientedSize(it.width, it.height, rotation) }

    /**
     * Whether the cut is long enough to be a clip, which is what the trim
     * step's Next is gated on.
     *
     * Its own value rather than a line inside [canSave], because the trim step
     * has to ask the question three steps before there is a trick to save: at
     * the trim, "have you picked enough video" is the whole of it.
     */
    val trimIsUsable: Boolean
        get() = sourceUri != null && trimDurationMs >= TrimSelection.minimumClipMs(sourceDurationMs)

    val canSave: Boolean get() = trick != null && contextId != null && trimIsUsable

    /** The brands already tagged, resolved to listings so a chip has a name. */
    val taggedBrands: List<dev.forgesworn.skative.core.Spot>
        get() = brandIds.mapNotNull { id -> brandListings.firstOrNull { it.id == id } }

    /** What the picker offers: brands matching what has been typed, minus the ones tagged. */
    val brandSuggestions: List<dev.forgesworn.skative.core.Spot>
        get() {
            val needle = brandQuery.trim()
            if (needle.isEmpty()) return emptyList()
            return brandListings
                .filter { it.id !in brandIds && it.name.contains(needle, ignoreCase = true) }
                .sortedBy { it.name.lowercase() }
                .take(BRAND_SUGGESTIONS)
        }

    /**
     * Whether what has been typed is a brand nobody has a listing for.
     *
     * §17 lets the tag step mint one: a rider's mate's board company is a
     * brand even though no directory has heard of it. Offered only when
     * nothing already matches, so the ordinary case is picking rather than
     * inventing a second row for a brand that exists.
     */
    val canAddTypedBrand: Boolean
        get() = brandQuery.trim().isNotEmpty() &&
            brandSuggestions.none { it.name.equals(brandQuery.trim(), ignoreCase = true) } &&
            taggedBrands.none { it.name.equals(brandQuery.trim(), ignoreCase = true) }

    /** The friend named in [filmedByPubkey], when this device still knows them. */
    val filmedByFriend: dev.forgesworn.skative.social.Friend?
        get() = filmedByPubkey?.let { pubkey -> friends.firstOrNull { it.pubkey == pubkey } }

    private companion object {
        /** As many rows as a picker should put on a step that already has four other fields. */
        const val BRAND_SUGGESTIONS = 8
    }
}

// --- the candidate machine (decisions-v0.2 §7) -----------------------------
//
// The pick step is a shortlist, not a commitment. These three are every
// decision it makes, written as plain functions on the state so they can be
// read in one place and tested without a phone.

/**
 * What the picker handed back, replacing whatever was on the shelf before.
 *
 * The first is playing because the picker returns them in the order they were
 * tapped, and the first tap is the rider's own best guess -- the preview is
 * there to confirm or overturn it, not to make them start by choosing again.
 * Frames for videos that are no longer on the shelf are dropped: a bitmap held
 * for a video nobody is looking at is memory spent on nothing.
 */
internal fun AddClipUiState.withCandidates(picked: List<String>): AddClipUiState = copy(
    step = AddClipStep.PICK,
    candidates = picked,
    selectedCandidate = picked.firstOrNull(),
    candidateFrames = candidateFrames.filterKeys { it in picked },
    error = null,
)

/**
 * Tapping a thumbnail. A candidate that is not on the shelf is ignored rather
 * than selected, so a tap that lands just after "Choose different videos"
 * replaced the set cannot put the preview on a video that is gone.
 */
internal fun AddClipUiState.withCandidateSelected(candidate: String): AddClipUiState =
    if (candidate in candidates) copy(selectedCandidate = candidate) else this

/**
 * One tap of the trim step's rotate button: a quarter turn clockwise.
 *
 * The crop is re-centred on the turned frame rather than carried over, because
 * a square two thirds of the way along a landscape frame means something else
 * entirely once that frame is portrait. A rider who had placed it will place
 * it again; a rider who had not gets the middle, which is where they left it.
 *
 * Four taps land back on upright, which is what makes the button safe to press
 * when you are not sure: there is no state to get lost in.
 */
internal fun AddClipUiState.turnedAQuarter(): AddClipUiState {
    val turn = ClipRotation.next(rotation)
    val turned = source?.takeIf { it.width > 0 && it.height > 0 }
        ?.let { MediaGeometry.orientedSize(it.width, it.height, turn) }
    val centred = StickerCrop.centred(turned?.first ?: 0, turned?.second ?: 0, cropSize)
    return copy(
        rotation = turn,
        cropX = centred.x,
        cropY = centred.y,
        cropSize = centred.size,
        // The last decoded frame is about to come back on its side, and a drag
        // that arrives before it must already clamp against the turned shape.
        stickerFrameWidth = stickerFrameHeight,
        stickerFrameHeight = stickerFrameWidth,
        // ...which also means the frame on screen is now the wrong way round
        // for the box it is in. Dropped rather than stretched: the step shows
        // that it is working until the turned frame lands.
        stickerPreview = null,
        stickerPreviewPrecise = false,
    )
}

/**
 * The crop square where the rider's finger has just put it, kept inside the
 * frame.
 *
 * Clamped against [AddClipUiState.stickerFrameWidth]/[AddClipUiState.stickerFrameHeight]
 * -- the last frame that was actually decoded -- rather than against the
 * preview bitmap, which is null for as long as the next frame takes to
 * arrive. Clamping against a 0x0 frame treats the square as a fraction of
 * nothing and throws it back towards the frame's short edge in the middle of
 * a drag, which is half of "it jumps after you've done it" (field report,
 * 2026-09-10).
 */
internal fun AddClipUiState.croppedTo(x: Float, y: Float, size: Float): AddClipUiState {
    val crop = StickerCrop.clamp(stickerFrameWidth, stickerFrameHeight, x, y, size)
    return copy(cropX = crop.x, cropY = crop.y, cropSize = crop.size)
}

/**
 * Where back goes, or null when the screen itself should close.
 *
 * The dogfood report is the argument: realising at the trim step that this is
 * the wrong try of the trick used to cost the whole screen and a fresh trip
 * through the system picker. Back now lands on the pick step with the same
 * shortlist still there, and it is the *second* back -- the one from the pick
 * step, where there is nothing left to reconsider -- that leaves.
 *
 * A save in flight is never intercepted: back falls through to
 * [AddClipViewModel.cancelSave], which abandons the trim and takes its
 * half-written files with it. Swallowing that back would strand the rider
 * under the progress overlay with no way out.
 */
internal fun AddClipUiState.steppedBack(): AddClipUiState? = when {
    saving -> null
    step == AddClipStep.PICK -> null
    else -> copy(step = AddClipStep.PICK)
}

/**
 * The trick ids [claims] carries for [sport], landed or bailed.
 *
 * The dogfood report behind this: "there are only twelve tricks" -- the tag
 * step's browse view answers it by showing the whole catalogue, and this is
 * what lets it put the rider's own tricks first. A bail counts the same as a
 * landing here; the in-the-bag rule is the place that cares about the
 * difference, not "have I tried this at all".
 */
internal fun yourTrickIds(claims: List<ClaimDetail>, sport: Sport): Set<String> =
    claims.filter { it.claim.sport == sport }.mapTo(mutableSetOf()) { it.claim.trickId }

/**
 * Throws away the files of a save that did not finish -- unless it did.
 *
 * The trim, the thumbnail and the sticker are all written before the row that
 * names them, so a save that stops half way leaves three files nothing will
 * ever mention again. Deleting them is right, and it was right until the save
 * *committed*: `withContext` throws `CancellationException` when the job is
 * cancelled after its block has completed, so a rider who tapped back in the
 * tail of one Room transaction had the video of a claim that was already in
 * their Bag deleted for good -- the player showed "that clip would not play",
 * the sticker was gone, and publishing it failed.
 *
 * So the row is the authority, and it is asked afterwards rather than
 * predicted: if the clip is in the scrapbook, its files are not partial and
 * nothing here may touch them. [committed] failing is read as "not committed",
 * which is the state the caller was already acting on.
 */
internal suspend fun discardPartialSave(
    clipId: String,
    committed: suspend (String) -> Boolean,
    delete: suspend (String) -> Unit,
) {
    if (committed(clipId)) return
    delete(clipId)
}

/** One kept roll on the pick step's shelf (decisions-v0.2 §16). */
data class RollShelfItem(
    val source: SourceVideo,
    val thumbnail: java.io.File?,
    val durationMs: Long,
    val capturedAt: Long?,
    /**
     * How many clips are already cut from this roll (§35 session 3, review).
     *
     * Also what decides whether "Remove" is offered on it at all: a roll's
     * own footage belongs to the rider's gallery and is never touched here,
     * but its clips are this app's own files, and a source with clips is
     * never one [ScrapbookRepository.removeRoll] will take -- the same rule
     * the dead-roll sweep already keeps.
     */
    val clipCount: Int = 0,
)

enum class SaveStage { TRIMMING, STICKER, WRITING }

/**
 * Drives the whole add-clip journey. Everything that decides anything lives
 * here or in :core; the composables only draw this state and send events.
 */
class AddClipViewModel(
    application: Application,
    private val sport: Sport,
    private val initialSpotId: String? = null,
    private val initialSourceVideoId: String? = null,
    /**
     * "Add a clip of this" on the trick page (decisions-v0.2 §35 review): the
     * tag step opens with this trick -- and, when given, this context --
     * already chosen, exactly as if the rider had picked them by hand. The
     * pick, trim and sticker steps ahead of it are untouched: they are about
     * the video, not the trick.
     */
    private val initialTrickId: String? = null,
    private val initialContextId: String? = null,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val importer = VideoImporter(application)
    private val trimmer = ClipTrimmer(application)
    private val frames = FrameExtractor(application)

    private val _state = MutableStateFlow(AddClipUiState(sport = sport))
    val state: StateFlow<AddClipUiState> = _state.asStateFlow()

    /**
     * The source file, held open while this screen works along it.
     *
     * The filmstrip and the sticker scrub both ask for frame after frame out
     * of one video, and a retriever opened per frame is what made the sticker
     * step arrive after the finger (field report, 2026-09-10). Opened lazily
     * on the first frame asked for, replaced when the rider picks another
     * source, and closed in [onCleared] -- so it survives a rotation, which a
     * session tied to the composition would not, and it never outlives the
     * screen.
     */
    private var frameSession: FrameSession? = null
    private var frameSessionUri: Uri? = null

    private var candidateFrameJob: Job? = null
    private var filmstripJob: Job? = null
    private var previewJob: Job? = null
    private var saveJob: Job? = null

    /** The clip id a save is currently writing files under, and nothing else. */
    private var savingClipId: String? = null

    /**
     * The clip whose file *is* a take (§25m), and the source video it belongs
     * to, while a save that reused it is still in flight.
     *
     * Because the reuse is a move, not a copy: from the moment the take
     * becomes `clips/<id>.mp4` it is the only copy of that footage, and
     * [discardPartialSave] deleting it -- a sticker that would not decode, a
     * back gesture in the tail of the save -- would take the rider's take with
     * their unfinished clip. So a save that does not finish puts it back.
     */
    private var adoptedTake: Pair<String, String>? = null
    private var pendingPreview: Pair<Long, Boolean>? = null

    // Declared before [init], and that is load-bearing: `viewModelScope` is
    // `Main.immediate`, so a collect started in init can be handed a replayed
    // value on the very thread that is still building this object -- before
    // the initialisers below the init block have run. Declared after it, these
    // were still JVM nulls when the first emission read them.
    private var allSpots: List<dev.forgesworn.skative.core.Spot> = emptyList()
    private var recentSpotIds: List<String> = emptyList()
    private var here: String? = null

    init {
        launchOrShow {
            val catalogue = container.catalogue.catalogue(sport)
            _state.update {
                it.copy(
                    trickResults = dev.forgesworn.skative.core.CatalogueSearch.tricks(catalogue, "", limit = SEARCH_LIMIT),
                    modifierGroups = dev.forgesworn.skative.core.CatalogueSearch.modifiersByGroup(catalogue),
                    contexts = catalogue.contexts,
                )
            }
        }
        launchOrShow {
            container.spots.observeSpots().collect { spots ->
                allSpots = spots
                // §17's picker reads the same scan: a brand is a spot-model
                // record, so there is no second query and no second list to
                // fall out of step with the directory.
                _state.update { it.copy(brandListings = dev.forgesworn.skative.core.SpotBrands.brands(spots)) }
                refreshSuggestions()
            }
        }
        launchOrShow {
            container.scrapbook.observeAllClaims().collect { claims ->
                recentSpotIds = claims
                    .sortedByDescending { it.claim.performedAt }
                    .mapNotNull { it.claim.spotId }
                    .distinct()
                    .take(RECENT_SPOTS)
                _state.update { it.copy(yourTrickIds = yourTrickIds(claims, sport)) }
                refreshSuggestions()
            }
        }
        launchOrShow {
            container.scrapbook.observeToSort().collect { rows -> _state.update { it.copy(toSortCount = rows.size) } }
        }
        launchOrShow {
            container.scrapbook.observeRolls().collect { rolls ->
                // The roll lives in the rider's gallery, and a rider can empty
                // their gallery. A row whose file has gone stays in the
                // scrapbook -- that is what a source video is for -- but it is
                // not offered as something to tag.
                val shelf = withContext(Dispatchers.IO) {
                    rolls.filter { container.rollLibrary.stillThere(it.contentUri) }
                        .map { source ->
                            RollShelfItem(
                                source = source,
                                thumbnail = container.rollLibrary.thumbnailFor(source.id).takeIf { it.exists() },
                                durationMs = source.durationMs,
                                capturedAt = source.capturedAt,
                                clipCount = container.database.clipDao().countForSource(source.id),
                            )
                        }
                }
                _state.update { it.copy(rolls = shelf) }
            }
        }
        launchOrShow {
            // GOAL Phase 1's "filmed by": the tag step offers the rider's
            // friends, or nobody. A rider with no friends yet never sees the
            // field rather than seeing an empty one.
            container.friends.observeFriends().collect { friends ->
                _state.update { state ->
                    state.copy(
                        friends = friends,
                        // The friend who filmed it was removed while the clip
                        // was being tagged: the credit goes with them.
                        filmedByPubkey = state.filmedByPubkey?.takeIf { pubkey ->
                            friends.any { it.pubkey == pubkey }
                        },
                    )
                }
            }
        }
        launchOrShow {
            // §25m's choice, as the rider last left it.
            container.rollPreferences.keepTakeInGallery.collect { keep ->
                _state.update { it.copy(keepTakeInGallery = keep) }
            }
        }
        initialSpotId?.let { preselect(it) }
        // "Tag now" on a kept roll arrives with the video already chosen (§16).
        initialSourceVideoId?.let { id ->
            launchOrShow { container.scrapbook.sourceVideo(id)?.let { useSource(it) } }
        }
        // The trick page's "Add a clip of this", and a "next variant" chip
        // that names both a trick and the context it wants (§35 review).
        // Mirrors [onTrickSelected] rather than calling it and
        // [onContextSelected] in turn: those are two separate state updates,
        // and a rider's own later tap racing the async one here should not
        // decide which of the two wins.
        initialTrickId?.let { trickId ->
            launchOrShow {
                val trick = container.catalogue.trick(sport, trickId) ?: return@launchOrShow
                val ordered = container.catalogue.contextsFor(sport, trickId)
                _state.update {
                    it.copy(
                        trick = trick,
                        trickQuery = trick.name,
                        contexts = ordered,
                        preferredContextCount = trick.contexts.size,
                        contextId = initialContextId?.takeIf { id -> ordered.any { context -> context.id == id } }
                            ?: trick.contexts.firstOrNull(),
                    )
                }
            }
        }
    }

    /**
     * A screen's own start-up work, and what happens to it when it fails.
     *
     * Everything in [init] is a read: the catalogue out of the APK's assets,
     * and three `collect`s on database flows. An exception in one of those is
     * an exception in a bare `viewModelScope.launch`, which nothing catches --
     * it goes to the thread's default handler and closes the app, from a
     * screen the rider has just this second opened, with no dialog, no message
     * and nothing to tell them apart from a crash and a phone doing something
     * odd. A shelf, a spot list or a trick list that cannot be read is worth
     * saying out loud on the screen that wanted it; it is not worth the
     * process.
     *
     * The message is the first failure's, not the latest: whatever went wrong
     * first is the thing worth reporting, and a later failure caused by it
     * would only bury it.
     */
    private fun launchOrShow(work: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                work()
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                // The screen is going, not failing.
                throw cancellation
            } catch (failure: Throwable) {
                // Logged as well as shown: the message on the card is for the
                // rider, and the stack trace is for whoever is handed the
                // phone afterwards and asked why the screen was empty.
                android.util.Log.w(TAG, "add-clip start-up failed", failure)
                _state.update { it.copy(busy = false, error = it.error ?: failure.readable()) }
            }
        }
    }


    private fun preselect(spotId: String) {
        viewModelScope.launch {
            container.spots.spot(spotId)?.let { spot ->
                _state.update { it.copy(spotId = spot.id, spotName = spot.name, spotSuggestions = emptyList()) }
            }
        }
    }

    // --- step 1: pick ------------------------------------------------------
    //
    // Everything down to the next banner is the candidate shortlist (§7).
    // It is grouped so that the rest of this view model can be edited around
    // it without either half having to know the other exists.

    /**
     * The picker's answer: up to eight videos, none of them imported.
     *
     * An empty list means the rider backed out of the picker, and backing out
     * of the picker is not the same as throwing away the shortlist they were
     * already looking at -- so it leaves the state alone.
     */
    fun onVideosPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val picked = uris.map(Uri::toString)
        _state.update { it.withCandidates(picked) }
        loadCandidateFrames(picked)
    }

    fun onCandidateSelected(candidate: String) = _state.update { it.withCandidateSelected(candidate) }

    /** "Use this one": the confirmed candidate, and only it, is worth a sha256. */
    fun useSelectedCandidate() {
        val confirmed = _state.value.selectedCandidate ?: return
        onVideoPicked(Uri.parse(confirmed))
    }

    /**
     * Back. Returns false when there was nothing to step back to and the caller
     * should close the screen instead -- see [steppedBack] for which is which.
     */
    fun onBack(): Boolean {
        val next = _state.value.steppedBack() ?: return false
        _state.update { next }
        return true
    }

    /**
     * A frame and a duration for each candidate, one file at a time.
     *
     * Serial rather than a job per candidate: MediaMetadataRetriever decodes
     * are the expensive thing on a phone that is also playing the first
     * candidate, and the strip fills left to right, which is the order the
     * rider reads it in anyway. Cancelled wholesale when the set is replaced.
     */
    private fun loadCandidateFrames(picked: List<String>) {
        candidateFrameJob?.cancel()
        candidateFrameJob = viewModelScope.launch {
            picked.forEach { candidate ->
                if (candidate in _state.value.candidateFrames) return@forEach
                val poster = runCatching { frames.poster(Uri.parse(candidate)) }.getOrNull() ?: return@forEach
                _state.update { current ->
                    // The set may have been replaced while this was decoding.
                    if (candidate in current.candidates) {
                        current.copy(candidateFrames = current.candidateFrames + (candidate to poster))
                    } else {
                        current
                    }
                }
            }
        }
    }

    // --- the shortlist ends here -------------------------------------------

    fun onVideoPicked(uri: Uri) {
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { importer.import(uri) }
                .onSuccess { source ->
                    val end = if (source.durationMs > 0) minOf(source.durationMs, DEFAULT_TRIM_MS) else DEFAULT_TRIM_MS
                    val centred = StickerCrop.centred(source.width, source.height)
                    _state.update {
                        it.copy(
                            busy = false,
                            step = AddClipStep.TRIM,
                            sourceUri = uri,
                            source = source,
                            trimStartMs = 0,
                            trimEndMs = end,
                            // The bar opens on the whole of the new video, not
                            // on wherever the last one was pinched to.
                            viewStartMs = 0,
                            viewEndMs = source.durationMs,
                            // A new source is a new argument about which way
                            // is up; the last one's answer does not carry.
                            rotation = ClipRotation.NONE,
                            stickerFrameMs = end / 2,
                            cropX = centred.x,
                            cropY = centred.y,
                            cropSize = centred.size,
                            // The source's own shape, so the very first drag
                            // clamps against the frame rather than waiting for
                            // one to be decoded -- and the last video's frame
                            // goes, rather than being drawn in a box shaped
                            // for this one.
                            stickerFrameWidth = source.width,
                            stickerFrameHeight = source.height,
                            stickerPreview = null,
                            stickerPreviewPrecise = false,
                            // The rider's own file in their own gallery (§7);
                            // §25m has nothing to offer about it.
                            takeInHand = false,
                            performedAt = SessionGrouper.captureTimeOf(source.capturedAt, System.currentTimeMillis()),
                        )
                    }
                    loadFilmstrip()
                    loadStickerPreview()
                }
                .onFailure { failure ->
                    _state.update { it.copy(busy = false, error = failure.readable()) }
                }
        }
    }

    /** A roll off the shelf, or the one "Tag now" named: already imported, so nothing to read. */
    fun onRollPicked(item: RollShelfItem) {
        viewModelScope.launch { useSource(item.source) }
    }

    /**
     * Takes a roll off the shelf, for good (§35 session 3, review).
     *
     * Only ever a roll with nothing cut from it -- [RollShelfItem.clipCount]
     * is what the row's own "Remove" gates on, and [ScrapbookRepository
     * .removeRoll] holds the same rule at the one place it actually matters.
     * The list updates on its own: it is built off `observeRolls`, which the
     * delete row leaving the table already drives. The roll's own files go
     * with the row (take, thumbnail, notes), unless a train is built from it;
     * left, they would be unreachable footage until the §25m sweep got to them.
     */
    fun removeRoll(item: RollShelfItem) {
        viewModelScope.launch {
            val id = item.source.id
            if (!container.scrapbook.removeRoll(id)) return@launch
            val inTrain = id in container.database.trainDao().sourceVideoIds() ||
                id in container.database.lineDao().sourceVideoIds()
            if (!inTrain) withContext(Dispatchers.IO) { container.mediaStorage.deleteRollFiles(id) }
        }
    }

    /**
     * Takes a [SourceVideo] that is already in the scrapbook and opens the
     * trim step on the whole of it. §16 wants the full range preselected: a
     * kept roll *is* the trim the rider asked for, and anything narrower would
     * be the app second-guessing the window they chose.
     */
    private suspend fun useSource(source: SourceVideo) {
        val uri = source.contentUri?.let(Uri::parse)
        // The file is opened to see whether it is still there, and opening a
        // file is not something the main thread does.
        val there = uri != null && withContext(Dispatchers.IO) {
            container.rollLibrary.stillThere(source.contentUri)
        }
        // §25m: is this a take the app is still holding, or footage that has
        // already been dealt with -- kept in the gallery, or cut from an
        // import? Only the first has a choice left to make.
        val take = withContext(Dispatchers.IO) { takeFileOf(source) }
        // A roll whose duration will not read is refused here rather than at
        // the save. `coerceAtLeast(1)` opened the trim step on a one
        // millisecond clip, the trim produced a file with no frame in it, and
        // the rider was shown "no frame at 0ms" after waiting for an export --
        // when the honest answer was the same one a missing file gets.
        if (uri == null || !there || source.durationMs <= 0) {
            _state.update { it.copy(error = getApplication<Application>().getString(R.string.roll_missing)) }
            return
        }
        val end = source.durationMs
        val centred = StickerCrop.centred(source.width, source.height)
        _state.update {
            it.copy(
                busy = false,
                step = AddClipStep.TRIM,
                sourceUri = uri,
                source = source,
                trimStartMs = 0,
                trimEndMs = end,
                viewStartMs = 0,
                viewEndMs = end,
                rotation = ClipRotation.NONE,
                stickerFrameMs = end / 2,
                cropX = centred.x,
                cropY = centred.y,
                cropSize = centred.size,
                stickerFrameWidth = source.width,
                stickerFrameHeight = source.height,
                stickerPreview = null,
                stickerPreviewPrecise = false,
                takeInHand = take != null,
                error = null,
                performedAt = SessionGrouper.captureTimeOf(source.capturedAt, System.currentTimeMillis()),
            )
        }
        loadFilmstrip()
        loadStickerPreview()
    }

    // --- step 2: trim ------------------------------------------------------

    /**
     * A handle moved. The screen sends the handle it moved and the other
     * handle's existing value, and [TrimSelection.moved] works out which was
     * which and stops the mover [TrimSelection.MIN_CLIP_MS] short of the
     * other -- a floor that only started to matter once §25l let the rider
     * pinch two seconds of video across the whole width.
     */
    fun onTrimChanged(startMs: Long, endMs: Long) {
        _state.update { current ->
            val cut = TrimSelection.moved(
                currentStartMs = current.trimStartMs,
                currentEndMs = current.trimEndMs,
                startMs = startMs,
                endMs = endMs,
                sourceDurationMs = current.sourceDurationMs,
            )
            val sticker = current.stickerFrameMs.coerceIn(cut.first, cut.last)
            current.copy(trimStartMs = cut.first, trimEndMs = cut.last, stickerFrameMs = sticker)
        }
    }

    /**
     * No filmstrip re-extract here any more: since §25l the strip is cut for
     * the *view window*, not for the selection, so moving a handle does not
     * change a single frame of it. Twelve decodes per settled drag, saved.
     */
    fun onTrimSettled() {
        loadStickerPreview()
    }

    // --- step 2: the view window (§25l) ------------------------------------

    /**
     * A pinch on the timeline. [focusFraction] is where the fingers are across
     * the bar's width and [factor] the gesture's own zoom -- above 1 the
     * fingers are spreading, which narrows the window.
     */
    fun onTimelineZoom(focusFraction: Float, factor: Float) =
        updateWindow { window, sourceMs -> window.zoomedBy(factor, focusFraction, sourceMs) }

    /** A one-finger drag along a zoomed-in timeline, as a fraction of the window's width. */
    fun onTimelinePan(deltaFraction: Float) =
        updateWindow { window, sourceMs -> window.pannedBy(deltaFraction, sourceMs) }

    /**
     * The fingers are off: re-cut the twelve frames for wherever the window
     * ended up. Only here, never per gesture frame -- a pinch asks for a new
     * window sixty times a second and a filmstrip costs twelve decodes.
     */
    fun onTimelineSettled() = loadFilmstrip()

    private inline fun updateWindow(change: (TrimWindow, Long) -> TrimWindow) {
        _state.update { current ->
            val window = change(current.viewWindow, current.sourceDurationMs)
            current.copy(viewStartMs = window.startMs, viewEndMs = window.endMs)
        }
    }

    /**
     * One tap of the rotate button: a quarter turn clockwise.
     *
     * The crop is re-centred rather than carried over, because a square that
     * was two thirds of the way along a landscape frame means something else
     * entirely once that frame is portrait; a rider who has already placed it
     * will place it again, and a rider who has not gets the middle, which is
     * where they wanted it.
     */
    fun onRotateClicked() {
        _state.update { it.turnedAQuarter() }
        loadFilmstrip()
        loadStickerPreview()
    }

    // --- step 3: sticker ---------------------------------------------------

    /**
     * Called for every pixel the scrub slider moves, so the decode is coarse
     * (nearest keyframe) and throttled to one in flight; intermediate requests
     * are dropped and the latest one always runs.
     */
    fun onStickerFrameChanged(absoluteMs: Long) {
        _state.update { it.copy(stickerFrameMs = absoluteMs) }
        requestStickerPreview(absoluteMs, precise = false)
    }

    /** On release, settle on the exact frame the finger left. */
    fun onStickerFrameSettled() = loadStickerPreview()

    /**
     * [x] and [y] are fractions of the displayed frame's width and height;
     * [size] is the square's side as a fraction of the frame's *shorter* side.
     * Clamping has to know the frame's shape or the square stops short of the
     * long axis' far edge (the right edge on a landscape frame).
     */
    fun onCropChanged(x: Float, y: Float, size: Float) {
        _state.update { it.croppedTo(x, y, size) }
    }

    // --- step 4: tag -------------------------------------------------------

    fun onTrickQueryChanged(query: String) {
        _state.update { it.copy(trickQuery = query) }
        viewModelScope.launch {
            val results = container.catalogue.searchTricks(sport, query, SEARCH_LIMIT)
            _state.update { it.copy(trickResults = results) }
        }
    }

    fun onTrickSelected(trick: Trick) {
        viewModelScope.launch {
            val ordered = container.catalogue.contextsFor(sport, trick.id)
            _state.update {
                it.copy(
                    trick = trick,
                    trickQuery = trick.name,
                    contexts = ordered,
                    preferredContextCount = trick.contexts.size,
                    contextId = it.contextId?.takeIf { id -> ordered.any { context -> context.id == id } }
                        ?: trick.contexts.firstOrNull(),
                )
            }
        }
    }

    fun onContextSelected(contextId: String) = _state.update { it.copy(contextId = contextId) }

    fun onModifierToggled(modifierId: String) = _state.update { current ->
        val next = if (modifierId in current.modifierIds) {
            current.modifierIds - modifierId
        } else {
            current.modifierIds + modifierId
        }
        current.copy(modifierIds = next)
    }

    fun onOutcomeChanged(outcome: Outcome) = _state.update { it.copy(outcome = outcome) }

    /** The note field (§31). */
    fun onCaptionChanged(caption: String) = _state.update { it.copy(caption = caption) }

    /**
     * The spot field is a picker with free text as its fallback.
     *
     * Typing clears any picked spot -- the rider is looking for something
     * else -- and the text that is left standing at save time still becomes a
     * spot of their own, which is how it worked before the directory existed
     * and is still the only thing that works for the bank behind the shops.
     */
    fun onSpotNameChanged(name: String) {
        _state.update { it.copy(spotName = name, spotId = null) }
        refreshSuggestions()
    }

    fun onSpotPicked(suggestion: SpotSuggestion) {
        _state.update { it.copy(spotId = suggestion.id, spotName = suggestion.name, spotSuggestions = emptyList()) }
    }

    /** Keeps the typed name as a new spot of the rider's own, made when the clip is saved. */
    fun onKeepSpotAsNew() = _state.update { it.copy(spotId = null, spotSuggestions = emptyList()) }

    // ---- brands (§17) ----------------------------------------------------

    fun onBrandQuery(value: String) = _state.update { it.copy(brandQuery = value) }

    fun addBrand(brandId: String) = _state.update {
        if (brandId in it.brandIds) it else it.copy(brandIds = it.brandIds + brandId, brandQuery = "")
    }

    fun removeBrand(brandId: String) = _state.update { it.copy(brandIds = it.brandIds - brandId) }

    /**
     * Tags a brand nobody has a listing for yet (§17).
     *
     * The id is a slug of the name and nothing else, so two riders a hundred
     * miles apart who type "Death Skateboards" produce the same
     * `brand:death-skateboards` -- otherwise the brand's page splits in two
     * and neither half has all the clips. The listing is written locally and
     * unclaimed; nothing is published about it by tagging.
     */
    fun addTypedBrand() {
        val typed = _state.value.brandQuery.trim()
        val id = dev.forgesworn.skative.core.SpotBrands.slugId(typed) ?: return
        viewModelScope.launch {
            runCatching { container.spots.ensureBrandListing(id, typed) }
            _state.update {
                if (id in it.brandIds) it.copy(brandQuery = "") else it.copy(brandIds = it.brandIds + id, brandQuery = "")
            }
        }
    }

    fun onSpotLocationPermission(granted: Boolean) {
        _state.update { it.copy(spotLocationAsked = true) }
        if (!granted) return
        viewModelScope.launch {
            here = dev.forgesworn.skative.ui.spots.CoarseLocation.geohash(getApplication())
            _state.update { it.copy(spotHasLocation = here != null) }
            refreshSuggestions()
        }
    }

    private fun refreshSuggestions() {
        _state.update {
            it.copy(
                spotSuggestions = SpotSuggestions.of(
                    spots = allSpots,
                    typed = it.spotName,
                    here = here,
                    recentSpotIds = recentSpotIds,
                ),
            )
        }
    }

    /**
     * Credits a friend with holding the camera, or nobody ([pubkey] null).
     *
     * Tapping the friend who is already credited clears it, so the field can
     * be undone without a second control. Nothing else happens: no vouch, no
     * offer, no publish -- see [AddClipUiState.filmedByPubkey].
     */
    fun onFilmedByChosen(pubkey: String?) = _state.update {
        it.copy(filmedByPubkey = pubkey?.takeIf { chosen -> chosen != it.filmedByPubkey })
    }

    fun onPerformedAtChanged(timestamp: Long) = _state.update { it.copy(performedAt = timestamp) }

    /**
     * §25m's one row on the save step: what becomes of the take this clip was
     * cut out of. Remembered, so the filmer who keeps their takes is asked
     * once rather than once a trick.
     */
    fun onKeepTakeChanged(keep: Boolean) {
        _state.update { it.copy(keepTakeInGallery = keep) }
        viewModelScope.launch { container.rollPreferences.setKeepTakeInGallery(keep) }
    }

    fun onStepSelected(step: AddClipStep) {
        if (step == AddClipStep.PICK || _state.value.sourceUri != null) {
            _state.update { it.copy(step = step) }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    // --- save --------------------------------------------------------------

    fun save() {
        val snapshot = _state.value
        if (!snapshot.canSave || snapshot.saving) return
        // Minted here rather than inside the write so that a save which does
        // not finish knows which files to take with it.
        val clipId = UUID.randomUUID().toString()
        savingClipId = clipId
        _state.update { it.copy(saving = true, error = null, progress = 0f, progressStep = SaveStage.TRIMMING) }

        saveJob = viewModelScope.launch {
            try {
                val claimId = writeClip(snapshot, clipId)
                savingClipId = null
                _state.update { it.copy(saving = false, savedClaimId = claimId) }
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                // [cancelSave] and [onCleared] do the tidying; this coroutine
                // is on its way out and must not pretend the save failed.
                throw cancellation
            } catch (failure: Throwable) {
                savingClipId = null
                // The trim, the thumbnail and the sticker are all written
                // before the row that names them, so a failure here leaves
                // files nothing will ever reference -- and the retry mints a
                // new id rather than landing on this one.
                discardPartialSave(clipId)
                // The tagging is not lost: only the save is undone, so the
                // rider can retry without typing everything again.
                _state.update { it.copy(saving = false, progressStep = null, error = failure.readable()) }
            }
        }
    }

    /**
     * The rider left while a save was running.
     *
     * Cancelled rather than left to finish: the screen it would report back to
     * is gone, and half a trim is worth less than the storage it holds. The
     * cleanup runs on the container's scope because this view model is about
     * to be cleared with it.
     */
    fun cancelSave() {
        val clipId = savingClipId ?: return
        savingClipId = null
        val job = saveJob
        saveJob = null
        job?.cancel()
        _state.update { it.copy(saving = false, progress = 0f, progressStep = null) }
        // Joined before the discard looks: a save already inside its
        // uncancellable commit finishes it, and the discard must then see the
        // row and leave the files alone rather than delete the video under it.
        container.appScope.launch {
            job?.join()
            discardPartialSave(clipId)
        }
    }

    private suspend fun discardPartialSave(clipId: String) = withContext(Dispatchers.IO) {
        discardPartialSave(
            clipId = clipId,
            committed = { id -> runCatching { container.database.clipDao().byId(id) != null }.getOrDefault(false) },
            delete = { id ->
                runCatching {
                    giveTheTakeBack(id)
                    container.mediaStorage.deletePartial(id)
                }
            },
        )
    }

    /**
     * Hands a reused take back to `takes` when the save it was part of did not
     * finish (§25m).
     *
     * The clip file and the take are the same file, so this is a rename back
     * rather than a copy, and it runs before [MediaStorage.deletePartial]
     * -- which would otherwise delete footage the rider still has every right
     * to expect on their shelf.
     */
    private fun giveTheTakeBack(clipId: String) {
        val sourceId = adoptedTake?.takeIf { it.first == clipId }?.second ?: return
        adoptedTake = null
        val storage = container.mediaStorage
        runCatching { TakeChoice.reclaim(storage.clipFile(clipId), storage.takeFile(sourceId)) }
        // Whether or not the file came back: the note was about a save that is
        // over, and a stale marker would have the next launch look for a clip
        // that is never coming.
        runCatching { storage.takeMarker(sourceId).delete() }
    }

    override fun onCleared() {
        // The source file goes with the screen. A decode already running owns
        // the retriever and gives it back as it finishes; this does not wait,
        // and the release itself happens off this thread ([releaseSession]).
        closeFrameSession()
        // The screen can go without anyone tapping back -- a process death's
        // recreation, a deep link -- and the files are just as orphaned.
        savingClipId?.let { clipId ->
            savingClipId = null
            val job = saveJob
            saveJob = null
            job?.cancel()
            // [cancelSave]'s reason: wait out a commit already under way.
            container.appScope.launch {
                job?.join()
                discardPartialSave(clipId)
            }
        }
        super.onCleared()
    }

    private suspend fun writeClip(snapshot: AddClipUiState, clipId: String): String {
        val source = requireNotNull(snapshot.source)
        val uri = requireNotNull(snapshot.sourceUri)
        val trick = requireNotNull(snapshot.trick)
        val contextId = requireNotNull(snapshot.contextId)
        val storage = container.mediaStorage
        val clipFile = storage.clipFile(clipId)

        _state.update { it.copy(progressStep = SaveStage.TRIMMING, progress = 0f) }
        // §25m's last piece of waste: when the cut is the whole take and
        // nothing needs re-encoding, the take *is* the clip, and the export
        // would write a second identical file beside it.
        val take = withContext(Dispatchers.IO) { takeFileOf(source) }
        val reusedTake = withContext(Dispatchers.IO) {
            TakeChoice.clipFileFrom(
                take = take,
                clipFile = clipFile,
                reuse = TakeChoice.reusesTake(
                    takeInHand = take != null,
                    trimStartMs = snapshot.trimStartMs,
                    trimEndMs = snapshot.trimEndMs,
                    durationMs = source.durationMs,
                    rotationDegrees = snapshot.rotation,
                    width = source.width,
                    height = source.height,
                ),
                marker = storage.takeMarker(source.id),
                onReuse = { adoptedTake = clipId to source.id },
            ) {
                trimmer.trim(
                    sourceUri = uri,
                    startMs = snapshot.trimStartMs,
                    endMs = snapshot.trimEndMs,
                    output = clipFile,
                    sourceWidth = source.width,
                    sourceHeight = source.height,
                    rotationDegrees = snapshot.rotation,
                    onProgress = { fraction -> _state.update { it.copy(progress = fraction) } },
                )
            }
        }

        // Measured, not predicted (§14, and STATUS's MG1): the encoder is
        // allowed to disagree with the size we asked for, and a `dim` taken
        // from the source is what letterboxes a clip in somebody else's
        // client. Null if the file will not say, which publishes no `dim`.
        val written = frames.sizeOf(clipFile)

        _state.update { it.copy(progressStep = SaveStage.STICKER, progress = 1f) }
        val stickerOffsetMs = (snapshot.stickerFrameMs - snapshot.trimStartMs)
            .coerceIn(0, snapshot.trimDurationMs)
        // The trim hands control back on Main -- Transformer's listener runs
        // there -- and everything left is disk: two JPEG writes, a SHA-256 of
        // the whole clip, and the rows. Hashing 40 MB on the main thread is a
        // second of dropped frames on the very screen showing the progress bar.
        return withContext(Dispatchers.IO) {
            frames.writeStickerAndThumbnail(
                video = clipFile,
                frameMs = stickerOffsetMs,
                cropX = snapshot.cropX,
                cropY = snapshot.cropY,
                cropSize = snapshot.cropSize,
                thumbnail = storage.thumbFile(clipId),
                sticker = storage.stickerFile(clipId),
            )

            _state.update { it.copy(progressStep = SaveStage.WRITING) }
            val catalogue = container.catalogue.catalogue(sport)
            val modifierIds = snapshot.modifierIds.toList().sorted()
            val clip = Clip(
                id = clipId,
                sourceVideoId = source.id,
                trimStartMs = snapshot.trimStartMs,
                trimEndMs = snapshot.trimEndMs,
                filePath = clipFile.absolutePath,
                thumbnailPath = storage.thumbFile(clipId).absolutePath,
                stickerFrameMs = stickerOffsetMs,
                stickerCropX = snapshot.cropX,
                stickerCropY = snapshot.cropY,
                stickerCropSize = snapshot.cropSize,
                sha256 = FileHash.sha256(clipFile),
                createdAt = System.currentTimeMillis(),
                width = written?.first,
                height = written?.second,
                rotation = snapshot.rotation,
            )

            // Uncancellable, because the tail of this call is the window the
            // rider's back gesture used to land in: `withContext` throws
            // `CancellationException` when the job is cancelled *after* its
            // block has finished, so a save that had committed its Room
            // transaction still reported itself as cancelled -- and [cancelSave]
            // deleted the video of a claim that was by then in the Bag.
            // A back gesture that landed before this point stops the save
            // here, before the row exists; one that lands after it waits for
            // the commit (see [cancelSave]).
            kotlin.coroutines.coroutineContext.ensureActive()
            val claimId = withContext(NonCancellable) {
                container.scrapbook.saveNewClip(
                    NewClipRequest(
                        source = source,
                        clip = clip,
                        sport = sport,
                        trickId = trick.id,
                        contextId = contextId,
                        modifierIds = modifierIds,
                        label = ClaimLabel.build(catalogue, trick.id, contextId, modifierIds),
                        outcome = snapshot.outcome,
                        caption = snapshot.caption.trim().takeIf { it.isNotEmpty() },
                        performedAt = snapshot.performedAt,
                        spotId = snapshot.spotId,
                        spotName = snapshot.spotName.trim().takeIf { it.isNotEmpty() },
                        // §1 of the fix (bug sweep 2026-09-15, "the map of your
                        // tricks is empty"): the fix `onSpotLocationPermission`
                        // already held, this whole time only used to rank
                        // suggestions, now also stamped onto a spot the rider
                        // creates or back-fills.
                        here = here,
                        filmedByPubkey = snapshot.filmedByPubkey,
                        brandIds = snapshot.brandIds,
                    ),
                )
            }
            // The row is in, so the marker has nothing left to say: the clip is
            // in the scrapbook and its file is not litter for the next launch
            // to rescue.
            adoptedTake = null
            if (reusedTake) runCatching { storage.takeMarker(source.id).delete() }
            // After the row, and uncancellable with it: what the rider chose
            // to happen to the take (§25m). Before the row it would be a
            // gallery file for a clip that was never saved; cancellable it
            // would leave the shelf pointing at a file that has moved.
            withContext(NonCancellable) {
                settleTake(
                    source = source,
                    take = take,
                    clipFile = clipFile,
                    reusedAsClip = reusedTake,
                    keepInGallery = snapshot.keepTakeInGallery,
                )
            }
            claimId
        }
    }

    /**
     * The take this app is still holding for [source], or null when there is
     * none: a picker import, a roll already kept in the gallery, or a take
     * the sweep has been through (§25m).
     */
    private fun takeFileOf(source: SourceVideo): File? =
        container.mediaStorage.takeFile(source.id)
            .takeIf { source.origin == SourceOrigin.ROLL && it.isFile }

    /**
     * What becomes of the take now the clip is saved (§25m).
     *
     * Discarding -- the default -- does nothing at all: the file is left where
     * it is, so a second trick out of the same take or a train built from it
     * is still there for the few days [dev.forgesworn.skative.media.roll.TakeSweep]
     * gives it. Keeping copies it into the rider's gallery, as §16 did to
     * every roll, and the source row is pointed at wherever its bytes ended up
     * so the "Your rolls" shelf still opens it.
     *
     * Never fatal: the clip and its claim are already written, and a rider who
     * loses the gallery copy of a take has lost the thing they said they could
     * do without.
     */
    private suspend fun settleTake(
        source: SourceVideo,
        take: File?,
        clipFile: File,
        reusedAsClip: Boolean,
        keepInGallery: Boolean,
    ) {
        if (take == null) return
        val disposal = TakeChoice.disposalOf(keepInGallery = keepInGallery, reusedAsClip = reusedAsClip)
        runCatching {
            when (disposal.home) {
                TakeChoice.TakeHome.GALLERY -> {
                    // When the take became the clip there is nothing left in
                    // `takes` to copy; the clip's file is the same bytes.
                    // Asked again here rather than trusted from the top of the
                    // save: a trim is a minute of a phone's life, and the
                    // sweep, a restore or the rider clearing storage can all
                    // have happened in it.
                    val kept = (if (reusedAsClip) clipFile else take).takeIf { it.isFile }
                    if (kept == null) {
                        notice(R.string.take_already_gone)
                        return@runCatching
                    }
                    val capturedAt = source.capturedAt ?: (System.currentTimeMillis() - source.durationMs)
                    val uri = container.rollWriter.copyToGallery(
                        file = kept,
                        keptAtMillis = capturedAt + source.durationMs,
                        capturedAtMillis = capturedAt,
                    )
                    container.scrapbook.setSourceContentUri(source.id, uri.toString())
                }
                TakeChoice.TakeHome.CLIP ->
                    container.scrapbook.setSourceContentUri(source.id, TakeChoice.uriOf(clipFile))
                TakeChoice.TakeHome.TAKE -> Unit
            }
            if (disposal.deleteTakeFile) take.delete()
        }.onFailure { failure ->
            // Said out loud, not only logged: the rider asked for this take to
            // be in their gallery and it is not, and they would otherwise find
            // that out when it is gone (bug sweep review, §25m).
            android.util.Log.w(TAG, "the take could not be put away", failure)
            notice(R.string.take_copy_failed)
        }
    }

    /** One line about the take, shown as the scrapbook comes back (§25m). */
    private fun notice(message: Int) {
        val text = getApplication<Application>().getString(message)
        _state.update { it.copy(takeNotice = text) }
    }

    // --- helpers -----------------------------------------------------------

    private fun loadFilmstrip() {
        val snapshot = _state.value
        val uri = snapshot.sourceUri ?: return
        val window = snapshot.viewWindow
        filmstripJob?.cancel()
        filmstripJob = viewModelScope.launch {
            // Not `runCatching`: that swallows the CancellationException a
            // superseded strip throws on its way out and blanks the row with
            // the empty list below. A cancelled load has no opinion about what
            // the strip should show -- the one that replaced it does.
            val strip = try {
                sessionFor(uri).filmstrip(
                    startMs = window.startMs,
                    endMs = window.endMs,
                    frames = FrameExtractor.DEFAULT_FILMSTRIP_FRAMES,
                    rotationDegrees = snapshot.rotation,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                emptyList()
            }
            _state.update { it.copy(filmstrip = strip) }
        }
    }

    /**
     * The open file for [uri], opening it if this is the first frame asked
     * for and giving back the previous source's if the rider changed their
     * mind. Cheap: [FrameExtractor.openSession] does not touch the file.
     */
    private fun sessionFor(uri: Uri): FrameSession {
        val held = frameSession
        if (held != null && frameSessionUri == uri) return held
        releaseSession(held)
        return frames.openSession(uri).also {
            frameSession = it
            frameSessionUri = uri
        }
    }

    private fun closeFrameSession() {
        releaseSession(frameSession)
        frameSession = null
        frameSessionUri = null
    }

    /**
     * Gives a session's file back, off the main thread.
     *
     * [FrameSession.close] does not wait for a decode, but when none is
     * running it is the call that releases the retriever, and that is a round
     * trip to the media extractor process -- not something to do on the thread
     * that is drawing. On the container's scope because both callers are the
     * screen going away, and the release must outlive it.
     */
    private fun releaseSession(session: FrameSession?) {
        val held = session ?: return
        container.appScope.launch(Dispatchers.IO) { held.close() }
    }

    private fun loadStickerPreview() = requestStickerPreview(_state.value.stickerFrameMs, precise = true)

    /**
     * One frame decode at a time. A scrub can ask for frames far faster than
     * MediaMetadataRetriever can produce them, so a request that arrives while
     * one is running replaces any other waiting request rather than queueing:
     * the finger's latest position is the only one worth decoding.
     */
    private fun requestStickerPreview(timeMs: Long, precise: Boolean) {
        pendingPreview = timeMs to precise
        if (previewJob?.isActive == true) return
        previewJob = viewModelScope.launch {
            while (true) {
                val (target, exact) = pendingPreview ?: break
                pendingPreview = null
                val uri = _state.value.sourceUri ?: break
                val rotation = _state.value.rotation
                val frame = runCatching {
                    sessionFor(uri).frameAt(
                        timeMs = target,
                        // Smaller while the finger is still moving: a quarter
                        // of the pixels per frame, and the settled pass puts
                        // the full-size frame back in the same box.
                        maxSize = if (exact) FrameExtractor.PREVIEW_SIZE else FrameExtractor.DRAG_PREVIEW_SIZE,
                        precise = exact,
                        rotationDegrees = rotation,
                    )
                }.getOrNull()
                if (frame != null) {
                    _state.update {
                        it.copy(
                            stickerPreview = frame,
                            stickerFrameWidth = frame.width,
                            stickerFrameHeight = frame.height,
                            stickerPreviewPrecise = exact,
                        )
                    }
                }
            }
        }
    }

    private fun Throwable.readable(): String = message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

    companion object {
        private const val TAG = "AddClip"
        // The dogfood report was "there are only twelve tricks" -- the old 30
        // was already past that, but still short of a catalogue this size.
        // 999 comfortably covers the biggest sport catalogue whole, so the
        // tag step's blank-query browse and its search-with-a-query both show
        // everything that matches rather than a cut-off prefix of it.
        private const val SEARCH_LIMIT = 999
        private const val DEFAULT_TRIM_MS = 8_000L
        private const val RECENT_SPOTS = SpotSuggestions.RECENT

        fun factory(
            application: Application,
            sport: Sport,
            spotId: String? = null,
            sourceVideoId: String? = null,
            trickId: String? = null,
            contextId: String? = null,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AddClipViewModel(application, sport, spotId, sourceVideoId, trickId, contextId) as T
            }
    }
}
