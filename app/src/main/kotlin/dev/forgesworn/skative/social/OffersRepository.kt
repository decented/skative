package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.CatalogueRepository
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.hexToBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The rider's side of a train: the offers inbox, and what Accept and Decline
 * actually do (decisions-v0.2 §15).
 *
 * Accept is the only path in the app that creates a claim out of somebody
 * else's work, so two things about it are deliberate:
 *
 * - **the claim is Private**, like every other new claim (§4). A rider who is
 *   handed a clip of themselves has not decided to publish it, and the app
 *   does not decide for them;
 * - **the offer's blob is recorded on the claim**. The file on Blossom is the
 *   rider's clip, encrypted with a key they now hold, so recording it means
 *   the claim's content hash names that blob -- which is exactly the hash the
 *   filmer's automatic vouch binds to -- and a later Friends share reuses the
 *   blob rather than minting a second one and orphaning the vouch.
 *
 * Decline drops the key material and tells nobody. §15 is explicit that a
 * decline sends nothing, and silence is the point: a rider who does not want a
 * clip of themselves in circulation should not have to say so out loud.
 */
class OffersRepository(
    private val db: SkativeDatabase,
    private val scrapbook: ScrapbookRepository,
    private val catalogue: CatalogueRepository,
    private val media: MediaStorage,
    private val blossom: BlossomClient,
    private val publisher: Publisher,
    private val cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /**
     * Everything this repository reads is a file it has just decrypted into
     * the scrapbook, so it needs no Context to open one (§7).
     */
    private val frames = dev.forgesworn.skative.media.FrameExtractor.forFiles()

    /**
     * Everything unanswered and inside its 30 days, newest first.
     *
     * The clock is re-read rather than captured. A Room flow re-runs its query
     * when the table changes, and nothing changes in `clip_offers` when an
     * offer simply runs out of days -- so a `now` fixed when the flow was
     * built left a lapsed offer sitting in the inbox until the app was
     * relaunched, which is the mirror of the case `ClipOfferDao`'s own doc
     * says the SQL filter exists to avoid.
     *
     * So the query is re-subscribed on a slow tick. A minute is far finer than
     * the thirty days being measured and costs one indexed read of a list that
     * is never more than a handful long.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeInbox(): Flow<List<InboxOffer>> =
        lapseTicks()
            .flatMapLatest {
                db.clipOfferDao().observePending(
                    nowSeconds = now() / 1000,
                    expirySeconds = dev.forgesworn.skative.protocol.ClipOffer.EXPIRY_SECONDS,
                )
            }
            .map { rows -> rows.map { it.toInboxOffer() } }

    private fun lapseTicks(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(LAPSE_TICK_MILLIS)
        }
    }

    suspend fun offer(offerId: String): InboxOffer? = db.clipOfferDao().byId(offerId)?.toInboxOffer()

    /**
     * Fetches and decrypts the sticker so the inbox can show a face rather
     * than a grey square.
     *
     * Into the cache, not the scrapbook: nothing has been accepted yet, and
     * the OS is free to reclaim it. A failure is silent -- an offer with no
     * picture is still an offer, and a rider on no signal should still see
     * who it is from and what it says.
     *
     * Everything about this call is somebody else's instruction: the url came
     * on an event the filmer signed, and until the rider has answered, the
     * offer is a stranger's request that this phone open a socket. So it is
     * **called on demand**, when the row is actually on screen, rather than
     * for every offer the moment one arrives -- and it fetches over https
     * only, under a size cap, checking the blob's own hash where the filmer
     * sent one ([ClipOffer.imageHash]).
     */
    suspend fun fetchSticker(offerId: String): String? {
        val row = db.clipOfferDao().byId(offerId) ?: return null
        row.stickerPath?.let { path -> if (File(path).exists()) return path }
        val url = row.imageUrl ?: return null
        val key = row.contentKeyHex ?: return null
        return runCatching {
            val encrypted = File(cacheDir, "$offerId-sticker.blob").apply { parentFile?.mkdirs() }
            blossom.download(
                url = url,
                destination = encrypted,
                expectedSha256 = row.imageHash,
                requireHttps = true,
                maxBytes = MAX_STICKER_BYTES,
            )
            val plain = File(cacheDir, "$offerId-sticker.jpg")
            decryptTo(encrypted, plain, key)
            encrypted.delete()
            db.clipOfferDao().setStickerPath(offerId, plain.absolutePath)
            plain.absolutePath
        }.getOrNull()
    }

    /**
     * Takes the clip: downloads it, decrypts it into the scrapbook, makes the
     * claim, and tells the filmer.
     *
     * Returns the new claim's id.
     */
    suspend fun accept(offerId: String, onProgress: (Int) -> Unit = {}): String {
        val row = db.clipOfferDao().byId(offerId) ?: throw IOException("that offer is gone")
        row.claimId?.let { return it }
        // Asked before the download and the save, not at the queue after
        // them: an offer marked accepted with no reply queued is one the
        // filmer never hears about.
        publisher.requireLoggedIn()
        val url = row.blobUrl ?: throw IOException("that offer has no clip to download")
        val key = row.contentKeyHex ?: throw IOException("that offer came without its key")

        val clipId = UUID.randomUUID().toString()
        val encrypted = File(cacheDir, "$offerId-clip.blob").apply { parentFile?.mkdirs() }
        onProgress(5)
        // The same two limits the sticker beside it gets, and for the same
        // reason: this url arrived on an event somebody else signed. The hash
        // is checked, but only once the whole body is on disk, so without a
        // ceiling a friend's compromised phone could fill the rider's storage
        // before the digest got a chance to refuse it -- and without
        // [requireHttps] the bytes would come over plain http on the way.
        blossom.download(
            url = url,
            destination = encrypted,
            expectedSha256 = row.blobHash,
            requireHttps = true,
            maxBytes = MAX_CLIP_BYTES,
        ) { read, total ->
            if (total > 0) onProgress((5 + (read * 60 / total)).toInt().coerceIn(0, 65))
        }
        val clipFile = media.clipFile(clipId)
        decryptTo(encrypted, clipFile, key)
        runCatching { encrypted.delete() }
        onProgress(75)

        // The sticker, decrypted into the scrapbook beside the clip so the bag
        // has a face for it. Best effort: a clip with no sticker still counts.
        val stickerFile = media.stickerFile(clipId)
        row.imageUrl?.let { image ->
            runCatching {
                val encryptedSticker = File(cacheDir, "$offerId-sticker-in.blob")
                blossom.download(
                    url = image,
                    destination = encryptedSticker,
                    expectedSha256 = row.imageHash,
                    requireHttps = true,
                    maxBytes = MAX_STICKER_BYTES,
                )
                decryptTo(encryptedSticker, stickerFile, key)
                encryptedSticker.delete()
                // The thumbnail is the same frame; the bag reads one and the
                // clip screen the other, and neither is worth a second decode.
                stickerFile.copyTo(media.thumbFile(clipId), overwrite = true)
            }
        }
        // No sticker survived -- the offer named none, or the download or the
        // decrypt did not finish. The clip itself is here and whole, so the
        // face for it is cut from that rather than left blank: an accepted
        // clip with no sticker is a grey square in the rider's Bag.
        // The file's real length, measured, for a §42 whole train; the
        // chapters only say how far the riders go, not how long it runs.
        val range = AcceptedRange.of(row, measuredDurationMs = frames.durationOf(clipFile))
        if (!stickerFile.exists()) {
            runCatching {
                frames.writeStickerAndThumbnail(
                    video = clipFile,
                    // The middle of the rider's segment, which is what the
                    // clip row below records as its sticker frame either way
                    // -- inside the whole train, for a §42 offer.
                    frameMs = range.stickerFrameMs,
                    cropX = 0.2f,
                    cropY = 0.2f,
                    cropSize = 0.6f,
                    thumbnail = media.thumbFile(clipId),
                    sticker = stickerFile,
                )
            }
        }
        onProgress(85)

        // Belt and braces: ingest refuses an unknown sport, but a row written
        // by an older build could still name one, and a stored offer must not
        // be able to throw its way out of an accept.
        val sport = Sport.fromIdOrNull(row.sport)
            ?: error("This clip is for ${row.sport}, which this version of Skative does not know.")
        val book = catalogue.catalogue(sport)
        val modifierIds = row.modifierIds.split(",").filter { it.isNotBlank() }.sorted()
        val contextId = row.contextId.orEmpty()
        val performedAt = row.performed?.let { SessionGrouper.startOfDay(it) } ?: now()

        // Measured, not left blank (§7, §20b): the player seeds its letterbox
        // from the clip row's width and height, and an accepted offer used to
        // carry neither -- so a friend's landscape clip drew stretched down a
        // portrait screen, and sharing it on published an `imeta` with no
        // `dim` at all, because a 0x0 source is not a fallback either.
        val measured = frames.sizeOf(clipFile)

        // A received clip is its own source video: the rider never had the
        // original, and the clip row's foreign key needs something real.
        val source = SourceVideo(
            id = UUID.randomUUID().toString(),
            sha256 = FileHash.sha256(clipFile),
            capturedAt = performedAt,
            // The file's own length: the whole train for a §42 offer.
            durationMs = range.fileDurationMs,
            width = measured?.first ?: 0,
            height = measured?.second ?: 0,
            contentUri = null,
        )
        val clip = Clip(
            id = clipId,
            sourceVideoId = source.id,
            // The rider's segment of the file, which is also its own source
            // video: for a §42 offer the file is the whole train, the claim is
            // the segment, and the player opens at [Clip.fileStartMs].
            trimStartMs = range.trimStartMs,
            trimEndMs = range.trimEndMs,
            filePath = clipFile.absolutePath,
            thumbnailPath = media.thumbFile(clipId).absolutePath,
            stickerFrameMs = range.stickerFrameMs,
            stickerCropX = 0.2f,
            stickerCropY = 0.2f,
            stickerCropSize = 0.6f,
            sha256 = source.sha256,
            createdAt = now(),
            width = measured?.first,
            height = measured?.second,
            fileStartMs = range.fileStartMs,
            chapters = row.chapters,
            sourceBlobSha256 = row.blobHash.takeIf { range.fileStartMs != null },
        )

        val claimId = scrapbook.saveNewClip(
            acceptedClaimRequest(row, source, clip, sport, book, contextId, modifierIds, performedAt),
            now = now(),
        )

        // A segment-only offer's blob is the rider's clip now, and recording
        // it is what makes the claim's content hash name the file the
        // filmer's vouch was issued against. Still Private, still
        // unpublished: nothing has been shared.
        //
        // Not for a whole train (§42): it goes no further than the filmer
        // sent it, so its blob and key must never be what a share onwards
        // reuses. The clip row's `sourceBlobSha256` carries the hash instead,
        // and the vouch matches through that ([SkativeClaim.acceptsVouchHash]).
        if (range.fileStartMs == null) db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = Visibility.PRIVATE.name,
            publishedAt = null,
            eventJson = null,
            eventId = null,
            blobSha256 = row.blobHash,
            blobUrl = row.blobUrl,
            stickerUrl = row.imageUrl,
            contentKeyHex = row.contentKeyHex,
            publishedClipSha256 = clip.sha256,
        )
        db.clipOfferDao().setState(offerId, ClipOfferState.ACCEPTED.name, claimId, row.contentKeyHex)

        publisher.acceptOffer(
            offerId = offerId,
            claimId = claimId,
            filmerPubkey = row.filmerPubkey,
        )
        onProgress(100)
        return claimId
    }

    /**
     * Says no, to this device only.
     *
     * The key material goes with it: a rider who declined a clip of themselves
     * should not be left holding what opens it. The blob stays on Blossom --
     * it is the filmer's upload, under the filmer's key, and BUD-02 lets only
     * the uploader delete it -- but nothing here can read it any more.
     */
    suspend fun decline(offerId: String) {
        val row = db.clipOfferDao().byId(offerId) ?: return
        row.stickerPath?.let { runCatching { File(it).delete() } }
        db.clipOfferDao().setState(offerId, ClipOfferState.DECLINED.name, null, null)
        db.clipOfferDao().setStickerPath(offerId, null)
    }

    /** The claim coordinate an acceptance names. */
    fun claimAddress(pubkey: String, claimId: String): String =
        "${SkativeClaim.KIND}:${pubkey.lowercase()}:$claimId"

    internal companion object {
        /**
         * How big a sticker frame is allowed to be: 2 MiB.
         *
         * A sticker is one JPEG frame of a phone video, so this is generous by
         * an order of magnitude. It is here because the url is a stranger's,
         * and "download whatever is at this address" is not a thing to do
         * without a ceiling.
         */
        const val MAX_STICKER_BYTES: Long = 2L * 1024 * 1024

        /**
         * How often the inbox re-asks whether anything has run out of days.
         *
         * A minute, against a thirty-day window: far finer than the thing
         * being measured, and coarse enough that a phone in a pocket is not
         * doing anything about it.
         */
        const val LAPSE_TICK_MILLIS: Long = 60_000L

        /**
         * How big an offered clip is allowed to be: 512 MiB.
         *
         * Deliberately loose. A trimmed segment of a phone video is tens of
         * megabytes and a whole minute of 4K is well under this, so nothing a
         * filmer can honestly send gets refused -- which is the point, because
         * a ceiling that catches real clips would be a ceiling riders learn to
         * work around. What it stops is the case there is no honest version
         * of: a friend's compromised phone answering the offer's url with
         * something that fills the rider's storage before the digest, checked
         * only once the whole body is written, can refuse it.
         */
        const val MAX_CLIP_BYTES: Long = 512L * 1024 * 1024
    }

}

/**
 * Decrypts [source] into [destination], and only ever leaves a whole file
 * at that name.
 *
 * The same rule [dev.forgesworn.skative.data.RemoteClipCache] keeps: this
 * writes to `<name>.part` and takes the real name only once the decrypt
 * has finished. It used to open the final path directly, so a truncated
 * ciphertext or a key that did not fit left half a JPEG at the name the
 * scrapbook looks under -- and the sticker decrypt is inside a
 * `runCatching`, so the accept carried on and the rider's new clip wore
 * half a frame as its face for ever after. There is no digest to check
 * afterwards -- the offer's `x` names the ciphertext -- so finishing
 * before taking the name is the whole of the rule.
 */
internal suspend fun decryptTo(source: File, destination: File, keyHex: String) = withContext(Dispatchers.IO) {
    destination.parentFile?.mkdirs()
    val partial = File(destination.parentFile, destination.name + BlossomClient.PART_SUFFIX)
    var decrypted = false
    try {
        source.inputStream().use { input ->
            partial.outputStream().use { output ->
                ClipCrypto.decrypt(input, output, keyHex.hexToBytes())
            }
        }
        destination.delete()
        if (!partial.renameTo(destination)) throw IOException("could not put the decrypted file in place")
        decrypted = true
    } finally {
        if (!decrypted) partial.delete()
    }
}

/**
 * Where an accepted offer's claim sits in the file it downloaded (§42).
 *
 * A pre-§42 offer's blob is the rider's segment and nothing else: the claim is
 * the whole file. A whole-train offer (it carries chapters) keeps the whole
 * train, and the claim is the rider's segment inside it -- so the Bag counts
 * one clip of their trick, the sticker is a frame of *them*, and the player
 * opens at their part with the lead-in a tap back.
 */
internal data class AcceptedRange(
    val trimStartMs: Long,
    val trimEndMs: Long,
    /** Null for a segment-only offer, whose file is the claim. */
    val fileStartMs: Long?,
    val stickerFrameMs: Long,
    val fileDurationMs: Long,
) {
    companion object {
        fun of(row: ClipOfferEntity, measuredDurationMs: Long? = null): AcceptedRange {
            val length = (row.endMs - row.startMs).coerceAtLeast(0)
            val chapters = dev.forgesworn.skative.protocol.TrainChapters.decode(row.chapters)
            if (chapters.isEmpty()) {
                return AcceptedRange(0, length, null, length / 2, length)
            }
            val start = row.startMs.coerceAtLeast(0)
            val end = start + length
            // Measured where the file could be read. Otherwise the train runs
            // at least to its last chapter and to the rider's own part, which
            // is the best estimate there is.
            val fileLength = measuredDurationMs?.takeIf { it > 0 } ?: maxOf(end, chapters.maxOf { it.endMs })
            return AcceptedRange(start, end, start, start + length / 2, fileLength)
        }
    }
}

/**
 * The claim an accepted offer becomes.
 *
 * Pulled out of [accept] so the one decision in it that is not plumbing
 * can be tested without a Blossom server: **the outcome is the filmer's**.
 * It used to be LANDED for every offer there was, so a bail a filmer had
 * marked on the timeline became a landed claim in the rider's Bag -- and
 * counted towards in-the-bag, which is the part that matters.
 */
internal fun acceptedClaimRequest(
    row: ClipOfferEntity,
    source: SourceVideo,
    clip: Clip,
    sport: Sport,
    book: dev.forgesworn.skative.core.Catalogue,
    contextId: String,
    modifierIds: List<String>,
    performedAt: Long,
): NewClipRequest = NewClipRequest(
    source = source,
    clip = clip,
    sport = sport,
    trickId = row.trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = row.label ?: ClaimLabel.build(book, row.trickId, contextId, modifierIds),
    // The wire's word, read through the same fallback every cached remote
    // outcome uses: an offer naming an outcome this build has never heard
    // of is landed rather than a crash on Accept (§20a).
    outcome = ClaimMapping.localOutcome(ClaimOutcome.fromTag(row.outcome) ?: ClaimOutcome.LANDED),
    performedAt = performedAt,
    // The filmer's spot id, used only if this device knows that spot: a
    // stranger's id for a place is not a place.
    spotId = row.spotId,
    caption = row.caption.takeIf { it.isNotBlank() },
    filmedByPubkey = row.filmerPubkey,
    offerId = row.id,
)
