package dev.forgesworn.skative.media.roll

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What a roll is encoded at. 1080p by default, 720p for a longer window on a warm phone. */
enum class RollQuality(val width: Int, val height: Int, val videoBitrate: Int, val label: String) {
    P1080(1920, 1080, 10_000_000, "1080p"),
    P720(1280, 720, 5_000_000, "720p"),
}

/**
 * The camera that saves nothing until it is asked to (decisions-v0.2 §16).
 *
 * Camera2 rather than CameraX, because `VideoCapture` writes to a file as it
 * goes and there is no way to ask it for the last twenty seconds. Two targets
 * hang off one repeating request: the preview the rider sees, and a
 * `MediaCodec` input surface whose encoded output goes straight into a
 * [RollRing] and, unless a Keep asks for it, nowhere else.
 *
 * Everything here is verified on the device rather than in a test: the pieces
 * that can be reasoned about -- what a window selects, what the muxer is told,
 * which way up the file plays, how far it is zoomed in -- are [KeepPlan],
 * [RollMuxPlan], [RollOrientation] and [RollZoom], and they are.
 *
 * The zoom (§25j) is applied to the live capture and is **not** recorded in
 * the roll's metadata: a Keep writes the frames the camera produced, so a clip
 * cut from a zoomed roll simply has that framing and nothing anywhere says it
 * was zoomed.
 */
class RollRecorder(private val context: Context) {

    /** Everything a kept roll needs to become a file, gathered under one lock. */
    data class Kept(
        val plan: RollMuxPlan.Plan,
        val videoFormat: MediaFormat,
        val audioFormat: MediaFormat?,
        val orientationHint: Int,
        val width: Int,
        val height: Int,
    )

    private var thread: HandlerThread? = null

    /**
     * The roll's own thread. `@Volatile` for the same reason [session] is: a
     * zoom arrives from the screen's thread and has to see either the live
     * handler or the null a teardown left, never a stale one.
     */
    @Volatile
    private var handler: Handler? = null

    private var camera: CameraDevice? = null

    /**
     * The four fields two threads share.
     *
     * A Keep reads them from the caller's thread while the encoder callbacks
     * on the roll's `HandlerThread` are writing them, and `isRolling` is read
     * from a third -- the screen's. Without `@Volatile` a Keep is entitled to
     * see a stale null format and refuse a roll that is plainly buffering, and
     * a start is entitled to see a stale session and think the camera is
     * already open.
     */
    @Volatile
    private var session: CameraCaptureSession? = null

    private var videoCodec: MediaCodec? = null
    private var videoInput: Surface? = null

    @Volatile
    private var videoFormat: MediaFormat? = null

    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null

    @Volatile
    private var audioFormat: MediaFormat? = null
    private val audioRunning = AtomicBoolean(false)

    @Volatile
    private var ring: RollRing? = null
    private var syncFrames: Runnable? = null

    /**
     * How far the camera's timestamps are from this process's `nanoTime`,
     * measured from the frames themselves rather than believed from
     * `SENSOR_INFO_TIMESTAMP_SOURCE` -- see [RollClock] for what trusting that
     * produced on a real Pixel.
     */
    @Volatile
    private var videoClockOffsetUs: Long = 0L

    @Volatile
    private var haveVideoClock: Boolean = false

    /** `SENSOR_ORIENTATION` of the camera in use, kept so the hint can move. */
    private var sensorOrientation: Int = 90

    var quality: RollQuality = RollQuality.P1080
        private set

    /**
     * Which way up the *next* Keep will be written.
     *
     * Recomputed whenever the phone is turned rather than frozen at the moment
     * the roll started. Nothing rotates pixels -- the sensor hands over the
     * same landscape frames however the phone is held -- so this is only a
     * number in the file's header, and the honest value for it is the one that
     * was true when the rider tapped Keep. Freezing it at start is what makes
     * a rider who opens the screen in portrait and then turns the phone
     * sideways to film get a whole session of files that play on their side.
     */
    @Volatile
    var orientationHint: Int = 0
        private set
    var recordingAudio: Boolean = false
        private set

    /**
     * How far in the capture is zoomed (§25j), and how far this camera will go.
     *
     * Kept across a stop, so the ratio the rider set is re-applied when the
     * session is rebuilt -- a Keep, or a resolution change -- rather than
     * snapping back to 1x under a filmer who is still following the rider in.
     * The ceiling is whatever the camera reported when it was opened; until
     * one has been, there is no zoom to be had.
     */
    @Volatile
    private var zoomRatio: Float = RollZoom.NO_ZOOM

    @Volatile
    private var maxZoomRatio: Float = RollZoom.NO_ZOOM

    /**
     * Whether this camera takes a ratio or a crop.
     *
     * Not simply the API level: a phone on API 30+ is allowed to report no
     * `CONTROL_ZOOM_RATIO_RANGE` at all, and the honest answer for it is the
     * older crop path rather than no zoom.
     */
    @Volatile
    private var zoomByRatio: Boolean = false

    /**
     * Whether a zoom re-submission is already queued on the roll's thread.
     *
     * A pinch reports a frame at a time, and each one is a `build()` and a
     * `setRepeatingRequest` -- real work on the thread the camera's callbacks
     * run on. At most one is queued: the runnable reads [zoomRatio] from the
     * field when it runs, so a single pending post always carries the latest
     * value the rider's fingers arrived at.
     */
    private val zoomPending = AtomicBoolean(false)

    /** `SENSOR_INFO_ACTIVE_ARRAY_SIZE`, for the API-29 crop. */
    @Volatile
    private var activeArray: RollZoom.Crop? = null

    /**
     * The repeating request as it was built, kept so a zoom can change one key
     * and re-submit it.
     *
     * Published only once the first request has gone in, and from then on
     * touched only on the roll's `HandlerThread`: a builder is not thread
     * safe, and a zoom arriving while [open] was still using it would be two
     * threads inside one `build()`.
     */
    @Volatile
    private var requestBuilder: CaptureRequest.Builder? = null

    /** The size the preview surface should be told to hold. */
    var previewSize: Size = Size(1920, 1080)
        private set

    val isRolling: Boolean get() = session != null

    /**
     * Why the camera went away mid-roll, or null while it has not.
     *
     * The open callbacks used to report a disconnect or an error only while
     * the open itself was waiting: once the camera was running, another app
     * taking it (or the camera service dying) closed the device and told
     * nobody, so the screen went on saying "rolling" over a frozen preview
     * and a ring that had stopped filling. Read by the screen's ticker.
     */
    @Volatile
    var cameraLost: String? = null
        private set

    /** Microseconds on the same clock the camera stamps its frames with. */
    fun nowUs(): Long = monotonicUs() + videoClockOffsetUs

    private fun monotonicUs(): Long = System.nanoTime() / 1_000L

    /**
     * Opens the camera, wires the encoders up and starts the repeating
     * request. Returns when frames are being buffered, throws when the camera
     * says no (another app has it, the permission was revoked mid-flight).
     */
    @SuppressLint("MissingPermission")
    suspend fun start(
        preview: Surface,
        quality: RollQuality,
        windowSeconds: Int,
        withAudio: Boolean,
        surfaceRotation: Int,
    ) = withContext(Dispatchers.Default) {
        // Off the main thread on purpose. Opening a camera, creating two
        // `MediaCodec`s, configuring them and starting an `AudioRecord` is
        // several hundred milliseconds of blocking work, and doing it on the
        // main thread is a visible stall every time the screen is opened.
        check(session == null) { "already rolling" }
        cameraLost = null
        try {
            open(preview, quality, windowSeconds, withAudio, surfaceRotation)
        } catch (failure: Throwable) {
            // Half a camera is worse than none: a `CameraDevice` left open is
            // one no other app -- and no later attempt of this one -- can have.
            runCatching { stopBlocking() }
            throw failure
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(
        preview: Surface,
        quality: RollQuality,
        windowSeconds: Int,
        withAudio: Boolean,
        surfaceRotation: Int,
    ) {
        this.quality = quality

        val thread = HandlerThread("skative-roll").also { it.start() }
        this.thread = thread
        val handler = Handler(thread.looper)
        this.handler = handler

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = backCameraId(manager) ?: error("this phone has no back camera")
        val characteristics = manager.getCameraCharacteristics(cameraId)
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        orientationHint = RollOrientation.hint(sensorOrientation, surfaceRotation)
        previewSize = previewSizeFor(characteristics, quality)
        readZoomRange(characteristics)

        val audioEnabled = withAudio && hasAudioPermission()
        recordingAudio = audioEnabled
        ring = RollRing(
            RollRing.capacityBytes(
                windowSeconds = windowSeconds,
                videoBitrate = quality.videoBitrate,
                audioBitrate = if (audioEnabled) AUDIO_BITRATE else 0,
            ),
        )

        startVideoEncoder(quality, handler)
        if (audioEnabled) startAudioEncoder()

        val camera = openCamera(manager, cameraId, handler)
        this.camera = camera

        val targets = listOf(preview, requireNotNull(videoInput))
        val session = configureSession(camera, targets, handler)
        this.session = session

        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            targets.forEach { addTarget(it) }
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(FRAME_RATE, FRAME_RATE))
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        }
        // On the very first request, not after it: this is what re-applies the
        // rider's zoom when the session is rebuilt -- after a Keep, or after a
        // resolution change -- so the framing survives the restart (§25j).
        builder.applyZoom()
        session.setRepeatingRequest(builder.build(), null, handler)
        requestBuilder = builder

        startSyncFrameTimer(handler)
    }

    // --- zoom (§25j) -------------------------------------------------------

    /**
     * How far this camera zooms, read once when it is opened.
     *
     * Two keys for one idea: a ratio from API 30, and a crop out of the
     * sensor's active array before that, with the maximum expressed as the
     * same ratio either way. Which one is used is decided by what the camera
     * actually reported rather than by the API level -- a phone on API 30+
     * that has no `CONTROL_ZOOM_RATIO_RANGE` still zooms perfectly well by
     * crop, and the ceiling only drops to 1x when there is genuinely nothing
     * to work with: no reported maximum, or no active array to cut out of.
     * The rider's stored ratio is brought inside the new camera's range here
     * -- a phone whose 720p path reports a shorter reach than its 1080p one
     * would otherwise carry an impossible number into the request.
     */
    private fun readZoomRange(characteristics: CameraCharacteristics) {
        activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?.let { RollZoom.Crop(it.left, it.top, it.right, it.bottom) }
        val ratioCeiling = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
        } else {
            null
        }
        zoomByRatio = ratioCeiling != null
        maxZoomRatio = when {
            ratioCeiling != null -> ratioCeiling
            // The crop path has nowhere to cut from, so the label must not
            // promise a zoom no request would ever carry.
            activeArray == null -> RollZoom.NO_ZOOM
            else -> characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?: RollZoom.NO_ZOOM
        }
        zoomRatio = RollZoom.clamp(zoomRatio, RollZoom.NO_ZOOM, maxZoomRatio)
    }

    /**
     * Zooms to [ratio] and returns the value that will be requested, after
     * clamping to what this camera reported it can do -- so the screen's label
     * cannot promise a factor the request will not even ask for. The camera's
     * own answer arrives in the frames, not here.
     *
     * Safe to call while recording: one key changes and the repeating request
     * is re-submitted; the encoder and the ring never learn anything happened.
     */
    fun setZoom(ratio: Float): Float {
        val clamped = RollZoom.clamp(ratio, RollZoom.NO_ZOOM, maxZoomRatio)
        zoomRatio = clamped
        // Everything that touches the builder happens on the roll's own thread;
        // the caller is the screen's. A stop between the post and the run
        // leaves both fields null, which is the whole of the handling needed.
        val handler = handler ?: return clamped
        // Coalesced: a pinch arrives a frame at a time, and queueing a build()
        // and a setRepeatingRequest for every one of them piles work onto the
        // thread the camera's callbacks run on. One post is enough, because it
        // reads the field rather than a captured value.
        if (zoomPending.compareAndSet(false, true)) {
            handler.post {
                // Cleared first, so a zoom that lands while this is running
                // queues the next post rather than being dropped.
                zoomPending.set(false)
                val session = session ?: return@post
                val builder = requestBuilder ?: return@post
                runCatching {
                    builder.applyZoom()
                    session.setRepeatingRequest(builder.build(), null, handler)
                }.onFailure { Log.w(TAG, "the camera would not take the zoom", it) }
            }
        }
        return clamped
    }

    private fun CaptureRequest.Builder.applyZoom() {
        if (zoomByRatio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
            return
        }
        val active = activeArray ?: return
        val crop = RollZoom.cropRegion(active, zoomRatio)
        set(CaptureRequest.SCALER_CROP_REGION, Rect(crop.left, crop.top, crop.right, crop.bottom))
    }

    /**
     * The phone was turned. Only the header hint moves -- the encoder, the
     * session and everything in the ring are unaffected, which is why this is
     * not a restart and why the seconds already buffered stay keepable.
     */
    fun setSurfaceRotation(surfaceRotation: Int) {
        orientationHint = RollOrientation.hint(sensorOrientation, surfaceRotation)
    }

    /** The rider moved the window picker mid-roll; the ring's cap moves with it. */
    fun setWindow(windowSeconds: Int) {
        ring?.resize(
            RollRing.capacityBytes(
                windowSeconds = windowSeconds,
                videoBitrate = quality.videoBitrate,
                audioBitrate = if (recordingAudio) AUDIO_BITRATE else 0,
            ),
        )
    }

    /**
     * What the last [windowSeconds] hold, right now. The ring keeps filling
     * while the caller writes the file: this only copies the references.
     */
    fun keep(windowSeconds: Int): Kept? {
        val ring = ring ?: return null
        val videoFormat = videoFormat ?: return null
        val samples = ring.snapshot()
        val selection = KeepPlan.select(
            samples = samples,
            windowUs = windowSeconds * 1_000_000L,
            // Off the stream, not off a system clock: the samples and the
            // window have to be measured against the same thing (RollClock).
            nowUs = RollClock.nowUsOf(samples, fallbackUs = nowUs()),
        )
        val plan = RollMuxPlan.of(selection)
        if (plan.isEmpty) return null
        return Kept(
            plan = plan,
            videoFormat = videoFormat,
            audioFormat = audioFormat.takeIf { plan.audioSlot != null },
            orientationHint = orientationHint,
            width = quality.width,
            height = quality.height,
        )
    }

    /**
     * Ends the roll. Everything still in the ring is dropped, which is the point.
     *
     * [NonCancellable], because the caller's scope is often being cancelled at
     * exactly this moment -- a cleared view model, a screen leaving the
     * foreground -- and a teardown that is itself cancelled leaves the camera
     * open for whatever opens next.
     */
    suspend fun stop() = withContext(Dispatchers.Default + NonCancellable) { stopBlocking() }

    /**
     * The teardown itself. Blocking: it joins the audio thread and closes a
     * camera, neither of which the main thread should ever wait on.
     */
    private fun stopBlocking() {
        syncFrames?.let { handler?.removeCallbacks(it) }
        syncFrames = null
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        requestBuilder = null
        // The thread is about to quit, taking any queued zoom with it; leaving
        // the flag set would stop the *next* session ever posting one.
        zoomPending.set(false)
        runCatching { camera?.close() }
        camera = null

        audioRunning.set(false)
        runCatching { audioThread?.join(AUDIO_JOIN_MS) }
        audioThread = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null
        runCatching { videoInput?.release() }
        videoInput = null

        ring?.clear()
        ring = null
        haveVideoClock = false
        videoClockOffsetUs = 0L
        videoFormat = null
        audioFormat = null

        thread?.quitSafely()
        thread = null
        handler = null
    }

    // --- camera ------------------------------------------------------------

    private fun backCameraId(manager: CameraManager): String? =
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull()


    @SuppressLint("MissingPermission")
    private suspend fun openCamera(manager: CameraManager, id: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { continuation ->
            manager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (continuation.isActive) continuation.resume(device) else device.close()
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("the camera was taken away"))
                        } else {
                            cameraLost = "The camera was taken by another app."
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("camera error $error"))
                        } else {
                            cameraLost = "The camera stopped (error $error)."
                        }
                    }
                },
                handler,
            )
        }

    private suspend fun configureSession(
        camera: CameraDevice,
        targets: List<Surface>,
        handler: Handler,
    ): CameraCaptureSession = suspendCancellableCoroutine { continuation ->
        val executor = Executor { command -> handler.post(command) }
        val configuration = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            targets.map { OutputConfiguration(it) },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (continuation.isActive) continuation.resume(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException("the camera would not take these surfaces"))
                    }
                }
            },
        )
        camera.createCaptureSession(configuration)
    }

    // --- video encoder -----------------------------------------------------

    private fun startVideoEncoder(quality: RollQuality, handler: Handler) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, quality.width, quality.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            // One second is the shortest this key can express; §16's half a
            // second comes from the explicit sync-frame requests below.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    onEncoded(codec, index, info, RollTrack.VIDEO)
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    videoFormat = format
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    Log.e(TAG, "video encoder failed", e)
                }
            },
            handler,
        )
        // Held before it is started, not after: a codec that throws out of
        // `start()` still has a surface and a thread behind it, and only the
        // field makes it something stop() can release.
        videoCodec = codec
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        videoInput = codec.createInputSurface()
        codec.start()
    }

    /**
     * §16 wants a keyframe every half second so a Keep never starts later than
     * the window asked for; `KEY_I_FRAME_INTERVAL` is integer seconds, so the
     * other half of each second is asked for by hand.
     */
    private fun startSyncFrameTimer(handler: Handler) {
        val request = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
        val runnable = object : Runnable {
            override fun run() {
                runCatching { videoCodec?.setParameters(request) }
                handler.postDelayed(this, KEYFRAME_INTERVAL_MS)
            }
        }
        syncFrames = runnable
        handler.postDelayed(runnable, KEYFRAME_INTERVAL_MS)
    }

    // --- audio encoder -----------------------------------------------------

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startAudioEncoder() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BUFFER_BYTES)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val record = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, AUDIO_BUFFER_BYTES) * 2,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "no audio recorder; rolling silent")
            record.release()
            runCatching { codec.stop() }
            codec.release()
            audioCodec = null
            recordingAudio = false
            return
        }
        audioRecord = record
        record.startRecording()
        audioRunning.set(true)
        audioThread = Thread({ pumpAudio(record, codec) }, "skative-roll-audio").also { it.start() }
    }

    /**
     * Reads PCM and feeds the AAC encoder, stamping each buffer on the same
     * clock the camera uses -- a video track on `elapsedRealtime` and an audio
     * track on `nanoTime` would be however long the phone has slept apart.
     */
    private fun pumpAudio(record: AudioRecord, codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val discard = java.nio.ByteBuffer.allocateDirect(AUDIO_BUFFER_BYTES)
        var baseUs = -1L
        var frames = 0L
        try {
            while (audioRunning.get()) {
                // Until the camera has produced a frame there is no timebase to
                // stamp audio on, and audio stamped on the wrong one is worse
                // than no audio: it lands hours away from the video in the file.
                if (!haveVideoClock) {
                    discard.clear()
                    record.read(discard, discard.capacity())
                    continue
                }
                val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val buffer = codec.getInputBuffer(inputIndex)
                    if (buffer != null) {
                        buffer.clear()
                        val read = record.read(buffer, buffer.capacity())
                        if (read > 0) {
                            if (baseUs < 0) baseUs = nowUs() - read.toLong() * 1_000_000L / (SAMPLE_RATE * BYTES_PER_FRAME)
                            val ptsUs = baseUs + frames * 1_000_000L / SAMPLE_RATE
                            codec.queueInputBuffer(inputIndex, 0, read, ptsUs, 0)
                            frames += read / BYTES_PER_FRAME
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, 0, maxOf(baseUs, 0L), 0)
                        }
                    }
                }
                var outputIndex = codec.dequeueOutputBuffer(info, 0)
                while (outputIndex >= 0) {
                    onEncoded(codec, outputIndex, info, RollTrack.AUDIO)
                    outputIndex = codec.dequeueOutputBuffer(info, 0)
                }
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    audioFormat = codec.outputFormat
                }
            }
        } catch (failure: IllegalStateException) {
            // The codec was released underneath us by stop(); nothing to do.
            Log.d(TAG, "audio pump ended: ${failure.message}")
        }
    }

    // --- both encoders -----------------------------------------------------

    private fun onEncoded(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo, track: RollTrack) {
        try {
            // Codec config bytes belong to the track format, not to the
            // stream: handing them to the muxer as a sample corrupts the file.
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (track == RollTrack.VIDEO && !isConfig && info.size > 0) {
                // Each frame re-states where the camera's clock is relative to
                // ours; the audio stamps and nowUs() both ride on this.
                videoClockOffsetUs = info.presentationTimeUs - monotonicUs()
                haveVideoClock = true
            }
            if (!isConfig && info.size > 0) {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size)
                    buffer.get(bytes)
                    if (track == RollTrack.AUDIO && audioFormat == null) {
                        audioFormat = runCatching { codec.outputFormat }.getOrNull()
                    }
                    ring?.add(RollSample(track, info.presentationTimeUs, info.flags, bytes))
                }
            }
            codec.releaseOutputBuffer(index, false)
        } catch (failure: IllegalStateException) {
            Log.d(TAG, "encoder output after stop: ${failure.message}")
        }
    }

    companion object {
        private const val TAG = "RollRecorder"

        /**
         * The buffer size to hand the preview surface, worked out without
         * opening the camera: the `SurfaceView` has to be told before the
         * session is configured, or the camera picks a size for it from the
         * view's own shape and the preview comes out stretched.
         */
        fun previewSize(context: Context, quality: RollQuality): Size = runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = manager.cameraIdList.firstOrNull { camera ->
                manager.getCameraCharacteristics(camera).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.first()
            previewSizeFor(manager.getCameraCharacteristics(id), quality)
        }.getOrDefault(Size(quality.width, quality.height))

        private fun previewSizeFor(characteristics: CameraCharacteristics, quality: RollQuality): Size {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return Size(quality.width, quality.height)
            val sizes = map.getOutputSizes(android.view.SurfaceHolder::class.java).orEmpty()
            val wanted = quality.width.toFloat() / quality.height
            return sizes
                .filter { it.width <= quality.width && kotlin.math.abs(it.width.toFloat() / it.height - wanted) < 0.05f }
                .maxByOrNull { it.width.toLong() * it.height }
                ?: Size(quality.width, quality.height)
        }
        const val FRAME_RATE = 30
        const val KEYFRAME_INTERVAL_MS = 500L
        const val AUDIO_BITRATE = 128_000
        private const val SAMPLE_RATE = 44_100
        private const val CHANNELS = 1
        private const val BYTES_PER_FRAME = 2
        private const val AUDIO_BUFFER_BYTES = 8_192
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val AUDIO_JOIN_MS = 500L
    }
}
