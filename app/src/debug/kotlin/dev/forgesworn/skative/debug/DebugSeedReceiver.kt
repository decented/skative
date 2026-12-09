package dev.forgesworn.skative.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.Log
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.OnboardingPreferences
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.ProfileEntity
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip46
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Debug builds only: puts an emulator into a logged-in state with 27 of the
 * rider's own Skate clips (real playable videos, stickers and thumbnails), for
 * a UI walkthrough with screenshots. Nothing here is referenced from `main`.
 *
 *   adb shell am broadcast -n dev.forgesworn.skative/.debug.DebugSeedReceiver
 *   adb logcat -s SkativeSeed          # wait for "SkativeSeed: done N clips"
 *   adb shell am force-stop dev.forgesworn.skative   # then relaunch: Bag, logged in
 *
 * The login is a remembered Signet pairing to a random key and an unreachable
 * relay, so the app is "logged in" (browse, bag, timeline) but can never sign.
 * The running process keeps its old in-memory login until it is force-stopped.
 *
 * Idempotent: a re-run first deletes its own earlier claims (clip ids start
 * with "seed-clip-") through the real repository, then seeds again. The work
 * runs on a coroutine after the broadcast has been handed back (a watchdog
 * finishes the broadcast after 8 s so the system never counts it as stuck).
 *
 * Friends data is deliberately not seeded: in this build the friend list is a
 * projection of a My Signet contacts grant, which cannot be forged cleanly.
 * The Everyone feed is: eight strangers' clips over three days, played from
 * local files, with the feed's gate opened for the seeded rider.
 */
class DebugSeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) pending.finish()
        }
        CoroutineScope(Dispatchers.IO).launch {
            val watchdog = launch {
                delay(WATCHDOG_MS)
                finish()
            }
            try {
                val count = DebugSeeder(app).run()
                Log.i(TAG, "done $count clips")
            } catch (failure: Throwable) {
                Log.e(TAG, "FAILED: ${failure.javaClass.simpleName}: ${failure.message}", failure)
            } finally {
                watchdog.cancel()
                finish()
            }
        }
    }

    private companion object {
        const val WATCHDOG_MS = 8_000L
    }
}

private const val TAG = "SkativeSeed"
private const val CLIP_PREFIX = "seed-clip-"
private const val SOURCE_PREFIX = "seed-src-"
private const val FPS = 30
private const val FRAMES = 60

/** A stranger's clip in the Everyone feed: the rider, how long ago, and whether it is a bright one. */
private data class SeedEveryone(
    val title: String,
    val rider: String,
    val outcome: Outcome,
    val daysAgo: Int,
    val hour: Int,
    val bright: Boolean = false,
)

private val EVERYONE_RIDERS = listOf(
    "Ada Ollie" to "e1".repeat(32),
    "Bo Grind" to "e2".repeat(32),
    "Cy Manual" to "e3".repeat(32),
)

/** Three days of the open feed: today, yesterday and three days ago. */
private val EVERYONE = listOf(
    SeedEveryone("Kickflip in the sun", "Ada Ollie", Outcome.LANDED, 0, 0, bright = true),
    SeedEveryone("Boardslide, sketchy", "Bo Grind", Outcome.SKETCHY, 0, 0),
    SeedEveryone("Heelflip slam", "Cy Manual", Outcome.BAIL, 0, 0),
    SeedEveryone("Manual pad line", "Cy Manual", Outcome.LANDED, 0, 0, bright = true),
    SeedEveryone("Tre flip", "Ada Ollie", Outcome.LANDED, 1, 17),
    SeedEveryone("50-50 bail", "Bo Grind", Outcome.FAIL, 1, 12),
    SeedEveryone("Pop shuv", "Ada Ollie", Outcome.LANDED, 3, 15),
    SeedEveryone("Nosegrind", "Bo Grind", Outcome.LANDED, 3, 11),
)

/** One clip to seed. [daysAgo] and [hour] are local time; [spot] indexes [SPOTS], null for "no spot". */
private data class SeedClip(
    val trickId: String,
    val contextId: String,
    val outcome: Outcome,
    val daysAgo: Int,
    val hour: Int,
    val spot: Int?,
    val modifiers: List<String> = emptyList(),
    val landscape: Boolean = false,
)

private data class SeedSpot(val name: String, val latitude: Double, val longitude: Double)

private val SPOTS = listOf(
    SeedSpot("Stockwell Skatepark", 51.4722, -0.1222),
    SeedSpot("Southbank Undercroft", 51.5069, -0.1166),
)

private const val STOCKWELL = 0
private const val SOUTHBANK = 1

private val L = Outcome.LANDED
private val B = Outcome.BAIL
private val F = Outcome.FAIL
private val S = Outcome.SKETCHY

/**
 * The in-the-bag rule needs three landed clips of a variant, each from its own
 * source video (every seeded clip has one) and in different sessions (here:
 * different days). A variant with one or two is "Landed"; one with only
 * fails/bails/sketchy clips is "Working on".
 */
private val CLIPS = listOf(
    // In the bag: ollie / flat (3 landed on 3 days)
    SeedClip("ollie", "flat", L, 13, 15, STOCKWELL),
    SeedClip("ollie", "flat", L, 9, 16, STOCKWELL),
    SeedClip("ollie", "flat", L, 3, 14, null),
    // In the bag: kickflip / flat
    SeedClip("kickflip", "flat", L, 12, 17, STOCKWELL),
    SeedClip("kickflip", "flat", L, 8, 15, STOCKWELL),
    SeedClip("kickflip", "flat", L, 2, 16, STOCKWELL),
    // In the bag: manual / manual-pad
    SeedClip("manual", "manual-pad", L, 11, 12, SOUTHBANK),
    SeedClip("manual", "manual-pad", L, 7, 13, SOUTHBANK),
    SeedClip("manual", "manual-pad", L, 4, 12, null),
    // In the bag: 50-50 grind / ledge
    SeedClip("50-50-grind", "ledge", L, 10, 18, SOUTHBANK),
    SeedClip("50-50-grind", "ledge", L, 6, 18, SOUTHBANK),
    SeedClip("50-50-grind", "ledge", L, 1, 17, SOUTHBANK),
    // Landed (one or two lands) plus a fail on the way
    SeedClip("heelflip", "flat", L, 5, 15, STOCKWELL),
    SeedClip("heelflip", "flat", F, 5, 14, STOCKWELL),
    SeedClip("frontside-180", "flat", L, 4, 16, null),
    SeedClip("frontside-180", "flat", L, 1, 12, STOCKWELL),
    SeedClip("boardslide", "ledge", L, 2, 18, SOUTHBANK, landscape = true),
    SeedClip("drop-in", "mini-ramp", L, 6, 10, null, landscape = true),
    SeedClip("ollie", "flat", L, 2, 12, STOCKWELL, modifiers = listOf("switch")),
    // Working on: nothing landed yet (fails, bails and sketchy only)
    SeedClip("kickflip", "stairs", F, 1, 15, SOUTHBANK),
    SeedClip("kickflip", "stairs", B, 1, 16, SOUTHBANK),
    SeedClip("5-0-grind", "ledge", B, 3, 17, SOUTHBANK),
    SeedClip("backside-180", "flat", F, 6, 15, STOCKWELL),
    SeedClip("pop-shove-it", "flat", S, 3, 15, null),
    SeedClip("noseslide", "ledge", S, 2, 17, SOUTHBANK, landscape = true),
    SeedClip("ollie", "stairs", S, 1, 13, null),
    SeedClip("kickflip", "flat", S, 4, 12, STOCKWELL, modifiers = listOf("switch")),
)

/** "Working on" goals with no clip yet: (trick, context). */
private val GOALS = listOf("hardflip" to "flat", "varial-kickflip" to "flat", "crooked-grind" to "ledge")

private class DebugSeeder(private val context: Context) {

    private val container = SkativeContainer.get(context)
    private val storage = container.mediaStorage

    suspend fun run(): Int {
        logIn()
        finishFirstRun()
        wipePreviousSeed()

        val spotIds = SPOTS.map { spot ->
            container.scrapbook.spotIdFor(null, spot.name, Geohash.encode(spot.latitude, spot.longitude))
        }
        val catalogue = container.catalogue.catalogue(Sport.SKATE)

        var seeded = 0
        CLIPS.forEachIndexed { index, spec ->
            val ok = runCatching {
                seedClip(index, spec, spec.spot?.let { spotIds[it] }, catalogue)
            }.onFailure { Log.e(TAG, "clip $index (${spec.trickId}) failed", it) }.isSuccess
            if (ok) {
                seeded++
                Log.i(TAG, "clip ${index + 1}/${CLIPS.size} ${spec.trickId} ${spec.outcome}")
            }
        }

        GOALS.forEach { (trick, contextId) -> container.scrapbook.setGoal(Sport.SKATE, trick, contextId) }
        runCatching { seedEveryone() }.onFailure { Log.e(TAG, "everyone feed failed", it) }
        return seeded
    }

    /**
     * The Everyone feed, for the Feed tab's day rows and its player: strangers'
     * clips across three days, as if a relay had sent them, with the gate open.
     *
     * A logged-in rider is a Signet identity, and the gate only opens for one
     * whose guardian status says full autonomy *and* whose own switch is on
     * (FeedGate). Both are written here, to this emulator's caches -- in a real
     * build only My Signet's status record and the rider's switch in Settings
     * do that. Idempotent: rows and profiles are upserted by fixed ids.
     */
    private suspend fun seedEveryone() {
        val me = container.identity.loggedInPubkey() ?: return
        val now = System.currentTimeMillis() / 1000
        container.feedPreferences.setFeedEnabled(me, true)
        container.feedPreferences.setDependantStatus(
            SignetDependantStatus.Status(
                stage = SignetDependantStatus.Stage.FULL_AUTONOMY,
                rawStage = SignetDependantStatus.Stage.FULL_AUTONOMY.token,
                updatedAt = now,
                guardianPubkey = "0".repeat(64),
                createdAt = now,
            ),
            SignetDependantStatus.Stage.FULL_AUTONOMY.token,
        )
        val db = container.database
        EVERYONE_RIDERS.forEach { (name, pubkey) ->
            db.profileDao().upsert(ProfileEntity(pubkey = pubkey, displayName = name, createdAt = now, fetchedAt = System.currentTimeMillis()))
        }
        val dir = File(context.filesDir, "seed-everyone").apply { mkdirs() }
        EVERYONE.forEachIndexed { index, spec ->
            val file = File(dir, "e%02d.mp4".format(index + 1))
            if (!file.exists() || file.length() == 0L) {
                val look = Look(index = index + 11, title = spec.title, context = spec.rider, outcome = spec.outcome, number = index + 1)
                encodeVideo(file, 360, 640) { canvas, frame ->
                    if (spec.bright) drawBright(canvas, 360, 640, frame, spec.title) else look.drawFrame(canvas, 360, 640, frame)
                }
            }
            val createdAt = if (spec.daysAgo == 0) {
                now - (index + 1) * 25 * 60L
            } else {
                LocalDate.now().minusDays(spec.daysAgo.toLong()).atTime(spec.hour, 10)
                    .atZone(ZoneId.systemDefault()).toEpochSecond()
            }
            db.publicFeedDao().upsert(
                PublicFeedEntity(
                    id = "seed-everyone-%02d".format(index + 1),
                    kind = 22,
                    authorPubkey = EVERYONE_RIDERS.first { it.first == spec.rider }.second,
                    createdAt = createdAt,
                    title = spec.title,
                    videoUrl = "file://" + file.absolutePath,
                    imageUrl = null,
                    dim = "360x640",
                    durationSeconds = FRAMES.toDouble() / FPS,
                    sports = "skate",
                    outcome = spec.outcome.name.lowercase(),
                    receivedAt = System.currentTimeMillis(),
                ),
            )
        }
        Log.i(TAG, "everyone feed: ${EVERYONE.size} clips, gate open for ${me.take(8)}")
    }

    /** A near-white frame, for the player's header scrim to be seen against. */
    private fun drawBright(c: Canvas, w: Int, h: Int, frame: Int, title: String) {
        c.drawColor(Color.rgb(252, 250, 238))
        val sun = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 64) }
        c.drawCircle(w * 0.5f + 80f * sin(frame * 2 * PI / FRAMES).toFloat(), h * 0.62f, 70f, sun)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(90, 90, 90)
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        c.drawText(title, w / 2f, h * 0.35f, text)
    }

    /** A remembered Signet pairing to a random key: logged in for browsing, never able to sign. */
    private fun logIn() {
        val identity = container.identity
        if (identity.loggedInPubkey() == null) {
            val pubkey = LocalSigner(KeyGen.random()).pubkeyHex
            val endpoint = LocalSigner(KeyGen.random()).pubkeyHex
            val uri = Nip46.BunkerUri(
                remoteSignerPubkey = endpoint,
                relays = listOf("wss://127.0.0.1:9"),
                secret = null,
            ).toUri()
            identity.rememberSignet(uri, pubkey, endpointPubkey = endpoint, personaName = "SeedRider")
            Log.i(TAG, "logged in as ${pubkey.take(8)}")
        }
        // Set after the pairing: remembering a different pubkey clears the profile.
        if (identity.profile.value.displayName.isNullOrBlank()) identity.setProfile("SeedRider", null)
    }

    /** Sport pick done, visibility explainer shown, skate handle present: SkativeApp goes straight to MAIN. */
    private suspend fun finishFirstRun() {
        val prefs = OnboardingPreferences(context)
        prefs.completeOnboarding(setOf(Sport.SKATE))
        prefs.setVisibilityExplainerShown()
    }

    private suspend fun wipePreviousSeed() {
        val old = container.scrapbook.observeAllClaims().first().filter { it.claim.clipId.startsWith(CLIP_PREFIX) }
        old.forEach { container.scrapbook.deleteClaim(it.claim.id) }
        if (old.isNotEmpty()) Log.i(TAG, "removed ${old.size} earlier seeded clips")
    }

    private suspend fun seedClip(
        index: Int,
        spec: SeedClip,
        spotId: String?,
        catalogue: dev.forgesworn.skative.core.Catalogue,
    ) {
        val number = index + 1
        val clipId = "$CLIP_PREFIX%02d".format(number)
        val sourceId = "$SOURCE_PREFIX%02d".format(number)
        val trickName = catalogue.trick(spec.trickId)?.name ?: spec.trickId
        val contextName = catalogue.context(spec.contextId)?.name ?: spec.contextId
        val modifierNames = spec.modifiers.mapNotNull { catalogue.modifier(it)?.name }
        val title = (modifierNames + trickName).joinToString(" ")
        val look = Look(index = index, title = title, context = contextName, outcome = spec.outcome, number = number)

        val width = if (spec.landscape) 640 else 360
        val height = if (spec.landscape) 360 else 640

        storage.deletePartial(clipId)
        val videoFile = storage.clipFile(clipId)
        encodeVideo(videoFile, width, height) { canvas, frame -> look.drawFrame(canvas, width, height, frame) }
        check(videoFile.length() > 0) { "the encoder wrote nothing" }

        val probe = probe(videoFile, width, height, FRAMES * 1000L / FPS)
        val thumbnail = storage.thumbFile(clipId)
        writeJpeg(thumbnail, width, height) { look.drawFrame(it, width, height, FRAMES / 2) }
        val sticker = storage.stickerFile(clipId)
        writeJpeg(sticker, STICKER_SIZE, STICKER_SIZE) { look.drawSticker(it, STICKER_SIZE) }

        val performedAt = performedAtMillis(spec.daysAgo, spec.hour, minute = (index * 7) % 50)
        val fileHash = FileHash.sha256(videoFile)
        val source = SourceVideo(
            id = sourceId,
            sha256 = fileHash,
            capturedAt = performedAt,
            durationMs = probe.durationMs,
            width = probe.width,
            height = probe.height,
            deviceMake = "Seed",
            deviceModel = "Emulator",
            origin = SourceOrigin.IMPORT,
        )
        val clip = Clip(
            id = clipId,
            sourceVideoId = sourceId,
            trimStartMs = 0,
            trimEndMs = probe.durationMs,
            filePath = videoFile.absolutePath,
            thumbnailPath = thumbnail.absolutePath,
            stickerFrameMs = probe.durationMs / 2,
            stickerCropX = 0f,
            stickerCropY = 0f,
            stickerCropSize = 1f,
            sha256 = fileHash,
            createdAt = System.currentTimeMillis(),
            width = probe.width,
            height = probe.height,
            rotation = null,
        )
        val modifierIds = spec.modifiers.sorted()
        container.scrapbook.saveNewClip(
            NewClipRequest(
                source = source,
                clip = clip,
                sport = Sport.SKATE,
                trickId = spec.trickId,
                contextId = spec.contextId,
                modifierIds = modifierIds,
                label = ClaimLabel.build(catalogue, spec.trickId, spec.contextId, modifierIds),
                outcome = spec.outcome,
                performedAt = performedAt,
                spotId = spotId,
            ),
        )
    }

    private fun performedAtMillis(daysAgo: Int, hour: Int, minute: Int): Long =
        LocalDate.now().minusDays(daysAgo.toLong()).atTime(hour, minute)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private class Probe(val width: Int, val height: Int, val durationMs: Long)

    /** What the file itself says, so the rows describe the video that is really there. */
    private fun probe(file: File, fallbackWidth: Int, fallbackHeight: Int, fallbackDurationMs: Long): Probe {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            fun int(key: Int) = retriever.extractMetadata(key)?.toIntOrNull()
            Probe(
                width = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: fallbackWidth,
                height = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: fallbackHeight,
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0 } ?: fallbackDurationMs,
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun writeJpeg(file: File, width: Int, height: Int, draw: (Canvas) -> Unit) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            draw(Canvas(bitmap))
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { out -> check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * H.264 through a codec input surface, muxed to MP4. The drain runs on its own
     * thread so a full encoder never leaves the drawing thread stuck in lockCanvas.
     * Presentation times are rewritten to an even 30 fps (the surface stamps
     * frames with the wall clock, which would make a 2 s clip last a blink).
     */
    private fun encodeVideo(file: File, width: Int, height: Int, draw: (Canvas, Int) -> Unit) {
        file.parentFile?.mkdirs()
        file.delete()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val problem = AtomicReference<Throwable?>(null)
        val muxerStarted = AtomicBoolean(false)
        var inputSurface: android.view.Surface? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()

            val drainer = thread(name = "SeedDrain") {
                try {
                    val info = MediaCodec.BufferInfo()
                    var track = -1
                    var written = 0
                    var done = false
                    while (!done) {
                        val index = codec.dequeueOutputBuffer(info, 10_000)
                        when {
                            index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                            index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                track = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted.set(true)
                            }
                            index >= 0 -> {
                                val buffer = codec.getOutputBuffer(index)
                                val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                if (!isConfig && info.size > 0 && buffer != null && muxerStarted.get()) {
                                    buffer.position(info.offset)
                                    buffer.limit(info.offset + info.size)
                                    info.presentationTimeUs = written * 1_000_000L / FPS
                                    written++
                                    muxer.writeSampleData(track, buffer, info)
                                }
                                codec.releaseOutputBuffer(index, false)
                                if (endOfStream) done = true
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    problem.set(failure)
                }
            }

            try {
                for (frame in 0 until FRAMES) {
                    if (problem.get() != null) break
                    val canvas = surface.lockCanvas(null)
                    try {
                        draw(canvas, frame)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                }
                codec.signalEndOfInputStream()
            } finally {
                drainer.join(30_000)
            }
            problem.get()?.let { throw it }
            check(muxerStarted.get()) { "the encoder never produced a frame" }
        } finally {
            if (muxerStarted.get()) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface?.release() }
        }
    }

    companion object {
        const val STICKER_SIZE = 600
    }
}

/** How one clip looks: colour from its index, big words, something moving. */
private class Look(
    private val index: Int,
    private val title: String,
    private val context: String,
    private val outcome: Outcome,
    private val number: Int,
) {
    private val base: Int = Color.HSVToColor(floatArrayOf((index * 47) % 360f, 0.65f, 0.55f))
    private val dark: Int = Color.HSVToColor(floatArrayOf((index * 47) % 360f, 0.75f, 0.35f))
    private val outcomeColour: Int = when (outcome) {
        Outcome.LANDED -> 0xFF2E9E4F.toInt()
        Outcome.BAIL -> 0xFFD64545.toInt()
        Outcome.FAIL -> 0xFFB03060.toInt()
        Outcome.SKETCHY -> 0xFFE0A020.toInt()
    }

    fun drawFrame(c: Canvas, w: Int, h: Int, frame: Int) {
        val u = min(w, h) / 360f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(base)

        // Moving stripes across the top: the obvious "this is playing" cue.
        paint.color = Color.argb(60, 255, 255, 255)
        val stripe = 40f * u
        val shift = (frame * 6f * u) % (stripe * 2)
        var x = -stripe * 2 + shift
        while (x < w) {
            c.drawRect(x, 0f, x + stripe, h * 0.08f, paint)
            x += stripe * 2
        }

        // Ground band.
        paint.color = dark
        c.drawRect(0f, h * 0.78f, w.toFloat(), h.toFloat(), paint)

        // Title, context, outcome.
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 40f * u
        var bottom = c.lines(wrap(title, paint, w * 0.9f), w / 2f, h * 0.12f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 24f * u
        bottom = c.lines(wrap("on $context", paint, w * 0.9f), w / 2f, bottom + 6f * u, paint)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 34f * u
        val label = outcome.name
        val pillW = paint.measureText(label) + 36f * u
        val pillTop = bottom + 14f * u
        val pill = RectF(w / 2f - pillW / 2, pillTop, w / 2f + pillW / 2, pillTop + 52f * u)
        val keep = paint.color
        paint.color = outcomeColour
        c.drawRoundRect(pill, 26f * u, 26f * u, paint)
        paint.color = keep
        c.drawText(label, w / 2f, pill.top - paint.ascent() + 6f * u, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 22f * u
        c.drawText("#%02d  ·  %.1fs".format(number, frame / FPS.toFloat()), w / 2f, pill.bottom + 36f * u, paint)

        // The "board": slides left and right and bobs, with turning wheels.
        val t = frame / FRAMES.toFloat()
        val boardW = 120f * u
        val boardX = (w - boardW) * (0.5f + 0.5f * sin(2 * PI * 2 * t).toFloat())
        val boardY = h * 0.78f - 22f * u - 14f * u * (0.5f + 0.5f * sin(2 * PI * 4 * t).toFloat())
        paint.color = Color.WHITE
        c.drawRoundRect(RectF(boardX, boardY, boardX + boardW, boardY + 12f * u), 6f * u, 6f * u, paint)
        paint.color = Color.argb(255, 30, 30, 30)
        c.drawCircle(boardX + 22f * u, boardY + 18f * u, 9f * u, paint)
        c.drawCircle(boardX + boardW - 22f * u, boardY + 18f * u, 9f * u, paint)
        paint.color = Color.WHITE
        val spin = frame * 24f
        c.save()
        c.rotate(spin, boardX + 22f * u, boardY + 18f * u)
        c.drawRect(boardX + 22f * u - 1.5f * u, boardY + 18f * u - 8f * u, boardX + 22f * u + 1.5f * u, boardY + 18f * u + 8f * u, paint)
        c.restore()
        c.save()
        c.rotate(spin, boardX + boardW - 22f * u, boardY + 18f * u)
        c.drawRect(boardX + boardW - 22f * u - 1.5f * u, boardY + 18f * u - 8f * u, boardX + boardW - 22f * u + 1.5f * u, boardY + 18f * u + 8f * u, paint)
        c.restore()

        // Progress bar.
        paint.color = Color.argb(90, 255, 255, 255)
        c.drawRect(0f, h - 10f * u, w.toFloat(), h.toFloat(), paint)
        paint.color = Color.WHITE
        c.drawRect(0f, h - 10f * u, w * t, h.toFloat(), paint)
    }

    fun drawSticker(c: Canvas, size: Int) {
        val u = size / 600f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(base)
        paint.color = dark
        c.drawRect(0f, size * 0.72f, size.toFloat(), size.toFloat(), paint)
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 76f * u
        var bottom = c.lines(wrap(title, paint, size * 0.88f), size / 2f, size * 0.10f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 42f * u
        bottom = c.lines(wrap(context, paint, size * 0.88f), size / 2f, bottom + 8f * u, paint)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 48f * u
        val label = outcome.name
        val pillW = paint.measureText(label) + 56f * u
        val pill = RectF(size / 2f - pillW / 2, size * 0.78f, size / 2f + pillW / 2, size * 0.78f + 84f * u)
        paint.color = outcomeColour
        c.drawRoundRect(pill, 42f * u, 42f * u, paint)
        paint.color = Color.WHITE
        c.drawText(label, size / 2f, pill.top - paint.ascent() + 10f * u, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 34f * u
        c.drawText("#%02d".format(number), size - 60f * u, 54f * u, paint)
    }
}

/** Draws [lines] centred on [cx] from [top]; returns the y just below the last one. */
private fun Canvas.lines(lines: List<String>, cx: Float, top: Float, paint: Paint): Float {
    var y = top - paint.ascent()
    for (line in lines) {
        drawText(line, cx, y, paint)
        y += paint.fontSpacing
    }
    return y - paint.fontSpacing + paint.descent()
}

/** Word-wraps [text] to [maxWidth] with the paint's current size; a single long word stays on its own line. */
private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
    val lines = mutableListOf<String>()
    var current = ""
    for (word in text.split(' ').filter { it.isNotEmpty() }) {
        val candidate = if (current.isEmpty()) word else "$current $word"
        if (current.isNotEmpty() && paint.measureText(candidate) > maxWidth) {
            lines += current
            current = word
        } else {
            current = candidate
        }
    }
    if (current.isNotEmpty()) lines += current
    return lines.ifEmpty { listOf("") }
}
