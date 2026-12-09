package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.CatalogueRepository
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.TrainChapter
import dev.forgesworn.skative.protocol.TrainChapters
import dev.forgesworn.skative.protocol.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Accepting a whole-train offer (§42): the whole clip is kept, privately, and
 * the claim is the rider's segment inside it.
 */
class WholeTrainAcceptTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val key = ClipCrypto.randomKey()
    private val trainBytes = ByteArray(5_000) { (it * 13).toByte() }
    private val segmentSticker = ByteArray(300) { 7 }
    private val chapters = listOf(
        TrainChapter(0, 4_000, "Ada", "ollie"),
        TrainChapter(4_000, 8_000, "Bo", "kickflip"),
    )

    /** Serves each url's encrypted bytes. */
    private val blossom = object : BlossomClient() {
        val served = mutableMapOf<String, ByteArray>()

        override suspend fun download(
            url: String,
            destination: File,
            expectedSha256: String?,
            requireHttps: Boolean,
            maxBytes: Long?,
            onProgress: (Long, Long) -> Unit,
        ): File {
            destination.parentFile?.mkdirs()
            destination.writeBytes(requireNotNull(served[url]) { "nothing at $url" })
            return destination
        }
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private fun offers(): OffersRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        return OffersRepository(
            db = db,
            scrapbook = ScrapbookRepository(db),
            catalogue = CatalogueRepository(context.assets),
            media = MediaStorage(context),
            blossom = blossom,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = FriendsRepository(db, identity),
                signers = loggedInSigners(identity),
                pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() }),
                blossom = blossom,
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("whole-train-accept"),
            ),
            cacheDir = context.cacheDir.resolve("whole-train-accept"),
        )
    }

    private fun offer(chapters: String?, start: Long, end: Long): ClipOfferEntity {
        val blob = ClipCrypto.encrypt(trainBytes, key)
        val sticker = ClipCrypto.encrypt(segmentSticker, key)
        blossom.served["https://blossom.example/clip"] = blob
        blossom.served["https://blossom.example/sticker"] = sticker
        return ClipOfferEntity(
            id = "offer-1",
            filmerPubkey = "f".repeat(64),
            sport = "skate",
            trickId = "kickflip",
            contextId = "flat",
            modifierIds = "",
            label = "Kickflip on Flat ground",
            performed = "2026-09-24",
            spotId = null,
            trainId = "train-1",
            startMs = start,
            endMs = end,
            blobHash = BlossomAuth.sha256(blob),
            blobUrl = "https://blossom.example/clip",
            imageUrl = "https://blossom.example/sticker",
            imageHash = null,
            contentKeyHex = key.toHex(),
            chunkSize = null,
            caption = "",
            state = ClipOfferState.PENDING.name,
            createdAt = 1_800_000_000,
            receivedAt = 1_800_000_001,
            chapters = chapters,
        )
    }

    @Test
    fun `accepting a whole train keeps the train, and the claim is the rider's segment`() = runBlocking {
        db.clipOfferDao().upsert(offer(TrainChapters.encode(chapters), 4_000, 8_000))

        val claimId = offers().accept("offer-1")

        val detail = requireNotNull(ScrapbookRepository(db).claim(claimId))
        val clip = requireNotNull(detail.clip)
        assertEquals("kickflip", detail.claim.trickId, "one clip of the rider's own trick")
        assertEquals(4_000, clip.trimStartMs)
        assertEquals(8_000, clip.trimEndMs)
        assertEquals(4_000, clip.durationMs, "the claim is the segment")
        assertEquals(4_000, clip.fileStartMs, "and the player opens at it")
        assertEquals(6_000, clip.stickerFrameMs, "the sticker frame is the middle of the rider's part")
        assertEquals(chapters, TrainChapters.decode(clip.chapters))
        assertContentEquals(trainBytes, File(clip.filePath).readBytes(), "the whole train is kept")
        assertContentEquals(segmentSticker, MediaStorage(ApplicationProvider.getApplicationContext()).stickerFile(clip.id).readBytes())
        assertEquals(8_000, db.sourceVideoDao().byId(clip.sourceVideoId)?.durationMs, "the file is the train's length")
        assertNull(db.claimPublicationDao().byId(claimId)?.blobSha256, "the train's blob is never the claim's to reuse")
        assertEquals(db.clipOfferDao().byId("offer-1")?.blobHash, clip.sourceBlobSha256, "named as its source instead")
    }

    @Test
    fun `accepting a pre-§42 offer keeps the segment as the whole claim`() = runBlocking {
        db.clipOfferDao().upsert(offer(chapters = null, start = 12_000, end = 15_000))

        val clip = requireNotNull(ScrapbookRepository(db).claim(offers().accept("offer-1"))?.clip)

        assertEquals(0, clip.trimStartMs)
        assertEquals(3_000, clip.trimEndMs)
        assertNull(clip.fileStartMs, "the file is the claim")
        assertNull(clip.chapters, "no banners")
        assertEquals(1_500, clip.stickerFrameMs)
    }

    @Test
    fun `the accepted range, decided`() {
        val whole = AcceptedRange.of(offer(TrainChapters.encode(chapters), 4_000, 8_000))
        assertEquals(AcceptedRange(4_000, 8_000, 4_000, 6_000, 8_000), whole)
        val old = AcceptedRange.of(offer(null, 12_000, 15_000))
        assertEquals(AcceptedRange(0, 3_000, null, 1_500, 3_000), old)
        val measured = AcceptedRange.of(offer(TrainChapters.encode(chapters), 4_000, 8_000), measuredDurationMs = 11_500)
        assertEquals(11_500, measured.fileDurationMs, "the file's real length, not the last chapter's end")
    }
}
