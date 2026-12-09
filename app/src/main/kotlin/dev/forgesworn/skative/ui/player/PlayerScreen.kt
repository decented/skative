@file:OptIn(ExperimentalMaterial3Api::class)
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.forgesworn.skative.ui.player

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.forgesworn.skative.R
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.ui.clip.ClipSheet
import dev.forgesworn.skative.ui.common.FlagCover
import dev.forgesworn.skative.ui.common.FlagFineRow
import dev.forgesworn.skative.ui.common.FlagLine
import dev.forgesworn.skative.ui.common.rememberFlagLine
import dev.forgesworn.skative.ui.common.rememberFlagState
import dev.forgesworn.skative.ui.common.rememberIsDependant
import dev.forgesworn.skative.ui.feed.FeedClipSheet
import dev.forgesworn.skative.ui.feed.RemoteClipSheet
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.rememberPlayerFailed
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

/**
 * The player: the clip fills the screen, the information is an overlay, and
 * the rider swipes through the rows they came from (navigation overhaul §4).
 *
 * **Two axes, the screen's own.** Every list of clips is rows that scroll
 * sideways, stacked in sections that scroll down, and the player is that grid
 * full screen: **swipe left** is the next clip in this row (the one to its
 * right on screen), **swipe right** the previous one; **swipe up** is the next
 * row down, **swipe down** the row above. A row remembers the clip it was left
 * on, and nothing wraps: past an end, the page springs back. **A tap** plays
 * and pauses, and brings the system bars back for three seconds.
 *
 * **Where am I** is always on screen, top-left: the place the rows came from,
 * the row's name, and "3 of 8". With more than one row a slim indicator on the
 * right edge has one tick per row, and changing row says the new row's name in
 * the middle of the screen for a moment, like changing channel.
 *
 * **Why one box and not nested pagers.** A `HorizontalPager` inside a
 * `VerticalPager` competes for the same drag: Compose resolves the axis on the
 * first few pixels, and a near-vertical flick that starts with a little
 * sideways drift gets claimed by the inner pager -- exactly the flick a rider
 * does one-handed on a skatepark bench. It would also compose a row of pages
 * for every visible row, and each composed page wants a player. So the drag is
 * read here, once, by [ShelfSwipe]: the axis it has moved further along wins,
 * a diagonal never moves both, and the [ShelfCursor] the ViewModel holds says
 * where it lands. The page on screen and its two neighbours in the row are
 * composed with prepared players (the [PlayerPool] budget, as before); the
 * rows above and below show a still until the rider gets there.
 *
 * There is deliberately no swipe-to-tag. A Tinder-style left/right to decide
 * landed or bail is a good gesture for sorting a fresh roll and a dangerous
 * one on a clip that is already tagged; it belongs to a future "sort your
 * rolls" mode, not here.
 */
@Composable
fun PlayerScreen(
    deck: PlayerDeck,
    onBack: () -> Unit,
    onOpenTrick: (String, String) -> Unit = { _, _ -> },
    onOpenTrain: (String) -> Unit = {},
    /** §25o: a clip that is one trick of a line goes back to the line. */
    onOpenLine: (String) -> Unit = {},
    onOpenSpot: (String) -> Unit = {},
    /** A friend's or a stranger's page, from the sheet's "open author". */
    onOpenAuthor: (String) -> Unit = {},
    /** Another deck: the Skative claim a feed clip carries, or "N more of this trick". */
    onOpenDeck: (PlayerDeck) -> Unit = {},
    /** §19: a clip that is a move goes back to the game it was played in. */
    onOpenGame: (String) -> Unit = {},
    /** Told the row and clip on screen when the rider leaves by Back (§5's return to the clip). */
    onLeave: (shelfId: String, clipId: String) -> Unit = { _, _ -> },
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: PlayerViewModel = viewModel(
        key = "player-${deck.kind.routeValue}-${deck.key}-${deck.startId}-${deck.shelf.orEmpty()}",
        factory = PlayerViewModel.factory(application, deck),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    // §20b: the player follows the sensor while it is open, immersive: the
    // clip is the screen. The header stays whatever the bars do; a tap only
    // brings the system bars back. The activity keeps itself across the turn
    // (configChanges in the manifest), so this is a relayout, not a restart.
    //
    // Counted across players (review P2-1): a player opened on top of this
    // one crossfades in before this one is disposed, so only the last player
    // to leave puts back the orientation and the bars.
    val activity = LocalContext.current.findActivity()
    var barsVisible by remember { mutableStateOf(false) }
    val insets = remember(activity) {
        activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
    }
    // Keyed on the activity alone, so this runs once: keyed on `barsVisible`
    // as well it disposed on every toggle, and the last dispose *shows* the
    // bars, which meant a tap flashed them up and hid them again.
    DisposableEffect(activity, insets) {
        activity?.let { PlayerOrientation.enter(it, insets) }
        onDispose { activity?.let { PlayerOrientation.leave(it, insets) } }
    }
    // Shown by a tap, gone again three seconds later (§20b).
    LaunchedEffect(insets, barsVisible) {
        if (barsVisible) {
            insets?.show(WindowInsetsCompat.Type.systemBars())
            delay(CONTROLS_VISIBLE_MS)
            barsVisible = false
        } else {
            insets?.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Sound follows the ringer: a phone on silent in a shop does not start
    // playing a skate video out loud, and one off silent does.
    val context = LocalContext.current
    var muted by remember {
        mutableStateOf(
            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode !=
                AudioManager.RINGER_MODE_NORMAL,
        )
    }

    var openSheet by remember { mutableStateOf<SheetTarget?>(null) }

    val cursor = viewModel.cursor
    if (state.loading || cursor == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (cursor.isEmpty) {
        // Every clip of every row is gone -- deleted from the sheet, or
        // re-tagged out of the row. There is nothing to watch, so leave.
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val leave = {
        val now = viewModel.cursor
        val row = now?.current
        val clip = now?.currentId
        if (row != null && clip != null) onLeave(row.id, clip)
        onBack()
    }
    BackHandler(onBack = leave)

    ShelfPlayer(
        cursor = cursor,
        byId = state.byId,
        crumb = state.crumb,
        muted = muted,
        onToggleMute = { muted = !muted },
        onMove = viewModel::move,
        onBack = leave,
        onTap = { barsVisible = true },
        onOpenSheet = { target -> openSheet = target },
        onFetch = viewModel::fetch,
        // A player that already is one variant has nowhere further in to go.
        onOpenVariant = if (deck.kind == DeckKind.VARIANT) {
            null
        } else {
            { clip -> clip.variantKey?.let { onOpenDeck(PlayerDeck.variant(it, clip.id)) } }
        },
    )

    openSheet?.let { target ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(
            onDismissRequest = { openSheet = null },
            sheetState = sheetState,
        ) {
            // The video keeps playing behind the sheet: nothing here pauses it,
            // and the page below is still composed (§20b).
            //
            // Which sheet depends on whose clip it is, and that is the whole
            // of what the two old screens were for: the rider's own clip has
            // share, edit and delete; somebody else's has vouch, mute and
            // report. Putting "Delete" on a stranger's video would be the
            // generalisation §20b did *not* ask for.
            when (target) {
                is SheetTarget.Own -> ClipSheet(
                    claimId = target.claimId,
                    onOpenGame = { gameId ->
                        openSheet = null
                        onOpenGame(gameId)
                    },
                    onOpenTrain = { trainId ->
                        openSheet = null
                        onOpenTrain(trainId)
                    },
                    onOpenLine = { lineId ->
                        openSheet = null
                        onOpenLine(lineId)
                    },
                    onOpenSpot = { spotId ->
                        openSheet = null
                        onOpenSpot(spotId)
                    },
                    onGone = { openSheet = null },
                )
                is SheetTarget.Remote -> RemoteClipSheet(
                    address = target.address,
                    onOpenTrick = onOpenTrick,
                    onOpenClaim = { address ->
                        openSheet = null
                        SkativeClaim.parseAddress(address)?.let { onOpenDeck(PlayerDeck.friendsOf(it.second, address)) }
                    },
                    onOpenAuthor = {
                        openSheet = null
                        onOpenAuthor(target.authorPubkey)
                    },
                )
                is SheetTarget.Feed -> FeedClipSheet(
                    eventId = target.eventId,
                    onOpenTrick = onOpenTrick,
                    onOpenAuthor = {
                        openSheet = null
                        onOpenAuthor(target.authorPubkey)
                    },
                    onOpenClaim = { address ->
                        openSheet = null
                        SkativeClaim.parseAddress(address)?.let { parsed ->
                            onOpenDeck(PlayerDeck.friendsOf(parsed.second, address))
                        }
                    },
                )
            }
        }
    }
}

/** One composed page: which clip, and where it sits relative to the one on screen. */
private data class Slot(val shelfId: String, val clipId: String, val dx: Int, val dy: Int, val holdsPlayer: Boolean)

/**
 * The rows, full screen: the drag, the pages it moves, and what is drawn over
 * them whichever page is on screen -- the header, the row indicator and the
 * row-change title.
 */
@Composable
private fun ShelfPlayer(
    cursor: ShelfCursor,
    byId: Map<String, PlayerClipUi>,
    crumb: String,
    muted: Boolean,
    onToggleMute: () -> Unit,
    onMove: (ShelfMove) -> Unit,
    onBack: () -> Unit,
    onTap: () -> Unit,
    onOpenSheet: (SheetTarget) -> Unit,
    onFetch: (String) -> Unit,
    onOpenVariant: ((PlayerClipUi) -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    // How far the page has been dragged, on the axis that won the drag. Never
    // both at once.
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    val latestCursor by rememberUpdatedState(cursor)
    val latestMove by rememberUpdatedState(onMove)
    // The page settling after a release, and the move it will make when it lands.
    val settling = remember { arrayOfNulls<Job>(1) }
    val pending = remember { arrayOfNulls<ShelfMove>(1) }

    val row = cursor.current ?: return
    val count = row.items.size
    val position = cursor.index + 1
    // The row's name as the header says it (review P2-2): a row named after
    // its clip does not print a covered clip's text over the cover.
    val currentClip = cursor.currentId?.let { byId[it] }
    val rowTitle = PlayerHeaderTitle.of(
        rowId = row.id,
        rowTitle = row.title,
        clipTitle = currentClip?.title,
        covered = currentClip?.flag?.let { FlagLine.covers(it.verdict) } == true,
        hiddenTitle = stringResource(R.string.flag_hidden_title),
    )

    val nextClip = stringResource(R.string.player_next_clip)
    val previousClip = stringResource(R.string.player_previous_clip)
    val nextRow = stringResource(R.string.player_next_row)
    val previousRow = stringResource(R.string.player_previous_row)

    // §4: every swipe has a spoken equivalent, on the header that says
    // where the rider is -- the node a screen reader lands on.
    val moves = listOfNotNull(
        CustomAccessibilityAction(nextClip) { latestMove(ShelfMove.NEXT_CLIP); true }
            .takeIf { cursor.canMove(ShelfMove.NEXT_CLIP) },
        CustomAccessibilityAction(previousClip) { latestMove(ShelfMove.PREVIOUS_CLIP); true }
            .takeIf { cursor.canMove(ShelfMove.PREVIOUS_CLIP) },
        CustomAccessibilityAction(nextRow) { latestMove(ShelfMove.NEXT_ROW); true }
            .takeIf { cursor.canMove(ShelfMove.NEXT_ROW) },
        CustomAccessibilityAction(previousRow) { latestMove(ShelfMove.PREVIOUS_ROW); true }
            .takeIf { cursor.canMove(ShelfMove.PREVIOUS_ROW) },
    )

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()

        /** The move lands: the cursor moves and the page is back at rest, in the same frame. */
        fun commit(move: ShelfMove) {
            Snapshot.withMutableSnapshot {
                latestMove(move)
                offsetX = 0f
                offsetY = 0f
            }
        }

        /** A new touch while the page is still settling: finish the settle now. */
        fun finishSettling() {
            settling[0]?.cancel()
            settling[0] = null
            val move = pending[0]
            pending[0] = null
            if (move != null) {
                commit(move)
            } else {
                offsetX = 0f
                offsetY = 0f
            }
        }

        /** Where a drag of [raw] pixels puts the page: a quarter as far, past an end. */
        fun resisted(horizontal: Boolean, raw: Float): Float {
            val (forward, back) = if (horizontal) {
                ShelfMove.NEXT_CLIP to ShelfMove.PREVIOUS_CLIP
            } else {
                ShelfMove.NEXT_ROW to ShelfMove.PREVIOUS_ROW
            }
            val open = if (raw < 0) latestCursor.canMove(forward) else latestCursor.canMove(back)
            val page = if (horizontal) width else height
            return if (open) raw.coerceIn(-page, page) else raw * EDGE_RESISTANCE
        }

        fun release(horizontal: Boolean, velocity: Float) {
            val travel = if (horizontal) offsetX else offsetY
            val page = if (horizontal) width else height
            val direction = ShelfSwipe.decide(travel, velocity, page)
            val move = when {
                direction == 0 -> null
                horizontal -> if (direction > 0) ShelfMove.NEXT_CLIP else ShelfMove.PREVIOUS_CLIP
                else -> if (direction > 0) ShelfMove.NEXT_ROW else ShelfMove.PREVIOUS_ROW
            }?.takeIf { latestCursor.canMove(it) }
            val target = if (move == null) 0f else -direction * page
            pending[0] = move
            settling[0] = scope.launch {
                animate(
                    initialValue = travel,
                    targetValue = target,
                    initialVelocity = velocity,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                        visibilityThreshold = 1f,
                    ),
                ) { value, _ ->
                    val kept = value.coerceIn(-page, page)
                    if (horizontal) offsetX = kept else offsetY = kept
                }
                settling[0] = null
                pending[0] = null
                if (move != null) commit(move)
            }
        }

        // Keyed on the page size, which the functions above read: a turn of
        // the phone restarts the gesture with the new size.
        val dragModifier = Modifier.pointerInput(width, height) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                finishSettling()
                val tracker = VelocityTracker()
                tracker.addPosition(down.uptimeMillis, down.position)
                val slop = viewConfiguration.touchSlop
                var total = Offset.Zero
                var horizontal: Boolean? = null
                var raw = 0f
                // Set once the drag has been handed to release(), which owns
                // the offsets from then on (the settle animates them home).
                var released = false
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        tracker.addPosition(change.uptimeMillis, change.position)
                        val delta = change.positionChange()
                        val axis = horizontal
                        if (axis == null) {
                            total += delta
                            if (total.getDistance() < slop) continue
                            // §4: the axis the drag has moved further along wins, once.
                            val wins = ShelfSwipe.horizontal(total.x, total.y)
                            horizontal = wins
                            raw = if (wins) total.x else total.y
                        } else {
                            raw += if (axis) delta.x else delta.y
                        }
                        val along = horizontal ?: continue
                        if (along) offsetX = resisted(true, raw) else offsetY = resisted(false, raw)
                        change.consume()
                    }
                    val along = horizontal ?: return@awaitEachGesture
                    val velocity = tracker.calculateVelocity()
                    released = true
                    release(along, if (along) velocity.x else velocity.y)
                } finally {
                    // A gesture cut off mid-drag -- the page resized (a turn,
                    // a fold, split screen) and restarted the input -- never
                    // reaches release(): put the page back rather than leave
                    // it half dragged with its neighbour showing (review P3-5).
                    if (!released && horizontal != null) {
                        offsetX = 0f
                        offsetY = 0f
                    }
                }
            }
        }

        // The page on screen and its row neighbours hold players (the pool's
        // three); the rows above and below show their remembered clip's still.
        // On opening a row, the neighbours wait a moment so the clip on screen
        // gets the decoder to itself and starts first -- and, after a change
        // of row, until the row's name has had its moment, so starting two
        // players cannot stall the frames it is drawn in. Along a row they
        // stay warm, so a sideways swipe lands on a clip already buffered.
        var neighboursWarm by remember(row.id) { mutableStateOf(false) }
        val opened = remember { booleanArrayOf(false) }
        LaunchedEffect(row.id) {
            // Only the very first row is "opening": coming back to it later is
            // a change of row like any other, with its title to show.
            val first = !opened[0]
            opened[0] = true
            delay(if (first) NEIGHBOUR_WARM_UP_MS else NEIGHBOUR_WARM_UP_AFTER_ROW_CHANGE_MS)
            neighboursWarm = true
        }
        val slots = buildList {
            for (i in cursor.index - 1..cursor.index + 1) {
                val id = row.items.getOrNull(i) ?: continue
                val holds = PlayerPool.holdsPlayer(i, cursor.index, count) && (i == cursor.index || neighboursWarm)
                add(Slot(row.id, id, dx = i - cursor.index, dy = 0, holds))
            }
            cursor.target(ShelfMove.PREVIOUS_ROW)?.let { (shelf, index) ->
                cursor.shelves[shelf].let { add(Slot(it.id, it.items[index], dx = 0, dy = -1, holdsPlayer = false)) }
            }
            cursor.target(ShelfMove.NEXT_ROW)?.let { (shelf, index) ->
                cursor.shelves[shelf].let { add(Slot(it.id, it.items[index], dx = 0, dy = 1, holdsPlayer = false)) }
            }
        }

        // Clipped, as a pager is: the neighbours sit just off the page, and
        // unclipped the row above draws into the status bar when it shows.
        Box(Modifier.fillMaxSize().clipToBounds().then(dragModifier)) {
            slots.forEach { slot ->
                val clip = byId[slot.clipId] ?: return@forEach
                // Keyed by row and clip, so the neighbour that slides in keeps
                // the player it prepared: the swipe lands on a clip that is
                // already buffered, as a page of the old pager did.
                key(slot.shelfId, slot.clipId) {
                    PlayerPage(
                        clip = clip,
                        isCurrent = slot.dx == 0 && slot.dy == 0,
                        holdsPlayer = slot.holdsPlayer,
                        muted = muted,
                        onTap = onTap,
                        onOpenSheet = onOpenSheet,
                        onFetch = onFetch,
                        onOpenVariant = onOpenVariant,
                        modifier = Modifier
                            .fillMaxSize()
                            .offset {
                                // Placed rather than drawn somewhere else, so
                                // the video's own surface moves with its page.
                                IntOffset(
                                    (slot.dx * width + offsetX).roundToInt(),
                                    (slot.dy * height + offsetY).roundToInt(),
                                )
                            },
                    )
                }
            }
        }

        PlayerHeader(
            crumb = crumb,
            title = rowTitle,
            position = position,
            count = count,
            muted = muted,
            onBack = onBack,
            onToggleMute = onToggleMute,
            moves = moves,
            modifier = Modifier.align(Alignment.TopStart),
        )

        if (cursor.shelves.size > 1) {
            RowIndicator(
                rows = cursor.shelves.size,
                current = cursor.shelf,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End))
                    .padding(end = 6.dp),
            )
        }

        RowChangeTitle(
            shelfId = row.id,
            title = rowTitle,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

/**
 * The row title the header draws and speaks (navigation overhaul review, P2-2).
 *
 * The page hides a covered clip's own title behind the cover -- it is the
 * sharer's text -- and the header, which is always on screen, must not print
 * it either. Where the row's name comes from the clip (the one-clip shelf, or
 * a name that holds the clip's title) and the clip on screen is covered, the
 * header says [hiddenTitle] instead. A day or a trick name is left alone.
 *
 * "Covered" is the verdict alone, not whether the rider has pressed Show on
 * the page: the header stays generic after a Show, which errs the safe way.
 */
internal object PlayerHeaderTitle {
    fun of(rowId: String, rowTitle: String, clipTitle: String?, covered: Boolean, hiddenTitle: String): String {
        if (!covered) return rowTitle
        val fromClip = rowId == dev.forgesworn.skative.ui.feed.FeedShelves.SINGLE ||
            (!clipTitle.isNullOrBlank() && rowTitle.contains(clipTitle.trim(), ignoreCase = true))
        return if (fromClip) hiddenTitle else rowTitle
    }
}

/**
 * Where am I (§4): back, the place the rows came from, the row, and "3 of 8".
 * Always on screen, over a gradient so it reads over a white wall.
 */
@Composable
private fun PlayerHeader(
    crumb: String,
    title: String,
    position: Int,
    count: Int,
    muted: Boolean,
    onBack: () -> Unit,
    onToggleMute: () -> Unit,
    moves: List<CustomAccessibilityAction>,
    modifier: Modifier = Modifier,
) {
    val spoken = stringResource(R.string.player_header_description, title.ifBlank { crumb }, position, count)
    Box(modifier.fillMaxWidth()) {
        // The scrim: taller than the header, so the row title sits on the
        // dark part of it rather than on its fading edge, and "BAG · SKATE /
        // Sketchy 2 of 4" reads over a white wall or a sunny car park. Drawn
        // under the status bar too. Nothing in it takes a touch.
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = HEADER_SCRIM_ALPHA),
                        0.55f to Color.Black.copy(alpha = HEADER_SCRIM_ALPHA * 0.6f),
                        1f to Color.Transparent,
                    ),
                )
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .height(HEADER_SCRIM_HEIGHT),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                    tint = Color.White,
                )
            }
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 2.dp)
                    .clearAndSetSemantics {
                        contentDescription = spoken
                        heading()
                        customActions = moves
                    },
            ) {
                if (crumb.isNotBlank()) {
                    Text(
                        text = crumb.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        letterSpacing = 1.sp,
                        color = Color.White.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    if (title.isNotBlank()) {
                        // Two lines before the ellipsis: two Timeline
                        // sessions at one park on one day differ only at
                        // the end. "3 of 8" keeps its place beside it.
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
                        )
                    }
                    Text(
                        text = stringResource(R.string.player_position, position, count),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.85f),
                        maxLines = 1,
                        modifier = Modifier.padding(bottom = 1.dp),
                    )
                }
            }
            IconButton(onClick = onToggleMute) {
                Icon(
                    if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    contentDescription = stringResource(
                        if (muted) R.string.player_unmute else R.string.player_mute,
                    ),
                    tint = Color.White,
                )
            }
        }
    }
}

/** One tick per row on the right edge, the current one lit (§4). The header says it in words. */
@Composable
private fun RowIndicator(rows: Int, current: Int, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.clearAndSetSemantics { },
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        repeat(rows) { index ->
            val lit = index == current
            Box(
                Modifier
                    .size(width = 3.dp, height = if (lit) 22.dp else 12.dp)
                    .background(Color.White.copy(alpha = if (lit) 0.95f else 0.4f), RoundedCornerShape(2.dp)),
            )
        }
    }
}

/**
 * The new row's name, large in the middle for a moment after a change of row,
 * then gone -- like changing channel (§4). Not on first open: the header has
 * already said where the rider is.
 */
@Composable
private fun RowChangeTitle(shelfId: String, title: String, modifier: Modifier = Modifier) {
    var seen by remember { mutableStateOf<String?>(null) }
    var shown by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(shelfId) {
        val previous = seen
        seen = shelfId
        if (previous == null || previous == shelfId || title.isBlank()) return@LaunchedEffect
        shown = title
        visible = true
        // Counted from when it is on screen, not from when it was asked for:
        // opening a row starts a player, and a busy frame must not eat the title.
        withFrameNanos { }
        withFrameNanos { }
        delay(ROW_TITLE_MS)
        visible = false
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(300)),
        modifier = modifier.clearAndSetSemantics { },
    ) {
        Surface(color = Color.Black.copy(alpha = 0.45f), shape = RoundedCornerShape(16.dp)) {
            Text(
                text = shown,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }
    }
}

/**
 * One page: the video, fitted with letterboxing, and the overlay over it.
 *
 * [holdsPlayer] is the pool's answer (three players: the page on screen and
 * its neighbours in the row). A page that does not hold one draws its still;
 * a page that does releases it on dispose.
 */
@Composable
private fun PlayerPage(
    clip: PlayerClipUi,
    isCurrent: Boolean,
    holdsPlayer: Boolean,
    muted: Boolean,
    onTap: () -> Unit,
    onOpenSheet: (SheetTarget) -> Unit,
    onFetch: (String) -> Unit,
    onOpenVariant: ((PlayerClipUi) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    // A tap pauses, and another plays. Held per page rather than per player so
    // that a paused clip stays paused while a neighbour settles and the page
    // is recomposed.
    var paused by remember(clip.id) { mutableStateOf(false) }
    val landscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
    // §42: where the video is, for a train's banner and chapter bar, and a
    // seek the bar asked for. Only tracked for a clip that has chapters.
    var positionMs by remember(clip.id) { mutableStateOf(clip.startAtMs) }
    var playerDurationMs by remember(clip.id) { mutableStateOf<Long?>(null) }
    var seekRequest by remember(clip.id) { mutableStateOf<Long?>(null) }

    // The report filter's cover (decision 13): a flagged clip is not composed as a
    // video at all until the rider presses Show, so nothing plays underneath it.
    val flag = clip.flag
    val flagState = rememberFlagState(clip.id)
    val dependant = rememberIsDependant()
    val canShowFlag = flag != null && FlagLine.canShow(flag.verdict, dependant)
    val covered = flag != null && FlagLine.covers(flag.verdict) && (!flagState.revealed || !canShowFlag)

    Box(modifier.background(Color.Black)) {
        val video = clip.video
        if (flag != null && covered) {
            FlagCover(
                line = rememberFlagLine(flag.itemKey, flag.verdict),
                canShow = canShowFlag,
                onShow = { if (canShowFlag) flagState.revealed = true },
                onDark = true,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (video is PlayerVideo.None) {
            PlayerFailure(stringResource(R.string.player_failed_clip), Modifier.fillMaxSize())
        } else if (video is PlayerVideo.Fetchable) {
            FetchGate(video, Modifier.fillMaxSize()) { onFetch(video.address) }
        } else {
            ClipSurface(
                uri = when (video) {
                    is PlayerVideo.Local -> File(video.path).toURI().toString()
                    is PlayerVideo.Stream -> video.url
                    else -> ""
                },
                play = isCurrent && !paused,
                prepared = holdsPlayer,
                muted = muted,
                // What the clip was measured as when it was written, so the
                // very first frame is already the right shape rather than
                // whatever shape the surface happened to start at.
                storedWidth = clip.width,
                storedHeight = clip.height,
                startAtMs = clip.startAtMs,
                poster = clip.poster,
                onPosition = if (clip.chapters.isEmpty()) {
                    null
                } else {
                    { position, duration ->
                        positionMs = position
                        playerDurationMs = duration
                    }
                },
                seekRequest = seekRequest,
                onSeekHandled = { seekRequest = null },
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(clip.id) {
                        // §20b: one tap, two effects -- play/pause, and the
                        // system bars back for three seconds.
                        detectTapGestures {
                            paused = !paused
                            onTap()
                        }
                    },
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))),
                )
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .pointerInput(clip.id) {
                    detectTapGestures { onOpenSheet(clip.sheet) }
                },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (clip.chapters.isNotEmpty()) {
                ChapterBar(
                    chapters = clip.chapters,
                    positionMs = positionMs,
                    lengthMs = TrainBanner.barLengthMs(playerDurationMs, clip.chapters),
                    onSeek = { seekRequest = it },
                )
            }
            if (onOpenVariant != null && clip.variantKey != null && clip.otherClipsOfTrick > 0) {
                VariantChip(count = clip.otherClipsOfTrick, onClick = { onOpenVariant(clip) })
            }
            // A covered clip's title is behind the cover too: it is the sharer's text.
            Overlay(
                clip = if (covered) clip.copy(title = stringResource(R.string.flag_hidden_title), gameLine = null) else clip,
                compact = landscape,
            )
        }

        // The reason under a clip the rider has chosen to see, or a note on one that is only noted,
        // with "It's fine" and then Undo. Below the header, which is always there.
        if (flag != null && !covered) {
            FlagFineRow(
                itemKey = flag.itemKey,
                verdict = flag.verdict,
                state = flagState,
                contentWarningU18 = flag.contentWarningU18,
                onDark = true,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(
                        top = if (clip.chapters.isEmpty()) HEADER_CLEARANCE else HEADER_CLEARANCE + 44.dp,
                        start = 16.dp,
                        end = 16.dp,
                    )
                    .background(Color.Black.copy(alpha = 0.6f)),
            )
        }

        // §42: who is on screen now. Nothing during the lead-in or a gap.
        TrainBanner.label(positionMs, clip.chapters)?.let { names ->
            RiderBanner(
                names = names,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = HEADER_CLEARANCE),
            )
        }
    }
}

/** "Ada & You": the rider or riders whose part of the train is playing (§42). */
@Composable
private fun RiderBanner(names: String, modifier: Modifier = Modifier) {
    Surface(
        color = Color.Black.copy(alpha = 0.55f),
        shape = RoundedCornerShape(50),
        modifier = modifier,
    ) {
        Text(
            text = names,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

/**
 * A train's segments as a chapter bar under the video (§42): every rider's
 * part, the viewer's own highlighted, and where playback is. A tap seeks
 * there -- which is how the lead-in before the viewer's own part is "a tap
 * back".
 */
@Composable
private fun ChapterBar(
    chapters: List<ChapterUi>,
    positionMs: Long,
    lengthMs: Long,
    onSeek: (Long) -> Unit,
) {
    if (lengthMs <= 0) return
    val highlight = MaterialTheme.colorScheme.primary
    androidx.compose.foundation.Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp)
            .pointerInput(lengthMs) {
                detectTapGestures { offset ->
                    val fraction = (offset.x / size.width).coerceIn(0f, 1f)
                    onSeek((fraction * lengthMs).toLong())
                }
            },
    ) {
        val barTop = size.height / 2 - 3.dp.toPx()
        val barHeight = 6.dp.toPx()
        fun x(ms: Long) = (ms.toFloat() / lengthMs).coerceIn(0f, 1f) * size.width
        drawRect(
            color = Color.White.copy(alpha = 0.2f),
            topLeft = androidx.compose.ui.geometry.Offset(0f, barTop),
            size = androidx.compose.ui.geometry.Size(size.width, barHeight),
        )
        chapters.forEach { chapter ->
            val left = x(chapter.startMs)
            val right = x(chapter.endMs)
            drawRect(
                color = if (chapter.mine) highlight else Color.White.copy(alpha = 0.55f),
                topLeft = androidx.compose.ui.geometry.Offset(left, barTop),
                size = androidx.compose.ui.geometry.Size((right - left - 1.dp.toPx()).coerceAtLeast(1f), barHeight),
            )
        }
        val head = x(positionMs)
        drawRect(
            color = Color.White,
            topLeft = androidx.compose.ui.geometry.Offset(head - 1.dp.toPx(), 0f),
            size = androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height),
        )
    }
}

/**
 * The overlay: trick and context, the outcome badge, spot and date, who filmed
 * it, and the vouch count. One line in landscape, because there is not the
 * height for more and the clip is what the rider turned the phone for.
 */
@Composable
private fun Overlay(clip: PlayerClipUi, compact: Boolean) {
    val second = listOfNotNull(
        clip.spotName,
        clip.date,
        clip.filmedByName?.let { stringResource(R.string.player_filmed_by, it) },
        clip.vouchCount.takeIf { it > 0 }?.let { stringResource(R.string.player_vouches, it) },
        // Blanks dropped, not just nulls: somebody else's clip has no date
        // this device can vouch for, and an empty string in the middle of a
        // join left the line starting with a stray separator.
    ).filter { it.isNotBlank() }.joinToString(" · ")

    if (compact) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = listOfNotNull(clip.title, second, clip.gameLine)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!clip.isPart) OutcomeBadge(clip.outcome, Modifier.padding(start = 8.dp))
        }
        return
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = clip.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!clip.isPart) OutcomeBadge(clip.outcome, Modifier.padding(start = 8.dp))
    }
    if (second.isNotBlank()) {
        Text(
            text = second,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
    // §19: "SKATE vs Ada, move 3". Its own line rather than folded into the
    // one above, because a move turns up in the Bag among clips that are not
    // moves and "why is there a kickflip I do not remember filming" deserves
    // an answer without a tap.
    clip.gameLine?.let { line ->
        Text(
            text = line,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/**
 * A friend's clip, before it has been fetched (§20b).
 *
 * The download is a tap and never a side effect of paging: it is somebody
 * else's video going onto the rider's phone over whatever connection they are
 * on, and the app does not spend their data because a page scrolled past. What
 * the old remote-clip screen offered, drawn over the black the page would have
 * drawn anyway.
 */
@Composable
internal fun FetchGate(video: PlayerVideo.Fetchable, modifier: Modifier = Modifier, onFetch: () -> Unit) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                video.fetching -> {
                    Text(
                        stringResource(R.string.remote_downloading, video.progressPercent ?: 0),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    LinearProgressIndicator(
                        progress = { (video.progressPercent ?: 0) / 100f },
                        modifier = Modifier.fillMaxWidth(0.6f),
                    )
                }
                else -> {
                    video.error?.let {
                        Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = onFetch) {
                        Text(
                            stringResource(
                                if (video.encrypted) R.string.remote_fetch_decrypt else R.string.remote_fetch,
                            ),
                        )
                    }
                }
            }
        }
    }
}

/**
 * "4 more of this trick": a tap opens every take of this variant as a player
 * of its own, and Back comes back to this clip (navigation overhaul §4).
 */
@Composable
private fun VariantChip(count: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = Color.Black.copy(alpha = 0.45f),
        shape = RoundedCornerShape(50),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        ) {
            Text(
                text = stringResource(R.string.player_same_trick, count),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
            )
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = Color.White,
            )
        }
    }
}

/**
 * The video surface, fitted to the screen with letterboxing whichever way
 * round the phone is.
 *
 * Fitted, never cropped and never stretched: the phone stays as the rider is
 * holding it (decisions-v0.2 §20b), so a landscape clip on a portrait phone is
 * the full width with black above and below, and cropping it to fill would
 * throw away the half of the frame the trick happened in.
 *
 * **Where the shape comes from, and why it is not just `RESIZE_MODE_FIT`.**
 * Media3 only knows how big a video is once the decoder has told it, which is
 * some way into preparing the file. Until then `PlayerView`'s content frame
 * has no aspect ratio at all and measures as an ordinary `FrameLayout` -- the
 * surface fills the whole portrait page -- so the first frames of a landscape
 * clip are drawn stretched down the screen and only snap to the letterbox once
 * `onVideoSizeChanged` arrives. That is the "shows wrongly in portrait on
 * first load" the Pixel 4a 5G reported; it is over in a few frames on a fast
 * phone, which is why it reads as a flicker on one phone and as the wrong
 * picture on another.
 *
 * So the box is sized here, from [storedWidth] and [storedHeight] -- the size
 * the clip was measured at when it was written, rotation already applied
 * (`FrameExtractor.sizeOf`, via `MediaGeometry.orientedSize`) -- and then
 * follows Media3's own `VideoSize` the moment it arrives, which already
 * accounts for both rotation and a non-square pixel aspect. `RESIZE_MODE_FIT`
 * stays underneath as the second line: if the two ever disagree, the worst
 * that happens is a slightly generous letterbox, never a stretch.
 *
 * The player is created only while the page is one of the three the pool
 * holds, and released on dispose. `playWhenReady` follows [play], so the
 * neighbours are prepared -- buffered, first frame decoded -- without making
 * any sound or burning battery on a page nobody is looking at.
 */
@Composable
internal fun ClipSurface(
    uri: String,
    play: Boolean,
    prepared: Boolean,
    muted: Boolean,
    storedWidth: Int?,
    storedHeight: Int?,
    modifier: Modifier = Modifier,
    /** Where to open, in the file: a whole train's viewer's own part (§42). */
    startAtMs: Long = 0,
    /** Told where playback is a few times a second, for a train's banner; null tracks nothing. */
    onPosition: ((positionMs: Long, durationMs: Long?) -> Unit)? = null,
    /** A seek to make, from the chapter bar. */
    seekRequest: Long? = null,
    onSeekHandled: () -> Unit = {},
    /** A still drawn until the first frame, and instead of the video while there is no player (§4). */
    poster: String? = null,
) {
    if (!prepared) {
        Box(modifier.background(Color.Black)) {
            if (poster != null) Poster(poster, Modifier.fillMaxSize())
        }
        return
    }
    val context = LocalContext.current
    val player = remember(uri) {
        ExoPlayer.Builder(context)
            // Ask for audio focus rather than talking over whatever is
            // playing: a clip with sound on should pause the rider's music,
            // and duck for a satnav rather than fight it.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .build().apply {
                setMediaItem(MediaItem.fromUri(uri), startAtMs.coerceAtLeast(0))
                repeatMode = Player.REPEAT_MODE_ONE
                prepare()
            }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)

    // A page that is not the settled one is prepared and silent; the settled
    // one plays. Paused by a tap, so `play` is only the floor.
    LaunchedEffect(player, play) { player.playWhenReady = play }
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    LaunchedEffect(player, seekRequest) {
        seekRequest?.let {
            player.seekTo(it)
            onSeekHandled()
        }
    }
    if (onPosition != null) {
        LaunchedEffect(player) {
            while (true) {
                onPosition(player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET })
                kotlinx.coroutines.delay(POSITION_POLL_MS)
            }
        }
    }

    if (rememberPlayerFailed(player)) {
        PlayerFailure(stringResource(R.string.player_failed_clip), modifier)
        return
    }
    // The size the surface is fitted to. Seeded from what the clip was
    // measured at when it was written, so the first frame is already right,
    // and replaced by the decoder's own answer as soon as there is one.
    var videoSize by remember(uri) { mutableStateOf(storedWidth to storedHeight) }
    // The still stays over the surface until the decoder has drawn something.
    var firstFrame by remember(uri) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrame = true
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                // `pixelWidthHeightRatio` is the anamorphic case -- pixels
                // that are not square -- and it is part of how wide the frame
                // looks, so it belongs in the width and not in a comment.
                val width = (size.width * size.pixelWidthHeightRatio).roundToInt()
                if (width > 0 && size.height > 0) videoSize = width to size.height
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    BoxWithConstraints(modifier.background(Color.Black)) {
        val fit = MediaGeometry.letterbox(
            containerWidth = constraints.maxWidth,
            containerHeight = constraints.maxHeight,
            videoWidth = videoSize.first ?: 0,
            videoHeight = videoSize.second ?: 0,
        )
        with(LocalDensity.current) {
            AndroidView(
                factory = { viewContext ->
                    PlayerView(viewContext).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                update = { view -> view.player = player },
                modifier = Modifier
                    .offset(x = fit.left.toDp(), y = fit.top.toDp())
                    .size(width = fit.width.toDp(), height = fit.height.toDp()),
            )
        }
        if (poster != null && !firstFrame) Poster(poster, Modifier.fillMaxSize())
    }
}

/** A clip's still, fitted like the video it stands for: a file on this phone, or a feed card's web url. */
@Composable
private fun Poster(path: String, modifier: Modifier = Modifier) {
    coil.compose.AsyncImage(
        model = if (RemotePosters.isUrl(path)) path else File(path),
        contentDescription = null,
        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        modifier = modifier,
    )
}

/** The header's scrim: how dark it starts, and how far below the status bar it reaches before it has faded out. */
private const val HEADER_SCRIM_ALPHA = 0.6f
private val HEADER_SCRIM_HEIGHT = 120.dp

/** How often a train's banner asks the player where it is (§42): fine enough for a one-second segment. */
private const val POSITION_POLL_MS = 100L

/** How long the system bars stay up after a tap (§20b). */
private const val CONTROLS_VISIBLE_MS = 3_000L

/** How long the clip on screen has a new row to itself before its neighbours start preparing. */
private const val NEIGHBOUR_WARM_UP_MS = 350L

/** The same, after a change of row: past the row-change title ([ROW_TITLE_MS] and its fade). */
private const val NEIGHBOUR_WARM_UP_AFTER_ROW_CHANGE_MS = 1_300L

/** How long a new row's name stays in the middle of the screen (§4). */
private const val ROW_TITLE_MS = 800L

/** How far a drag past the end of a row, or the last row, moves the page: a quarter as far. */
private const val EDGE_RESISTANCE = 0.25f

/** Room for the always-on header above anything else pinned to the top of a page. */
private val HEADER_CLEARANCE = 72.dp

private fun Context.findActivity(): Activity? {
    var context = this
    while (context is android.content.ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}
