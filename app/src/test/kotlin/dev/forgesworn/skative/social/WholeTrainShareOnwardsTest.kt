package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.CatalogueRepository
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlobDescriptor
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.OfferAccepted
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.TrainChapter
import dev.forgesworn.skative.protocol.TrainChapters
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.VouchMethod
import dev.forgesworn.skative.protocol.hexToBytes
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
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * "The whole train goes no further than the filmer sent it" (§42).
 *
 * Bo accepts Ada's whole-train offer, then shares his claim Friends and then
 * Public. Each time what goes up is a cut of his own four seconds, never the
 * train's blob or its key; the claim names the train only by hash, as its
 * `source`; and Ada's vouch, bound to the claim as Bo accepted it, still
 * stands on what he published -- but on nobody else's claim.
 */
class WholeTrainShareOnwardsTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })

    private val adaSigners = loggedInSigners()
    private val boIdentity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
    private val boSigners = loggedInSigners(boIdentity)
    private val cassSigners = loggedInSigners()
    private val ada get() = adaSigners.requirePubkey().lowercase()
    private val bo get() = boSigners.requirePubkey().lowercase()
    private val cass get() = cassSigners.requirePubkey().lowercase()

    private val trainKey = ClipCrypto.randomKey()
    private val trainBytes = ByteArray(5_000) { (it * 13).toByte() }
    private val trainBlob = ClipCrypto.encrypt(trainBytes, trainKey)
    private val trainHash = BlossomAuth.sha256(trainBlob)
    private val cutBytes = ByteArray(700) { 42 }

    /** Every cut Bo's phone was asked for, as (start, end). */
    private val cuts = mutableListOf<Pair<Long, Long>>()

    private val blossom = object : BlossomClient() {
        val served = mutableMapOf("https://blossom.example/train" to trainBlob)
        val uploads = mutableListOf<ByteArray>()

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

        override suspend fun upload(file: File, mimeType: String, signer: Signer, server: String, reason: String, onProgress: (sent: Long, total: Long) -> Unit): BlobDescriptor {
            val bytes = file.readBytes()
            val hash = BlossomAuth.sha256(bytes)
            uploads += bytes
            return BlobDescriptor(url = "https://blossom.example/$hash", sha256 = hash, size = bytes.size.toLong(), type = mimeType)
        }

        // Friends -> Public now drops the old ciphertext; nothing here needs a real server for it.
        override suspend fun delete(sha256: String, server: String, signer: Signer, reason: String) = Unit
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private fun publisher(): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, boIdentity),
            signers = boSigners,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("share-onwards"),
            cutRange = { _, start, end, output ->
                cuts += start to end
                output.parentFile?.mkdirs()
                output.writeBytes(cutBytes)
                output
            },
        )
    }

    private fun offers(publisher: Publisher): OffersRepository {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return OffersRepository(
            db = db,
            scrapbook = ScrapbookRepository(db),
            catalogue = CatalogueRepository(context.assets),
            media = MediaStorage(context),
            blossom = blossom,
            publisher = publisher,
            cacheDir = context.cacheDir.resolve("share-onwards"),
        )
    }

    private suspend fun drain(publisher: Publisher) {
        OutboxProcessor(
            RoomOutboxStore(db),
            activePubkey = { boSigners.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }.runPending()
    }

    private suspend fun seed() {
        listOf(ada to "Ada", cass to "Cass").forEach { (key, name) ->
            db.friendDao().upsert(FriendEntity(pubkey = key, name = name, nip05 = null, addedAt = 1, source = "QR", sharedSecret = null))
        }
        db.clipOfferDao().upsert(
            ClipOfferEntity(
                id = "offer-1",
                filmerPubkey = ada,
                sport = "skate",
                trickId = "kickflip",
                contextId = "flat",
                modifierIds = "",
                label = "Kickflip on Flat ground",
                performed = "2026-09-24",
                spotId = null,
                trainId = "train-1",
                startMs = 4_000,
                endMs = 8_000,
                blobHash = trainHash,
                blobUrl = "https://blossom.example/train",
                imageUrl = null,
                imageHash = null,
                contentKeyHex = trainKey.toHex(),
                chunkSize = null,
                caption = "",
                state = ClipOfferState.PENDING.name,
                createdAt = 1_800_000_000,
                receivedAt = 1_800_000_001,
                chapters = TrainChapters.encode(
                    listOf(TrainChapter(0, 4_000, "Ada", "ollie"), TrainChapter(4_000, 8_000, "Bo", "kickflip")),
                ),
            ),
        )
    }

    private fun assertNeverTheTrain() {
        assertTrue(blossom.uploads.none { it.contentEquals(trainBlob) }, "the train's blob never went up again")
        assertTrue(blossom.uploads.none { it.contentEquals(trainBytes) }, "nor the train in the clear")
        assertTrue(cuts.all { it == 4_000L to 8_000L }, "every cut is exactly Bo's own segment: $cuts")
    }

    @Test
    fun `sharing onwards sends a cut with the train as source, and the vouch stands`() = runBlocking {
        seed()
        val publisher = publisher()
        pool.awaitReady()
        val claimId = offers(publisher).accept("offer-1")
        drain(publisher)

        // What Bo told Ada he accepted: the claim as offered, the train its clip.
        val acceptance = relay.events()
            .filter { it.kind == SkativeKinds.GIFT_WRAP }
            .mapNotNull { Nip59.unwrapOrNull(it, adaSigners.requireSigner())?.first }
            .mapNotNull { OfferAccepted.parse(it) }
            .single()
        assertTrue(db.claimPublicationDao().byId(claimId)?.contentKeyHex == null, "the train's key is not the claim's")

        // Friends.
        publisher.share(claimId, Visibility.FRIENDS)
        drain(publisher)
        assertEquals(1, cuts.size, "one cut, for the Friends upload")
        val friendsRumor = relay.events()
            .filter { it.kind == SkativeKinds.GIFT_WRAP }
            .mapNotNull { Nip59.unwrapOrNull(it, cassSigners.requireSigner())?.first }
            .single { it.kind == SkativeClaim.KIND }
        val friendsClaim = requireNotNull(SkativeClaim.parse(friendsRumor))
        assertEquals(trainHash, friendsClaim.source, "the train, by hash only")
        assertNotEquals(trainHash, friendsClaim.clipHash)
        assertFalse(friendsRumor.content.contains(trainKey.toHex()), "never the train's key")
        val friendsKey = ClipCrypto.ClipKey.parse(friendsRumor.content)
        val friendsBlob = blossom.uploads.single { BlossomAuth.sha256(it) == friendsClaim.clipHash }
        assertContentEquals(cutBytes, ClipCrypto.decrypt(friendsBlob, friendsKey!!.keyHex.hexToBytes()), "the cut, and only it")

        // Public.
        publisher.share(claimId, Visibility.PUBLIC)
        drain(publisher)
        assertEquals(2, cuts.size, "a fresh cut for the Public upload")
        val publicEvent = relay.events().single { it.kind == SkativeClaim.KIND }
        val publicClaim = requireNotNull(SkativeClaim.parse(publicEvent))
        assertEquals(trainHash, publicClaim.source)
        assertContentEquals(cutBytes, blossom.uploads.single { BlossomAuth.sha256(it) == publicClaim.clipHash })
        assertNeverTheTrain()

        // Ada's vouch, bound to what Bo accepted, stands on both.
        val vouch = Vouch(
            claimAddress = acceptance.claimAddress,
            claimantPubkey = bo,
            claimContentHash = acceptance.claimContentHash,
            method = VouchMethod.WATCHED_VIDEO,
        )
        assertEquals(friendsClaim.address(bo), acceptance.claimAddress)
        assertTrue(vouch.standsFor(friendsClaim, bo), "the filmer's vouch stands on the Friends claim")
        assertTrue(vouch.standsFor(publicClaim, bo), "and on the Public one")
        assertFalse(
            acceptance.claimContentHash.equals(publicClaim.contentHash(), ignoreCase = true),
            "only through the declared source, not by accident",
        )

        // The same hash on another claim's address counts for nothing.
        val elsewhere = publicClaim.copy(id = "another-claim")
        assertFalse(vouch.copy(claimAddress = elsewhere.address(bo)).standsFor(publicClaim, bo))
        assertFalse(vouch.standsFor(elsewhere, bo), "a vouch bound to Bo's claim is not lent to another")
    }
}
