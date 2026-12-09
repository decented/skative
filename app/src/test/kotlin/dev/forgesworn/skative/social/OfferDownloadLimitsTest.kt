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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What Accept is allowed to fetch, and how much of it (§15).
 *
 * The sticker on the same row is fetched over https only and under a 2 MiB
 * ceiling, because its url arrived on an event somebody else signed. The clip
 * beside it had neither. Its hash *is* checked -- but only once the whole body
 * is on disk, so a friend's compromised phone (or a malicious friend) could
 * answer the offer's url with something that fills the rider's storage before
 * the digest gets a chance to refuse it, and serve it in the clear on the way.
 * Round 2 fixed exactly this for the sticker and left the clip.
 */
class OfferDownloadLimitsTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Records what it was asked for and refuses, which is all this needs to see. */
    private class Recorder : BlossomClient() {
        data class Ask(val url: String, val requireHttps: Boolean, val maxBytes: Long?)

        val asks = mutableListOf<Ask>()

        override suspend fun download(
            url: String,
            destination: File,
            expectedSha256: String?,
            requireHttps: Boolean,
            maxBytes: Long?,
            onProgress: (Long, Long) -> Unit,
        ): File {
            asks += Ask(url, requireHttps, maxBytes)
            throw java.io.IOException("not fetching anything in a test")
        }
    }

    private fun offers(blossom: BlossomClient): OffersRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val friends = FriendsRepository(db, identity)
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        return OffersRepository(
            db = db,
            scrapbook = ScrapbookRepository(db),
            catalogue = CatalogueRepository(context.assets),
            media = MediaStorage(context),
            blossom = blossom,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = friends,
                signers = signers,
                pool = pool,
                blossom = blossom,
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("offer-limits-test"),
            ),
            cacheDir = context.cacheDir.resolve("offer-limits-test"),
        )
    }

    private suspend fun seedOffer() {
        db.clipOfferDao().upsert(
            ClipOfferEntity(
                id = "offer-1",
                filmerPubkey = "f".repeat(64),
                sport = "skate",
                trickId = "kickflip",
                contextId = "flat",
                modifierIds = "",
                label = "Kickflip on Flat ground",
                performed = "2026-09-07",
                spotId = null,
                trainId = "train-1",
                startMs = 0,
                endMs = 3_000,
                blobHash = "a".repeat(64),
                blobUrl = "http://not-even-https.example/blob",
                imageUrl = null,
                contentKeyHex = "b".repeat(64),
                chunkSize = null,
                caption = "",
                outcome = "landed",
                state = ClipOfferState.PENDING.name,
                createdAt = 1_800_000_000,
                receivedAt = 1_800_000_001,
            ),
        )
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `accepting a clip fetches over https and under a ceiling`() = runTest {
        seedOffer()
        val recorder = Recorder()

        runCatching { offers(recorder).accept("offer-1") }

        val ask = recorder.asks.single()
        assertTrue(ask.requireHttps, "the url is a stranger's, so it does not get fetched in the clear")
        assertEquals(OffersRepository.MAX_CLIP_BYTES, ask.maxBytes, "and not without a ceiling")
    }

    /** Loose enough that nothing a filmer can honestly send is refused. */
    @Test
    fun `the ceiling is generous rather than tight`() {
        assertTrue(
            OffersRepository.MAX_CLIP_BYTES >= 256L * 1024 * 1024,
            "a trimmed clip is tens of megabytes; a cap riders hit is a cap they work around",
        )
    }
}
