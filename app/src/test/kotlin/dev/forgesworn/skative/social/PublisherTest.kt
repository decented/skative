package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a publish and an unpublish are allowed to write down, and when.
 *
 * The two findings behind this file are the same finding twice. A claim's row
 * is the *only* record of what this device put on the network -- the 30580's
 * id, the NIP-71 video's id, the blob and the key that opens it -- and every
 * one of those is needed to take it down again. So nothing may blank them
 * except a withdrawal a relay actually accepted, and a publish that narrows
 * the audience has to queue that withdrawal before it replaces the row.
 */
class PublisherTest : RoomTest() {

    private val claimId = "claim-1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * A pool whose one relay never connects, so every publish comes back
     * [dev.forgesworn.skative.protocol.PublishResult.TimedOut] -- which is what
     * a phone with no signal looks like from here.
     */
    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf("wss://nowhere.example"),
        transportFactory = { DeadTransport() },
    )

    private val signers = loggedInSigners()

    private fun publisher(
        blossom: BlossomClient = BlossomClient(),
        publicSharing: Boolean = true,
        relayPool: RelayPool = pool,
        now: () -> Long = System::currentTimeMillis,
        publicPolicy: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(publicSharing),
        signerProvider: SignerProvider = signers,
        stageKnown: suspend () -> Boolean = { true },
    ): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signerProvider,
            pool = relayPool,
            now = now,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("publisher-test"),
            publicSharing = publicPolicy,
            reporterStageKnown = stageKnown,
        )
    }

    /**
     * A Blossom that takes whatever it is handed and runs [duringUpload] in
     * the middle of doing it.
     *
     * The rider tapping Private on a 40 MB clip happens *during* the upload,
     * and no test against a socket can put it there. This can.
     */
    private class SlowBlossom(private val duringUpload: suspend () -> Unit) : BlossomClient() {
        var failDeletes = false

        /** Answer every delete 403, as a server does to a key that did not upload the blob. */
        var refuseDeletes = false

        /** The host the server answers urls on, where that is not where it takes uploads (a CDN). */
        var answerHost: String? = null
        val uploaded = mutableListOf<String>()
        val deleted = mutableListOf<Pair<String, String>>()

        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: dev.forgesworn.skative.protocol.Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): dev.forgesworn.skative.net.BlobDescriptor {
            duringUpload()
            val hash = file.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
            uploaded += hash
            return dev.forgesworn.skative.net.BlobDescriptor(
                url = "${answerHost ?: server}/$hash",
                sha256 = hash,
                size = file.length(),
                type = mimeType,
            )
        }

        override suspend fun delete(
            sha256: String,
            server: String,
            signer: dev.forgesworn.skative.protocol.Signer,
            reason: String,
        ) {
            deleted += sha256 to server
            if (refuseDeletes) throw dev.forgesworn.skative.net.BlossomDeleteRefused(403, server, "not yours")
            if (failDeletes) throw java.io.IOException("Blossom unavailable")
        }
    }

    private fun claim(): Claim = Claim(
        id = claimId,
        sport = Sport.fromId("skate"),
        trickId = "ollie",
        contextId = "flat",
        modifierIds = emptyList(),
        label = "Ollie",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000,
        claimedAt = 1_700_000_001,
        publishedAt = 1_700_000_500,
        visibility = Visibility.PUBLIC,
        outcome = Outcome.LANDED,
        caption = "first go",
    )

    /** A claim as a successful Public publish leaves it: two events and two blobs. */
    private suspend fun publishedPublic() {
        db.claimDao().upsert(claim().toEntity())
        db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            eventJson = """{"id":"${"a".repeat(64)}"}""",
            eventId = "a".repeat(64),
            blobSha256 = "b".repeat(64),
            blobUrl = "https://blossom.example/${"b".repeat(64)}.mp4",
            stickerUrl = "https://blossom.example/${"c".repeat(64)}.jpg",
            contentKeyHex = null,
            publishedClipSha256 = "d".repeat(64),
            videoEventId = "e".repeat(64),
            videoKind = 22,
        )
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `a deletion request no relay took leaves the handles it would need to try again`() = runTest {
        publishedPublic()
        val publisher = publisher()
        val jobId = publisher.share(claimId, Visibility.PRIVATE)!!
        val job = db.outboxDao().byId(jobId)!!.toJob()

        val outcome = runCatching { publisher.run(job) {} }

        assertTrue(outcome.isFailure, "a NIP-09 that reached nobody has deleted nothing")
        val publication = db.claimPublicationDao().byId(claimId)!!
        assertEquals("a".repeat(64), publication.nostrEventId, "the 30580 the retry has to name")
        assertEquals("e".repeat(64), publication.videoEventId, "the video the rest of Nostr can still see")
        assertEquals("b".repeat(64), publication.blobSha256, "the blob the retry has to ask Blossom to drop")
    }

    /**
     * The retry has to be able to happen at all, which means the job must not
     * complete. [OutboxProcessor] is what turns the exception above into a
     * PENDING row; this checks the two ends meet.
     */
    @Test
    fun `the failed deletion goes back in the queue rather than completing`() = runTest {
        publishedPublic()
        val publisher = publisher()
        publisher.share(claimId, Visibility.PRIVATE)

        val store = RoomOutboxStore(db)
        OutboxProcessor(store, activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress -> publisher.run(job, progress) }.runPending()

        val job = store.runnable(signers.requirePubkey()).single()
        assertEquals(OutboxState.PENDING, job.state)
        assertEquals(1, job.attempts)
    }

    @Test
    fun `moving a claim off Public queues the withdrawal before the new publish`() = runTest {
        publishedPublic()
        val publisher = publisher()

        publisher.share(claimId, Visibility.FRIENDS)

        val queued = db.outboxDao().runnable().map { it.toJob() }
        assertEquals(
            listOf(OutboxJobType.UNPUBLISH_CLAIM, OutboxJobType.PUBLISH_CLAIM),
            queued.map { it.type },
            "the wider audience loses what it was given before the narrower one is served",
        )
        // Everything the withdrawal needs is captured now, because by the time
        // it runs the Friends publish may have rewritten the row.
        val payload = queued.first().payload
        assertTrue(payload.contains("a".repeat(64)), "the 30580")
        assertTrue(payload.contains("e".repeat(64)), "the NIP-71 video")
        assertTrue(payload.contains("b".repeat(64)), "the clip blob, uploaded in the clear")
        assertTrue(payload.contains("c".repeat(64)), "the sticker blob, likewise")
    }

    @Test
    fun `going Public again is a re-publish, not a withdrawal`() = runTest {
        publishedPublic()
        val publisher = publisher()

        publisher.share(claimId, Visibility.PUBLIC)

        assertEquals(
            listOf(OutboxJobType.PUBLISH_CLAIM),
            db.outboxDao().runnable().map { it.toJob().type },
        )
    }

    // ---- a tap during the upload (§4, §9) --------------------------------

    /** An unpublished claim with a real clip file, ready to be shared. */
    private suspend fun unpublishedWithClip(): File {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val clipFile = File(context.cacheDir, "publisher-test-clip.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2048) { it.toByte() })
        }
        db.sourceVideoDao().upsert(
            dev.forgesworn.skative.data.db.SourceVideoEntity(
                id = "source-1",
                sha256 = "a".repeat(64),
                capturedAt = 1_700_000_000,
                durationMs = 12_000,
                width = 1080,
                height = 1920,
                deviceMake = null,
                deviceModel = null,
                contentUri = "content://media/external/video/media/1",
                origin = "IMPORTED",
            ),
        )
        db.clipDao().upsert(
            dev.forgesworn.skative.data.db.ClipEntity(
                id = "clip-1",
                sourceVideoId = "source-1",
                trimStartMs = 0,
                trimEndMs = 4_000,
                filePath = clipFile.absolutePath,
                thumbnailPath = clipFile.absolutePath,
                stickerFrameMs = 0,
                stickerCropX = 0f,
                stickerCropY = 0f,
                stickerCropSize = 1f,
                sha256 = "b".repeat(64),
                createdAt = 1,
            ),
        )
        db.claimDao().upsert(claim().copy(visibility = Visibility.PRIVATE, publishedAt = null).toEntity())
        return clipFile
    }

    /**
     * The whole point of the gate, and the case it used to miss.
     *
     * The tier was read once, before the upload, and a 40 MB clip is minutes.
     * A rider who tapped Private in the middle of one had the clear blob and
     * the kind 30580 go out anyway, and `recordPublication` then wrote PUBLIC
     * back over their choice.
     */
    @Test
    fun `a Private tap during the upload publishes nothing and takes the blob back down`() = runTest {
        unpublishedWithClip()
        val flip = SlowBlossom { db.claimPublicationDao().setVisibility(claimId, Visibility.PRIVATE.name) }
        val publisher = publisher(flip)
        publisher.share(claimId, Visibility.PUBLIC)
        // The tap lands mid-upload, so the queued job is the one that has to
        // notice: it is running by then and nothing supersedes a running job.
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        val outcome = runCatching { publisher.run(job) {} }

        // The pool here is a relay that never connects, so a publish that went
        // ahead would fail the job. A no-op is the only way this succeeds.
        assertTrue(outcome.isSuccess, "an abandoned publish is a no-op, not an error the rider must retry")
        assertNull(db.claimPublicationDao().byId(claimId)?.nostrEventId, "nothing was signed")
        assertEquals(
            flip.uploaded.toSet(),
            flip.deleted.map { it.first }.toSet(),
            "every blob that went up in the clear comes back down",
        )
        assertEquals(
            Visibility.PRIVATE.name,
            db.claimPublicationDao().byId(claimId)?.visibility,
            "the rider's tap is not overwritten by the publish it interrupted",
        )
    }

    /** The same tap, but the rider deleted the claim outright. */
    @Test
    fun `a delete during the upload publishes nothing and takes the blob back down`() = runTest {
        unpublishedWithClip()
        val flip = SlowBlossom { ScrapbookRepository(db).deleteClaim(claimId) }
        val publisher = publisher(flip)
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        val outcome = runCatching { publisher.run(job) {} }

        assertTrue(outcome.isSuccess, "a deleted claim publishes nothing, and that is not a failure")
        assertNull(db.claimDao().byId(claimId), "the claim really is gone")
        assertEquals(flip.uploaded.toSet(), flip.deleted.map { it.first }.toSet())
    }

    @Test
    fun `a republish abandoned when the gate closes leaves the blob the live claim names`() = runTest {
        val clipFile = unpublishedWithClip()
        val hash = clipFile.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
        // Already Public and live on that very blob: an unchanged clip
        // re-uploads the same hash.
        db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            eventJson = """{"id":"${"a".repeat(64)}"}""",
            eventId = "a".repeat(64),
            blobSha256 = hash,
            blobUrl = "https://blossom.example/$hash",
            stickerUrl = null,
            contentKeyHex = null,
            publishedClipSha256 = hash,
            videoEventId = null,
            videoKind = null,
        )
        val gate = kotlinx.coroutines.flow.MutableStateFlow(true)
        val blossom = SlowBlossom { gate.value = false }
        val publisher = publisher(blossom, publicPolicy = gate)
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        publisher.run(job) {}

        assertTrue(hash !in blossom.deleted.map { it.first }, "the live claim still points at it")
    }

    /**
     * The sliver [PublishGate.shouldPublish] cannot reach: a job that signed
     * and sent a second before the tap. The row names no event when the rider
     * taps, so nothing used to be queued at all -- and if the publish did land,
     * there was then no way to ask a relay to drop it.
     */
    @Test
    fun `tapping Private while a publish is running still queues the withdrawal`() = runTest {
        unpublishedWithClip()
        val publisher = publisher()
        publisher.share(claimId, Visibility.PUBLIC)
        val queued = db.outboxDao().runnable().single { it.toJob().type == OutboxJobType.PUBLISH_CLAIM }
        db.outboxDao().upsert(queued.copy(state = OutboxState.RUNNING.name))

        publisher.share(claimId, Visibility.PRIVATE)

        assertTrue(
            db.outboxDao().runnable().any { it.toJob().type == OutboxJobType.UNPUBLISH_CLAIM },
            "a publish that may already have gone out has to be withdrawable",
        )
    }

    @Test
    fun `deleting while a publish is running still queues the withdrawal`() = runTest {
        unpublishedWithClip()
        val publisher = publisher()
        publisher.share(claimId, Visibility.PUBLIC)
        val queued = db.outboxDao().runnable().single { it.toJob().type == OutboxJobType.PUBLISH_CLAIM }
        db.outboxDao().upsert(queued.copy(state = OutboxState.RUNNING.name))

        val jobId = publisher.deleteClaim(claimId)

        assertTrue(jobId != null, "the claim's address is the only handle left once the row is gone")
    }

    /**
     * A vouch for a claim this device holds as anything but Public is wrapped
     * (§4), and the publisher decides it rather than the screen.
     */
    @Test
    fun `a vouch for a claim stored as private is queued gift-wrapped`() = runTest {
        val author = "9".repeat(64)
        val address = "30580:$author:their-claim"
        db.remoteClaimDao().upsert(
            dev.forgesworn.skative.data.db.RemoteClaimEntity(
                address = address,
                authorPubkey = author,
                claimId = "their-claim",
                eventId = null,
                eventJson = "{}",
                sport = "skate",
                trickId = "ollie",
                contextId = "flat",
                modifierIds = "",
                label = "Ollie",
                performed = null,
                caption = "",
                // What SkativeClaim.parse gives a claim whose `visibility` tag
                // is absent or a value this build does not know.
                visibility = "private",
                clipHash = null,
                clipUrl = null,
                imageUrl = null,
                contentHash = "1".repeat(64),
                contentKeyHex = null,
                chunkSize = null,
                createdAt = 1,
                receivedAt = 1,
            ),
        )

        val jobId = publisher().vouch(
            claimAddress = address,
            claimantPubkey = author,
            claimContentHash = "1".repeat(64),
            method = dev.forgesworn.skative.protocol.VouchMethod.WATCHED_VIDEO,
            clean = false,
        )

        assertTrue(
            db.outboxDao().byId(jobId)!!.payload.contains("\"wrapped\":true"),
            "a public kind 31000 would announce the existence of a non-public clip",
        )
    }

    /**
     * The filmer's own confirmation carries §15's `role` tag (§3).
     *
     * Queued through the same [Publisher.vouch] a train's automatic vouch
     * goes through, so the tag set is [FilmerVouch]'s and not a second shape:
     * what this checks is that the job the dialog queues says `filmer` at all,
     * because nothing downstream can put it back.
     */
    @Test
    fun `the filmer's confirmation is queued with role filmer`() = runTest {
        val author = "9".repeat(64)
        val address = "30580:$author:their-claim"
        db.remoteClaimDao().upsert(
            dev.forgesworn.skative.data.db.RemoteClaimEntity(
                address = address,
                authorPubkey = author,
                claimId = "their-claim",
                eventId = null,
                eventJson = "{}",
                sport = "skate",
                trickId = "ollie",
                contextId = "flat",
                modifierIds = "",
                label = "Ollie",
                performed = null,
                caption = "",
                visibility = "friends",
                clipHash = null,
                clipUrl = null,
                imageUrl = null,
                contentHash = "1".repeat(64),
                contentKeyHex = null,
                chunkSize = null,
                filmerPubkey = signers.requireSigner().pubkeyHex,
                createdAt = 1,
                receivedAt = 1,
            ),
        )

        val jobId = publisher().vouch(
            claimAddress = address,
            claimantPubkey = author,
            claimContentHash = "1".repeat(64),
            method = dev.forgesworn.skative.protocol.VouchMethod.WITNESSED_IN_PERSON,
            clean = false,
            role = dev.forgesworn.skative.protocol.FilmerVouch.FILMER,
        )

        val payload = db.outboxDao().byId(jobId)!!.payload
        assertTrue(payload.contains("\"role\":\"filmer\""), payload)
        assertTrue(payload.contains("\"method\":\"witnessed-in-person\""), payload)
        // A Friends claim's vouch is never in the clear (§4), filmer or not.
        assertTrue(payload.contains("\"wrapped\":true"), payload)
    }

    /**
     * A picture the relays would not take must still be recoverable.
     *
     * The cache copy was deleted between the upload and the republish that
     * names it. If the relays were unreachable at that last step the job threw
     * -- and every retry then died at "that picture is no longer on the
     * device", four more times, and then FAILED. The blob was on Blossom and
     * the url on the row, and the event on the relays never got its picture.
     */
    @Test
    fun `an image job whose publish fails is retried without re-uploading`() = runTest {
        val address = "31922:${"7".repeat(64)}:unit23"
        db.eventDao().upsert(
            dev.forgesworn.skative.data.db.EventEntity(
                address = address,
                eventId = null,
                eventJson = "{}",
                authorPubkey = signers.requireSigner().pubkeyHex,
                identifier = "unit23",
                kind = 31922,
                title = "Women & girls session",
                startText = "2026-09-13",
                startsAt = 1_789_000_000,
                createdAt = 1_788_000_000,
                receivedAt = 1_788_000_000,
            ),
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val picture = File(context.cacheDir, "event-picture.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(900) { (it * 5).toByte() })
        }
        val recorder = SlowBlossom { }
        val publisher = publisher(recorder)
        val jobId = publisher.uploadEventImage(address, picture.absolutePath)
        val job = db.outboxDao().byId(jobId)!!.toJob()

        // The pool's one relay never connects, so publishCalendarEvent throws
        // -- which is exactly the case the finding is about.
        assertTrue(runCatching { publisher.run(job) {} }.isFailure)
        assertTrue(picture.exists(), "the file the retry needs is still there")

        val second = runCatching { publisher.run(job) {} }

        assertTrue(second.isFailure, "the relays are still down, so it still fails -- honestly")
        assertEquals(1, recorder.uploaded.size, "and the retry did not pay to upload the picture again")
        assertTrue(
            db.eventDao().byAddress(address)?.image.orEmpty().endsWith(recorder.uploaded.single()),
            "the row still names the blob that is actually on Blossom",
        )
    }

    /**
     * The picture's republish must replace the publish just before it.
     *
     * Both go out at the row's `created_at`, so on the relays they tie and
     * the lower id wins -- which may be the copy with no picture. It has to
     * be strictly newer, and the picture the job just wrote has to survive
     * the bump.
     */
    @Test
    fun `an image job republishes strictly newer than the row it found, keeping the picture`() = runTest {
        val address = "31922:${"7".repeat(64)}:unit24"
        val stored = 4_000_000_000L // well ahead of any clock, so only the +1 can explain a change
        db.eventDao().upsert(
            dev.forgesworn.skative.data.db.EventEntity(
                address = address,
                eventId = null,
                eventJson = "{}",
                authorPubkey = signers.requireSigner().pubkeyHex,
                identifier = "unit24",
                kind = 31922,
                title = "Jam",
                startText = "2026-09-13",
                startsAt = 1_789_000_000,
                createdAt = stored,
                receivedAt = stored,
            ),
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val picture = File(context.cacheDir, "event-picture-2.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(700) { (it * 3).toByte() })
        }
        val recorder = SlowBlossom { }
        val publisher = publisher(recorder)
        val job = db.outboxDao().byId(publisher.uploadEventImage(address, picture.absolutePath))!!.toJob()

        // The relay never connects, so the publish throws -- after the bump.
        assertTrue(runCatching { publisher.run(job) {} }.isFailure)

        val row = db.eventDao().byAddress(address)!!
        assertEquals(stored + 1, row.createdAt)
        assertTrue(row.image.orEmpty().endsWith(recorder.uploaded.single()), "the picture was not overwritten")
    }

    // ---- a guardian-managed identity (§4) --------------------------------

    /**
     * §4: "The app treats any Signet-derived identity as private-by-default
     * with Public disabled until the guardian enables it in Signet."
     *
     * Written down in the decisions and never built: a dependant's share sheet
     * offered Public like anybody else's and the publisher took it, so a
     * child's face at a named park on a date went up in the clear, at the one
     * tier that cannot be taken back.
     */
    @Test
    fun `a managed identity's Public share leaves the claim where it is and queues nothing`() = runTest {
        unpublishedWithClip()
        db.claimPublicationDao().setVisibility(claimId, Visibility.FRIENDS.name)
        val publisher = publisher(publicSharing = false)

        val outcome = runCatching { publisher.share(claimId, Visibility.PUBLIC) }

        assertTrue(outcome.isFailure, "the rider is told, rather than tapping into silence")
        assertTrue(
            outcome.exceptionOrNull()?.message.orEmpty().contains("guardian"),
            "and told who can change it: ${outcome.exceptionOrNull()?.message}",
        )
        assertEquals(
            Visibility.FRIENDS.name,
            db.claimPublicationDao().byId(claimId)?.visibility,
            "the claim stays at the tier it is at",
        )
        assertEquals(emptyList(), db.outboxDao().runnable(), "and nothing at all is queued")
    }

    /** Private and Friends are untouched: a dependant keeps their own bag. */
    @Test
    fun `a managed identity may still share with friends`() = runTest {
        unpublishedWithClip()

        assertTrue(publisher(publicSharing = false).share(claimId, Visibility.FRIENDS) != null)
        assertEquals(Visibility.FRIENDS.name, db.claimPublicationDao().byId(claimId)?.visibility)
    }

    /** A train is several people's riding, so the same rule holds harder. */
    @Test
    fun `a managed identity cannot publish a train Public either`() = runTest {
        val outcome = runCatching { publisher(publicSharing = false).publishTrain("train-1", Visibility.PUBLIC) }

        assertTrue(outcome.isFailure)
        assertEquals(emptyList(), db.outboxDao().runnable())
    }

    /** Nothing running, nothing published: there is genuinely nothing to say. */
    @Test
    fun `tapping Private on a claim that never went out queues nothing`() = runTest {
        unpublishedWithClip()

        assertEquals(null, publisher().share(claimId, Visibility.PRIVATE))
    }

    /**
     * A re-cut sticker on a Friends claim has to reach the friends (§20b).
     *
     * `ClipViewModel.saveSticker` clears the row's `stickerUrl` and re-queues
     * the publish, precisely so the frame the rider replaced does not go out
     * again. The reuse gate then rightly keeps the clip blob -- a fresh nonce
     * would orphan every vouch -- but with no url left to hand back it
     * republished with *no* picture at all, which is not what the re-cut asked
     * for either. The new sticker goes up, encrypted under the key the friends
     * already hold.
     */
    @Test
    fun `a re-cut sticker is uploaded on the republish while the clip blob is reused`() = runTest {
        val clipFile = unpublishedWithClip()
        val context = ApplicationProvider.getApplicationContext<Application>()
        MediaStorage(context).stickerFile("clip-1").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(600) { (it * 7).toByte() })
        }
        db.friendDao().upsert(
            dev.forgesworn.skative.data.db.FriendEntity(
                pubkey = dev.forgesworn.skative.protocol.KeyGen.randomSigner().pubkeyHex,
                name = "Ada",
                nip05 = null,
                addedAt = 1,
                source = "QR",
                sharedSecret = null,
            ),
        )
        // The claim as a successful Friends publish leaves it, then with the
        // sticker url cleared as a re-cut does.
        val clipBlobHash = clipFile.inputStream().use {
            dev.forgesworn.skative.protocol.BlossomAuth.sha256(it)
        }
        db.claimPublicationDao().setVisibility(claimId, Visibility.FRIENDS.name)
        db.claimPublicationDao().setBlob(
            id = claimId,
            blobSha256 = clipBlobHash,
            blobUrl = "https://blossom.example/$clipBlobHash",
            stickerUrl = null,
            contentKeyHex = "ab".repeat(32),
            publishedClipSha256 = "b".repeat(64),
        )
        val recorder = SlowBlossom { }
        val publisher = publisher(recorder)
        publisher.share(claimId, Visibility.FRIENDS)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        // Delivery fails -- the pool's one relay never connects -- and that is
        // beside the point: the uploads and the row happen before a wrap goes
        // anywhere, deliberately, so a failed attempt does not pay twice.
        runCatching { publisher.run(job) {} }

        assertEquals(1, recorder.uploaded.size, "only the sticker went up; the clip blob stands")
        val published = db.claimPublicationDao().byId(claimId)!!
        assertEquals(clipBlobHash, published.blobSha256, "the blob every vouch is bound to is untouched")
        assertEquals("ab".repeat(32), published.contentKeyHex, "and so is the key the friends already hold")
        assertTrue(
            published.stickerUrl.orEmpty().endsWith(recorder.uploaded.single()),
            "the row names the frame the rider actually chose",
        )
    }

    // ---- what a Public attempt records before it can be seen (review P2-1) --

    /** A Blossom whose sticker upload fails after the clip has gone up in the clear. */
    private class StickerFails : BlossomClient() {
        val uploaded = mutableListOf<String>()
        val deleted = mutableListOf<String>()

        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: dev.forgesworn.skative.protocol.Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): dev.forgesworn.skative.net.BlobDescriptor {
            if (mimeType == "image/jpeg") throw java.io.IOException("the sticker upload dropped")
            val hash = file.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
            uploaded += hash
            return dev.forgesworn.skative.net.BlobDescriptor("$server/$hash", hash, file.length(), mimeType)
        }

        override suspend fun delete(
            sha256: String,
            server: String,
            signer: dev.forgesworn.skative.protocol.Signer,
            reason: String,
        ) {
            deleted += sha256
        }
    }

    private fun withSticker() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        MediaStorage(context).stickerFile("clip-1").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512) { (it + 1).toByte() })
        }
    }

    private suspend fun publicAttemptThatDiedAfterTheUpload(): Pair<StickerFails, Publisher> {
        unpublishedWithClip()
        withSticker()
        val blossom = StickerFails()
        val publisher = publisher(blossom)
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }
        assertTrue(runCatching { publisher.run(job) {} }.isFailure)
        return blossom to publisher
    }

    @Test
    fun `a clear blob that went up is on the row before anything is signed`() = runTest {
        val (blossom, _) = publicAttemptThatDiedAfterTheUpload()

        val row = db.claimPublicationDao().byId(claimId)!!
        assertEquals(blossom.uploaded.single(), row.blobSha256, "the row names the plaintext clip that is on Blossom")
        assertTrue(row.blobUrl != null)
        assertNull(row.contentKeyHex, "a clear blob must never carry a key, or it could be reused as a Friends ciphertext")
        assertNull(row.publishedAt, "and it is not a published claim")
    }

    @Test
    fun `cancelling after an upload that nothing names queues the blob's removal`() = runTest {
        val (blossom, publisher) = publicAttemptThatDiedAfterTheUpload()
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        assertTrue(publisher.cancelQueuedPublish(job.id), "a retrying attempt can still be cancelled")

        assertNull(db.outboxDao().byId(job.id))
        assertEquals(Visibility.PRIVATE.name, db.claimPublicationDao().byId(claimId)!!.visibility)
        val withdrawal = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.UNPUBLISH_CLAIM }
        assertTrue(withdrawal.payload.contains(blossom.uploaded.single()), "the withdrawal names the blob: ${withdrawal.payload}")
    }

    @Test
    fun `a signed event no relay acknowledged is on the row before it is sent`() = runTest {
        unpublishedWithClip()
        val publisher = publisher(SlowBlossom { })
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        assertTrue(runCatching { publisher.run(job) {} }.isFailure, "the pool's one relay never answers")

        val row = db.claimPublicationDao().byId(claimId)!!
        assertTrue(row.nostrEventId?.length == 64, "the 30580 that may be on a relay: ${row.nostrEventId}")
        assertNull(row.publishedAt, "sent, unconfirmed")
    }

    @Test
    fun `private after an unacknowledged send queues a kind 5 naming the event`() = runTest {
        unpublishedWithClip()
        val publisher = publisher(SlowBlossom { })
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }
        runCatching { publisher.run(job) {} }
        val eventId = db.claimPublicationDao().byId(claimId)!!.nostrEventId!!

        val jobId = publisher.share(claimId, Visibility.PRIVATE)

        assertTrue(jobId != null, "something may be out there, so something is queued")
        assertTrue(db.outboxDao().byId(jobId!!)!!.payload.contains(eventId))
    }

    @Test
    fun `cancelling after an unacknowledged send queues a kind 5 instead of silently going private`() = runTest {
        unpublishedWithClip()
        val publisher = publisher(SlowBlossom { })
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }
        runCatching { publisher.run(job) {} }
        val eventId = db.claimPublicationDao().byId(claimId)!!.nostrEventId!!

        assertTrue(publisher.cancelQueuedPublish(job.id))

        val withdrawal = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.UNPUBLISH_CLAIM }
        assertTrue(withdrawal.payload.contains(eventId), withdrawal.payload)
        assertEquals(Visibility.PRIVATE.name, db.claimPublicationDao().byId(claimId)!!.visibility)
    }

    @Test
    fun `cancelling while logged out is refused and touches nothing`() = runTest {
        val (_, publisher) = publicAttemptThatDiedAfterTheUpload()
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }
        signers.disconnect()

        assertTrue(runCatching { publisher.cancelQueuedPublish(job.id) }.exceptionOrNull() is NotLoggedIn)

        assertTrue(db.outboxDao().byId(job.id) != null, "the job stays")
        assertEquals(Visibility.PUBLIC.name, db.claimPublicationDao().byId(claimId)!!.visibility)
        assertTrue(db.outboxDao().runnable().none { it.toJob().type == OutboxJobType.UNPUBLISH_CLAIM })
    }

    @Test
    fun `deleting a claim whose only trace is an uploaded clear blob still queues a withdrawal`() = runTest {
        publicAttemptThatDiedAfterTheUpload().let { (_, publisher) ->
            assertTrue(publisher.deleteClaim(claimId) != null)
        }
    }

    @Test
    fun `moving to Friends after a Public attempt that uploaded withdraws the clear blob first`() = runTest {
        val (_, publisher) = publicAttemptThatDiedAfterTheUpload()

        publisher.share(claimId, Visibility.FRIENDS)

        assertEquals(
            listOf(OutboxJobType.UNPUBLISH_CLAIM, OutboxJobType.PUBLISH_CLAIM),
            db.outboxDao().runnable().map { it.toJob().type },
            "the Friends upload would overwrite the row that names the clear blob",
        )
    }

    @Test
    fun `a publish abandoned mid-upload leaves no blob on the row`() = runTest {
        unpublishedWithClip()
        val publisher = publisher(SlowBlossom { db.claimPublicationDao().setVisibility(claimId, Visibility.PRIVATE.name) })
        publisher.share(claimId, Visibility.PUBLIC)
        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        publisher.run(job) {}

        assertNull(db.claimPublicationDao().byId(claimId)!!.blobUrl, "the blobs went back down, so the row stops naming them")
    }

    // ---- cancelling a queued publish ----------------------------------------

    /** A claim shared with friends for the first time: private on the network, a publish queued. */
    private suspend fun sharedNotYetSent(publisher: Publisher): String {
        db.claimDao().upsert(claim().copy(visibility = Visibility.PRIVATE, publishedAt = null).toEntity())
        return publisher.share(claimId, Visibility.FRIENDS)!!
    }

    @Test
    fun `cancelling a queued first publish drops the job and puts the claim back to private`() = runTest {
        val publisher = publisher()
        val jobId = sharedNotYetSent(publisher)

        assertTrue(publisher.cancelQueuedPublish(jobId))

        assertNull(db.outboxDao().byId(jobId), "nothing is left to send")
        assertEquals(Visibility.PRIVATE.name, db.claimPublicationDao().byId(claimId)!!.visibility, "the Bag stops claiming a share that will not happen")
    }

    @Test
    fun `a publish that is already running or finished cannot be cancelled`() = runTest {
        val publisher = publisher()
        val jobId = sharedNotYetSent(publisher)
        val running = db.outboxDao().byId(jobId)!!.copy(state = OutboxState.RUNNING.name)
        db.outboxDao().upsert(running)

        assertEquals(false, publisher.cancelQueuedPublish(jobId))
        assertEquals(Visibility.FRIENDS.name, db.claimPublicationDao().byId(claimId)!!.visibility)
    }

    @Test
    fun `a claim that has been on the network is not cancelled, the rider changes tier to take it down`() = runTest {
        publishedPublic()
        val publisher = publisher()
        // Public -> Friends queues a withdrawal and then a publish; the publish is the one waiting.
        publisher.share(claimId, Visibility.FRIENDS)
        val publish = db.outboxDao().forClaim(claimId).map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM }

        assertEquals(false, publisher.cancelQueuedPublish(publish.id))

        assertTrue(db.outboxDao().byId(publish.id) != null, "left alone")
    }

    @Test
    fun `a withdrawal is never cancellable`() = runTest {
        publishedPublic()
        val publisher = publisher()
        val jobId = publisher.share(claimId, Visibility.PRIVATE)!!

        assertEquals(false, publisher.cancelQueuedPublish(jobId))

        assertTrue(db.outboxDao().byId(jobId) != null, "a cancelled withdrawal would leave the clip live")
    }
    private suspend fun accepting(): Pair<dev.forgesworn.skative.net.FakeRelayServer, RelayPool> {
        val server = dev.forgesworn.skative.net.FakeRelayServer("wss://accepted.test")
        val pool = RelayPool(scope, listOf(server.url), transportFactory = { server.newTransport() })
        assertTrue(pool.awaitReady(5_000))
        return server to pool
    }

    private suspend fun kin(): dev.forgesworn.skative.protocol.Signer {
        val friend = dev.forgesworn.skative.protocol.KeyGen.randomSigner()
        db.friendDao().upsert(dev.forgesworn.skative.data.db.FriendEntity(friend.pubkeyHex, "Kin", null, 1, "QR", null))
        return friend
    }

    private suspend fun friendsPublication() {
        db.claimDao().upsert(claim().copy(visibility = Visibility.FRIENDS).toEntity())
        db.claimPublicationDao().setPublication(claimId, "FRIENDS", 100, null,
            "30580:${signers.requirePubkey()}:$claimId", "b".repeat(64),
            "https://blossom.example/${"b".repeat(64)}", "https://blossom.example/${"c".repeat(64)}", contentKeyHex = "d".repeat(64))
    }

    private suspend fun runJob(publisher: Publisher, id: String?) {
        publisher.run(db.outboxDao().byId(requireNotNull(id))!!.toJob()) {}
    }

    @Test
    fun `Friends-only delete delivers N plus self wraps to current Kin and sends no public kind 5`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); val friend = kin(); kin()
        val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        runJob(publisher, publisher.deleteClaim(claimId))
        val events = server.events()
        assertEquals(3, events.count { it.kind == 1059 })
        assertTrue(events.none { it.kind == 5 })
        val wrap = events.first { it.tags.any { tag -> tag == listOf("p", friend.pubkeyHex) } }
        assertEquals(claimId, dev.forgesworn.skative.protocol.SkativeClaim.parseWithdrawal(
            dev.forgesworn.skative.protocol.Nip59.unwrap(wrap, friend).first))
        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
    }

    /**
     * Review 0.5.2, M9: the withdrawal goes to whoever the share went to, as
     * recorded when the wraps went out. A friend dropped from Kin since
     * already holds the clip, so the notice tells them nothing new -- and
     * leaving them out would leave the clip in their feed for good.
     */
    @Test
    fun `revocation reaches everyone the share went to, a friend dropped from Kin since included, plus self`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val dropped = kin(); val kept = kin()
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.FRIENDS))
        assertEquals(setOf(dropped.pubkeyHex, kept.pubkeyHex), UnpublishPlan.recipients(db.claimPublicationDao().byId(claimId)?.sharedWith).toSet())
        db.friendDao().upsert(dev.forgesworn.skative.data.db.FriendEntity(dropped.pubkeyHex, "Dropped", null, 1, "QR", null, removedAt = 2))
        val before = server.events().size
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        val withdrawal = server.events().drop(before).filter { it.kind == 1059 }
        assertEquals(setOf(dropped.pubkeyHex, kept.pubkeyHex, signers.requirePubkey()), withdrawal.flatMap { it.tags }.filter { it[0] == "p" }.map { it[1] }.toSet())
        assertNull(db.claimPublicationDao().byId(claimId)?.sharedWith, "the withdrawal is done with the list")
    }

    /** A share from before recipients were recorded has nothing else to go on: the Kin of the day, plus self. */
    @Test
    fun `revocation of a share recorded before its recipients were reaches current Kin plus self`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); val dropped = kin(); val kept = kin()
        db.friendDao().upsert(dev.forgesworn.skative.data.db.FriendEntity(dropped.pubkeyHex, "Dropped", null, 1, "QR", null, removedAt = 2))
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        assertEquals(setOf(kept.pubkeyHex, signers.requirePubkey()), server.events().flatMap { it.tags }.filter { it[0] == "p" }.map { it[1] }.toSet())
    }

    /**
     * Review 0.5.2, M9: a friend who misses the notice is tried again while
     * the job has attempts left; on its last the encrypted blob is deleted
     * anyway (a friend never told is still left with nothing to fetch) and
     * the job fails, so the rider sees who was missed.
     */
    @Test
    fun `partial Friends withdrawal retries while attempts remain, and its last attempt deletes the blob anyway`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); val friend = kin()
        val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        server.rejectIf = { event -> if (event.tags.any { it == listOf("p", friend.pubkeyHex) }) "offline friend" else null }
        val publisher = publisher(blossom, relayPool = accepted)
        val id = publisher.share(claimId, Visibility.PRIVATE)
        assertTrue(runCatching { runJob(publisher, id) }.isFailure)
        assertTrue(blossom.deleted.isEmpty()); assertEquals("d".repeat(64), db.claimPublicationDao().byId(claimId)?.contentKeyHex)

        val last = db.outboxDao().byId(id!!)!!
        db.outboxDao().upsert(last.copy(attempts = dev.forgesworn.skative.social.OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1))
        val outcome = runCatching { runJob(publisher, id) }
        assertTrue(outcome.exceptionOrNull() is FinalFailure, "the friend who missed it is still reported")
        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
        assertNull(db.claimPublicationDao().byId(claimId)?.contentKeyHex)
    }

    @Test
    fun `a clear blob Blossom would not drop is retried by a job of its own`() = kotlinx.coroutines.runBlocking {
        publishedPublic(); val (_, accepted) = accepting()
        val blossom = SlowBlossom {}.apply { failDeletes = true }
        val publisher = publisher(blossom, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))

        // The relays took the request, so the withdrawal itself is done, and
        // the row no longer names the blobs -- the retry job is all that does.
        assertNull(db.claimPublicationDao().byId(claimId)?.blobSha256)
        val retry = db.outboxDao().runnable().single { UnpublishPlan.isBlobRetry(it.payload) }
        assertEquals(setOf("b".repeat(64), "c".repeat(64)), UnpublishPlan.clearBlobs(retry.payload, null).map { it.hash }.toSet())

        assertTrue(runCatching { runJob(publisher, retry.id) }.isFailure, "still failing: tried again later, not reported done")
        blossom.failDeletes = false
        blossom.deleted.clear()
        runJob(publisher, retry.id)
        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
    }

    /**
     * A blob this key did not upload -- one a backup naming nobody brought in
     * may be somebody else's -- answers a delete 401/403 for ever. That ends
     * the withdrawal rather than queueing a retry that can never succeed.
     */
    @Test
    fun `a blob Blossom refuses to let this key delete is not retried`() = kotlinx.coroutines.runBlocking {
        publishedPublic(); val (_, accepted) = accepting()
        val blossom = SlowBlossom {}.apply { refuseDeletes = true }
        val publisher = publisher(blossom, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))

        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
        assertTrue(db.outboxDao().runnable().none { UnpublishPlan.isBlobRetry(it.payload) }, "nothing left to try again")
        assertNull(db.claimPublicationDao().byId(claimId)?.blobSha256)
    }

    @Test
    fun `a mute is not published over a list a relay has not finished reading out`() = kotlinx.coroutines.runBlocking {
        // One relay answers (empty, EOSE) and takes writes; the other is
        // connected and has said nothing yet -- it may hold every earlier mute.
        val server = dev.forgesworn.skative.net.FakeRelayServer("wss://accepted.test")
        val pool = RelayPool(scope, listOf(server.url, "wss://silent.test"), transportFactory = { url ->
            if (url == server.url) server.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(pool.awaitReady(5_000))
        val publisher = publisher(relayPool = pool)

        val outcome = runCatching { runJob(publisher, publisher.publishMute("e".repeat(64), muted = true)) }

        assertTrue(outcome.isFailure, "silence from one relay is not an empty list")
        assertTrue(server.events().none { it.kind == dev.forgesworn.skative.protocol.Nip51MuteList.KIND })
    }

    @Test
    fun `Public delete still names both public events in kind 5`() = kotlinx.coroutines.runBlocking {
        publishedPublic(); val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.deleteClaim(claimId))
        val deletion = server.events().single { it.kind == 5 }
        assertTrue(listOf("e", "a".repeat(64)) in deletion.tags)
        assertTrue(listOf("e", "e".repeat(64)) in deletion.tags)
    }

    @Test
    fun `Friends to Private deletes blobs and clears reuse so re-sharing uploads with a fresh key`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.FRIENDS))
        val before = db.claimPublicationDao().byId(claimId)!!
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        val privateRow = db.claimPublicationDao().byId(claimId)!!
        assertNull(privateRow.contentKeyHex); assertNull(PublishGate.reusableBlob(privateRow, "b".repeat(64)))
        assertTrue(before.blobSha256 in blossom.deleted.map { it.first })
        runJob(publisher, publisher.share(claimId, Visibility.FRIENDS))
        val after = db.claimPublicationDao().byId(claimId)!!
        kotlin.test.assertNotEquals(before.contentKeyHex, after.contentKeyHex)
        kotlin.test.assertNotEquals(before.blobSha256, after.blobSha256)
        assertTrue(server.events().none { it.kind == 5 })
    }

    @Test
    fun `editing a Public clip twice then deleting names every video id ever published`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting(); var clock = 1_800_000_000_000L
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        repeat(3) { edit ->
            if (edit > 0) ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(label = "Edit $edit"))
            runJob(publisher, publisher.share(claimId, Visibility.PUBLIC)); clock += 1000
        }
        runJob(publisher, publisher.deleteClaim(claimId))
        // The superseded videos' withdrawals are jobs of their own now, queued
        // before each id was overwritten (review A P2-5), and they outlive
        // the delete.
        db.outboxDao().runnable().map { it.toJob() }
            .filter { it.type == OutboxJobType.UNPUBLISH_CLAIM }
            .forEach { publisher.run(it) {} }
        val ids = server.events().filter { it.kind in listOf(21, 22) }.map { it.id }
        assertEquals(3, ids.distinct().size)
        val deleted = server.events().filter { it.kind == 5 }.flatMap { it.tags }.filter { it[0] == "e" }.map { it[1] }
        assertTrue(ids.all { it in deleted })
    }

    private suspend fun train(tier: Visibility) {
        db.trainDao().insert(dev.forgesworn.skative.data.db.TrainEntity(
            id = "train-1", sourceVideoId = "source-1", sport = "skate", spotId = null, contextId = "flat", sessionId = "session-1", createdAt = 1,
            visibility = tier.name, videoEventId = if (tier == Visibility.PUBLIC) "a".repeat(64) else null, videoKind = 21,
            blobHash = "b".repeat(64), blobUrl = "https://train.test/${"b".repeat(64)}",
            contentKeyHex = if (tier == Visibility.FRIENDS) "d".repeat(64) else null,
            stickerHash = "c".repeat(64), stickerUrl = "https://train.test/${"c".repeat(64)}",
        ))
    }

    @Test
    fun `Friends train Delete captures the payload before rows go and withdraws with wraps`() = kotlinx.coroutines.runBlocking {
        train(Visibility.FRIENDS); val friend = kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        val id = publisher.deleteTrain("train-1"); assertNull(db.trainDao().byId("train-1")); runJob(publisher, id)
        assertEquals(2, server.events().size); assertTrue(server.events().all { it.kind == 1059 })
        val wrap = server.events().first { it.tags.any { it == listOf("p", friend.pubkeyHex) } }
        val rumor = dev.forgesworn.skative.protocol.Nip59.unwrap(wrap, friend).first
        assertEquals(21, rumor.kind); assertEquals("b".repeat(64), FriendTrains.parseWithdrawal(rumor))
        assertEquals(2, blossom.deleted.size)
    }

    @Test
    fun `Public train Delete names its video and kind and deletes its blobs`() = kotlinx.coroutines.runBlocking {
        train(Visibility.PUBLIC); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted); runJob(publisher, publisher.deleteTrain("train-1"))
        val deletion = server.events().single(); assertEquals(5, deletion.kind)
        assertTrue(listOf("e", "a".repeat(64)) in deletion.tags); assertTrue(listOf("k", "21") in deletion.tags)
        assertEquals(2, blossom.deleted.size)
    }

    @Test
    fun `Friends train to Private withdraws, deletes the encrypted blobs and clears the key`() = kotlinx.coroutines.runBlocking {
        train(Visibility.FRIENDS); kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted); runJob(publisher, publisher.publishTrain("train-1", Visibility.PRIVATE))
        assertEquals(2, server.events().count { it.kind == 1059 }); assertTrue(server.events().none { it.kind == 5 })
        assertEquals(2, blossom.deleted.size); assertNull(db.trainDao().byId("train-1")?.train?.contentKeyHex)
    }

    @Test
    fun `failed encrypted blob deletes do not undo the delivered withdrawal or prevent clearing the key`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); kin(); val (server, accepted) = accepting()
        val blossom = SlowBlossom {}.apply { failDeletes = true }
        val publisher = publisher(blossom, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        assertEquals(2, server.events().count { it.kind == 1059 })
        assertEquals(2, blossom.deleted.size)
        assertNull(db.claimPublicationDao().byId(claimId)?.contentKeyHex)
    }

    private suspend fun noteFlag(enabled: Boolean) {
        ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(postToNostrFeed = enabled))
    }

    @Test
    fun `note is off by default`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting()
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertTrue(server.events().any { it.kind == 30580 })
        assertTrue(server.events().none { it.kind == 1 })
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `opt in posts once and edits keep the first note and its id`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val note = server.events().single { it.kind == 1 }
        val video = server.events().single { it.kind in listOf(21, 22) }
        assertEquals(note.id, db.claimPublicationDao().byId(claimId)?.noteEventId)
        assertEquals(video.tags.filter { it[0] == "imeta" }, note.tags.filter { it[0] == "imeta" })
        assertTrue(note.content.startsWith("Ollie, landed\n\nhttps://"))
        clock += 1000
        ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(label = "New title"))
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertEquals(listOf(note.id), server.events().filter { it.kind == 1 }.map { it.id })
        assertEquals(note.id, db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `note omits location even when public spot is enabled`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true)
        db.spotDao().upsert(dev.forgesworn.skative.data.db.SpotEntity(
            id = "secret-park", name = "Secret Park", geohash = "gcpvj", precision = 5, latitude = 51.5, longitude = -0.1,
        ))
        ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(spotId = "secret-park", showSpotPublicly = true, brandIds = listOf("vans")))
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val note = server.events().single { it.kind == 1 }
        assertTrue(note.tags.all { it[0] in setOf("imeta", "t", "a", "client", "content-warning") })
        assertTrue(!note.content.contains("Secret Park"))
        assertTrue(!note.content.contains("secret-park"))
    }

    @Test
    fun `a rejected note does not fail the claim publish`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val sent = mutableListOf<String>()
        server.rejectIf = { if (it.kind == 1) { sent += it.id; "no notes" } else null }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val row = db.claimPublicationDao().byId(claimId)!!
        assertTrue(row.nostrEventId != null)
        // Named, unconfirmed: a refusal from here looks like an OK that never came.
        assertEquals(sent.single(), row.noteEventId)
        assertTrue(row.noteEventJson != null)
    }

    /**
     * Review 0.5.2, M7: a NIP-71 video whose OK is lost is named on the row
     * before it is sent, and the next publish of the unchanged claim sends
     * that very event again rather than signing a second one.
     */
    @Test
    fun `a video whose OK was lost is sent again as the same event`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val sent = mutableListOf<String>()
        var lose = true
        server.rejectIf = { if (it.kind in listOf(21, 22)) { sent += it.id; if (lose) "lost" else null } else null }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })

        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val pending = db.claimPublicationDao().byId(claimId)!!
        assertEquals(sent.single(), pending.videoEventId, "named before any relay answered")
        assertTrue(pending.videoEventJson != null)

        lose = false; clock += 60_000
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertEquals(listOf(sent[0], sent[0]), sent, "the same signed video, not a second one")
        val confirmed = db.claimPublicationDao().byId(claimId)!!
        assertEquals(sent[0], confirmed.videoEventId)
        assertNull(confirmed.videoEventJson, "the copy goes once a relay has it")
        assertTrue(db.outboxDao().runnable().none { UnpublishPlan.isRetiredVideo(it.payload) }, "nothing was superseded")
    }

    /** An edit after a lost OK is new content: signed anew, and the unacknowledged video asked down. */
    @Test
    fun `an edit after a lost video OK signs anew and retires the unacknowledged one`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val sent = mutableListOf<String>()
        var lose = true
        server.rejectIf = { if (it.kind in listOf(21, 22)) { sent += it.id; if (lose) "lost" else null } else null }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val lost = sent.single()

        lose = false; clock += 60_000
        ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(label = "New title"))
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))

        assertEquals(2, sent.distinct().size)
        assertEquals(sent.last(), db.claimPublicationDao().byId(claimId)?.videoEventId)
        val retired = db.outboxDao().runnable().single { UnpublishPlan.isRetiredVideo(it.payload) }
        assertEquals(lost, TrainUnpublishPlan.targets(retired.payload, null).first)
    }

    /** Review 0.5.2, M7: the opt-in note, the same way. */
    @Test
    fun `a note whose OK was lost is sent again as the same event`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val sent = mutableListOf<String>()
        var lose = true
        server.rejectIf = { if (it.kind == 1) { sent += it.id; if (lose) "lost" else null } else null }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })

        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertEquals(sent.single(), db.claimPublicationDao().byId(claimId)?.noteEventId)

        lose = false; clock += 60_000
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertEquals(listOf(sent[0], sent[0]), sent)
        val row = db.claimPublicationDao().byId(claimId)!!
        assertEquals(sent[0], row.noteEventId)
        assertNull(row.noteEventJson)
        assertEquals(listOf(sent[0]), server.events().filter { it.kind == 1 }.map { it.id })
    }

    /**
     * Review 0.5.2, M8: a Blossom server may answer with a url on a host that
     * takes no deletes. The withdrawal goes to the server the blob went to.
     */
    @Test
    fun `a withdrawal deletes from the server the blob was uploaded to, not the url's host`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (_, accepted) = accepting()
        val blossom = SlowBlossom {}.apply { answerHost = "https://cdn.example" }
        val publisher = publisher(blossom, relayPool = accepted)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val uploadServer = NetworkSettings(context).blossomServer.first()
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertEquals(uploadServer, db.claimPublicationDao().byId(claimId)?.blobServer)

        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))

        assertTrue(blossom.deleted.isNotEmpty())
        assertEquals(setOf(uploadServer), blossom.deleted.map { it.second }.toSet())
    }

    @Test
    fun `a refused note approval does not fail the claim publish`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val inner = dev.forgesworn.skative.protocol.KeyGen.randomSigner()
        val signer = object : dev.forgesworn.skative.protocol.Signer by inner {
            override suspend fun sign(unsigned: dev.forgesworn.skative.protocol.UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
                if (unsigned.kind == 1) throw dev.forgesworn.skative.protocol.Nip46Refused("declined")
                return inner.sign(unsigned)
            }
        }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, signerProvider = loggedInSigners(signer = signer))
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertTrue(db.claimPublicationDao().byId(claimId)?.nostrEventId != null)
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
        assertTrue(server.events().none { it.kind == 1 })
    }

    @Test
    fun `switch off retries withdrawal and switch on can post a new note`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val first = db.claimPublicationDao().byId(claimId)!!.noteEventId!!
        noteFlag(false); clock += 1000
        val offJob = publisher.share(claimId, Visibility.PUBLIC)
        server.rejectIf = { if (it.kind == 5 && listOf("k", "1") in it.tags) "try later" else null }
        assertTrue(runCatching { runJob(publisher, offJob) }.isFailure)
        assertEquals(first, db.claimPublicationDao().byId(claimId)?.noteEventId)
        server.rejectIf = null; runJob(publisher, offJob)
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
        assertTrue(server.events().any { it.kind == 5 && listOf("e", first) in it.tags && listOf("k", "1") in it.tags })
        noteFlag(true); clock += 1000
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val notes = server.events().filter { it.kind == 1 }.map { it.id }.distinct()
        assertEquals(2, notes.size)
        assertEquals(notes.last(), db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `narrowing to Friends or Private names and clears the note`() = kotlinx.coroutines.runBlocking {
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        for (tier in listOf(Visibility.FRIENDS, Visibility.PRIVATE)) {
            publishedPublic(); db.claimPublicationDao().setNotePublication(claimId, "f".repeat(64))
            publisher.share(claimId, tier)
            val withdrawal = db.outboxDao().forClaim(claimId).map { it.toJob() }.last { it.type == OutboxJobType.UNPUBLISH_CLAIM }
            publisher.run(withdrawal) {}
            assertTrue(server.events().any { it.kind == 5 && listOf("e", "f".repeat(64)) in it.tags && listOf("k", "1") in it.tags })
            assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
        }
    }

    @Test
    fun `Delete names the stored note even after the claim row is gone`() = kotlinx.coroutines.runBlocking {
        publishedPublic(); db.claimPublicationDao().setNotePublication(claimId, "f".repeat(64))
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        val id = publisher.deleteClaim(claimId); assertNull(db.claimDao().byId(claimId))
        runJob(publisher, id)
        assertTrue(server.events().single { it.kind == 5 }.tags.containsAll(listOf(listOf("e", "f".repeat(64)), listOf("k", "1"))))
    }

    @Test
    fun `a note only trace still queues and sends a withdrawal`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); db.claimPublicationDao().setNotePublication(claimId, "f".repeat(64))
        val (server, accepted) = accepting(); val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        assertTrue(listOf("e", "f".repeat(64)) in server.events().single { it.kind == 5 }.tags)
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `policy narrowing after the tap blocks the queued Public job`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted, publicPolicy = policy)
        val id = publisher.share(claimId, Visibility.PUBLIC); policy.value = false
        runJob(publisher, id)
        assertTrue(server.events().isEmpty()); assertTrue(blossom.uploaded.isEmpty())
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `policy narrowing during upload blocks Public events and the note`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true); val blossom = SlowBlossom { policy.value = false }
        val publisher = publisher(blossom, relayPool = accepted, publicPolicy = policy)
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertTrue(server.events().isEmpty()); assertTrue(blossom.deleted.isNotEmpty())
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `policy narrowing during note approval blocks its send`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val inner = dev.forgesworn.skative.protocol.KeyGen.randomSigner()
        val signer = object : dev.forgesworn.skative.protocol.Signer by inner {
            override suspend fun sign(unsigned: dev.forgesworn.skative.protocol.UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
                if (unsigned.kind == 1) policy.value = false
                return inner.sign(unsigned)
            }
        }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, publicPolicy = policy, signerProvider = loggedInSigners(signer = signer))
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        assertTrue(server.events().any { it.kind == 30580 }); assertTrue(server.events().none { it.kind == 1 })
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    @Test
    fun `Friends and Private never post a note even with opt in stored`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting(); kin()
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.FRIENDS))
        runJob(publisher, publisher.share(claimId, Visibility.PRIVATE))
        assertTrue(server.events().none { it.kind == 1 })
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
    }

    // ---- review fixes: withdrawals, deletes and the gate -------------------

    /** Review A P2-1: the re-share waits for the withdrawal in front of it, even within one pass. */
    @Test
    fun `a withdrawal that failed part-way holds its re-share until it has gone out`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val friend = kin(); val (server, accepted) = accepting()
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.share(claimId, Visibility.FRIENDS))
        server.rejectIf = { event -> if (event.tags.any { it == listOf("p", friend.pubkeyHex) }) "offline friend" else null }
        val withdrawal = publisher.share(claimId, Visibility.PRIVATE)!!
        val reshare = publisher.share(claimId, Visibility.FRIENDS)!!
        val processor = OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress -> publisher.run(job, progress) }

        processor.runPending()

        assertEquals(OutboxState.PENDING, db.outboxDao().byId(withdrawal)!!.toJob().state)
        val held = db.outboxDao().byId(reshare)!!.toJob()
        assertEquals(0, held.attempts, "the re-share did not run behind a withdrawal that failed")
        server.rejectIf = null
        processor.runPending()
        val row = db.claimPublicationDao().byId(claimId)!!
        assertEquals(OutboxState.DONE, db.outboxDao().byId(reshare)!!.toJob().state)
        assertTrue(row.contentKeyHex != null && row.publishedAt != null, "the new share stands on the row")
    }

    /** Review A P2-2 / P3-3: Friends -> Public drops the old ciphertext first, and no reuse can hand it out. */
    @Test
    fun `Friends to Public drops the old encrypted blobs before the clear upload`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        publisher.share(claimId, Visibility.PUBLIC)
        val queued = db.outboxDao().runnable().map { it.toJob() }
        assertEquals(listOf(OutboxJobType.UNPUBLISH_CLAIM, OutboxJobType.PUBLISH_CLAIM), queued.map { it.type })

        publisher.run(queued.first()) {}

        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
        assertTrue(server.events().isEmpty(), "the Public 30580 replaces the friends' copy by its address")
        val row = db.claimPublicationDao().byId(claimId)!!
        assertNull(row.blobSha256); assertNull(row.contentKeyHex)
        assertNull(PublishGate.reusableBlob(row, "d".repeat(64)))
    }

    @Test
    fun `Friends train to Public withdraws the Friends copy and its blob first`() = kotlinx.coroutines.runBlocking {
        train(Visibility.FRIENDS); val friend = kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        publisher.publishTrain("train-1", Visibility.PUBLIC)
        val queued = db.outboxDao().runnable().map { it.toJob() }
        assertEquals(listOf(OutboxJobType.UNPUBLISH_TRAIN, OutboxJobType.PUBLISH_TRAIN), queued.map { it.type })

        publisher.run(queued.first()) {}

        val wrap = server.events().first { it.tags.any { tag -> tag == listOf("p", friend.pubkeyHex) } }
        assertEquals("b".repeat(64), FriendTrains.parseWithdrawal(dev.forgesworn.skative.protocol.Nip59.unwrap(wrap, friend).first))
        assertEquals(setOf("b".repeat(64), "c".repeat(64)), blossom.deleted.map { it.first }.toSet())
        assertNull(db.trainDao().byId("train-1")?.train?.contentKeyHex)
        assertEquals(Visibility.PUBLIC.name, db.trainDao().byId("train-1")?.train?.visibility)
    }

    private suspend fun wholeTrainOffer() {
        db.trainSegmentDao().upsert(dev.forgesworn.skative.data.db.TrainSegmentEntity(
            id = "segment-1", trainId = "train-1", startMs = 0, endMs = 1_000, riderPubkey = "e".repeat(64),
            trickId = "ollie", contextId = "flat", modifierIds = "", outcome = "LANDED", state = "OFFERED",
            offerId = "offer-1", offerBlobUrl = "https://train.test/${"b".repeat(64)}", offerBlobHash = "b".repeat(64),
            offerContentKeyHex = "d".repeat(64), offerClipSha256 = "f".repeat(64),
        ))
    }

    @Test
    fun `going Public keeps the ciphertext promised to an offered rider`() = kotlinx.coroutines.runBlocking {
        train(Visibility.FRIENDS)
        kin()
        wholeTrainOffer()
        db.trainDao().setPublication(id = "train-1", visibility = Visibility.FRIENDS.name, publishedAt = 5, videoKind = 21)
        val (_, pool) = accepting()
        val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = pool)
        publisher.publishTrain("train-1", Visibility.PUBLIC)
        publisher.run(db.outboxDao().runnable().first().toJob()) {}

        assertEquals(listOf("c".repeat(64)), blossom.deleted.map { it.first })
        val rows = db.trainDao().byId("train-1")!!
        assertNull(rows.train.stickerUrl)
        assertEquals("b".repeat(64), TrainOffers.reusableBlob(rows.train, rows.segments.map { it.toDomain() }, "f".repeat(64))?.blobSha256)
    }

    @Test
    fun `deleting a train during its first Friends upload removes its fresh ciphertext`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip()
        db.trainDao().insert(dev.forgesworn.skative.data.db.TrainEntity(
            id = "train-1", clipId = "clip-1", sourceVideoId = "source-1", sport = "skate",
            spotId = null, contextId = "flat", sessionId = "session-1", createdAt = 1,
        ))
        kin()
        lateinit var publisher: Publisher
        val blossom = SlowBlossom { publisher.deleteTrain("train-1") }
        publisher = publisher(blossom)
        runJob(publisher, publisher.publishTrain("train-1", Visibility.FRIENDS))
        assertEquals(1, blossom.uploaded.size)
        assertEquals(blossom.uploaded, blossom.deleted.map { it.first })
        assertNull(db.trainDao().byId("train-1"))
    }

    /** Review A P2-3: a whole-train offer's segment no longer names a blob the withdrawal deleted. */
    @Test
    fun `a deleted train blob is no longer offered for reuse by a segment`() = kotlinx.coroutines.runBlocking {
        train(Visibility.FRIENDS); kin(); val (_, accepted) = accepting()
        wholeTrainOffer()
        // A Friends publish that went out: the offer's blob is then the share's
        // too, and goes with it (review W P2-4 keeps it only when it did not).
        db.trainDao().setPublication(id = "train-1", visibility = Visibility.FRIENDS.name, publishedAt = 5, videoKind = 21)
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        runJob(publisher, publisher.publishTrain("train-1", Visibility.PRIVATE))

        val rows = db.trainDao().byId("train-1")!!
        val segment = rows.segments.single()
        assertNull(segment.offerBlobHash); assertNull(segment.offerContentKeyHex)
        assertEquals("offer-1", segment.offerId, "the offer itself stays")
        assertNull(TrainOffers.reusableBlob(rows.train, rows.segments.map { it.toDomain() }, "f".repeat(64)))
    }

    /** Review A P2-4: an accepted offer's blob is the filmer's, and a clip never shared tells Kin nothing. */
    @Test
    fun `deleting a never-shared accepted offer clip sends no wraps and never deletes the filmer's blob`() = kotlinx.coroutines.runBlocking {
        db.claimDao().upsert(claim().copy(visibility = Visibility.PRIVATE, publishedAt = null).toEntity())
        db.claimPublicationDao().setPublication(claimId, "PRIVATE", null, null, null, "b".repeat(64),
            "https://filmer.example/${"b".repeat(64)}", "https://filmer.example/${"c".repeat(64)}", contentKeyHex = "d".repeat(64))
        db.clipOfferDao().upsert(dev.forgesworn.skative.data.db.ClipOfferEntity(
            id = "offer-1", filmerPubkey = "f".repeat(64), sport = "skate", trickId = "ollie", contextId = null,
            modifierIds = "", label = null, performed = null, spotId = null, trainId = "train-1", startMs = 0, endMs = 1_000,
            blobHash = "b".repeat(64), blobUrl = "https://filmer.example/${"b".repeat(64)}", imageUrl = null,
            contentKeyHex = "d".repeat(64), chunkSize = null, caption = "", state = "ACCEPTED", createdAt = 1, receivedAt = 1,
            claimId = claimId,
        ))
        kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)

        publisher.deleteClaim(claimId)?.let { runJob(publisher, it) }

        assertTrue(server.events().isEmpty(), "no withdrawal wraps for a clip Kin never had")
        assertTrue(blossom.deleted.isEmpty(), "the filmer's blob is not this rider's to delete")
    }

    /** Review A P2-5: the old video's id survives a refused deletion, and a delete of the claim. */
    @Test
    fun `a refused deletion of an edited clip's old video stays queued with its id`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting(); var clock = 1_800_000_000_000L
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        server.rejectIf = { if (it.kind == 5) "not now" else null }
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC)); clock += 1000
        val first = db.claimPublicationDao().byId(claimId)!!.videoEventId!!
        ScrapbookRepository(db).updateClaim(db.claimDao().byId(claimId)!!.claim.toDomain().copy(label = "Edit"))
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        ScrapbookRepository(db).deleteClaim(claimId)

        val retired = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.UNPUBLISH_CLAIM }
        assertNull(retired.claimId, "deleting the claim does not clear it")
        assertTrue(runCatching { publisher.run(retired) {} }.isFailure, "a refusal fails the job, so it is retried")
        server.rejectIf = null
        publisher.run(retired) {}
        val deletion = server.events().single { it.kind == 5 }
        assertEquals(listOf("e", first), deletion.tags.first())
        assertTrue(deletion.tags.any { it[0] == "k" }, "the old video's kind")
        assertTrue(deletion.tags.none { it[0] == "a" }, "never the claim's address: that would take the live claim down")
    }

    /** Review A P2-6 / D P2-1: a cold start's unread stage is a wait, not a closed gate. */
    @Test
    fun `a queued Public claim waits while My Signet's word is unread`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val publisher = publisher(blossom, relayPool = accepted, publicPolicy = policy, stageKnown = { false })
        val id = publisher.share(claimId, Visibility.PUBLIC)
        policy.value = false

        assertTrue(runCatching { runJob(publisher, id) }.exceptionOrNull() is NoNetworkYet)

        assertTrue(blossom.uploaded.isEmpty()); assertTrue(server.events().isEmpty())
        val store = RoomOutboxStore(db)
        OutboxProcessor(store, activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress -> publisher.run(job, progress) }.runPending()
        val job = store.byId(id!!)!!
        assertEquals(OutboxState.PENDING, job.state, "still queued, not silently done")
        assertEquals(0, job.attempts)
    }

    @Test
    fun `a queued Public train waits while My Signet's word is unread`() = kotlinx.coroutines.runBlocking {
        train(Visibility.PRIVATE)
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val publisher = publisher(SlowBlossom {}, publicPolicy = policy, stageKnown = { false })
        val id = publisher.publishTrain("train-1", Visibility.PUBLIC)
        policy.value = false

        assertTrue(runCatching { runJob(publisher, id) }.exceptionOrNull() is NoNetworkYet)
    }

    /**
     * Review A P3-2: a delete that lands after the video went out is withdrawn
     * after the publish. The delete happens while the opt-in note waits for
     * My Signet -- a suspending seam, rather than a blocking call inside the
     * fake relay.
     */
    @Test
    fun `a delete after the video's send is withdrawn once the publish completes`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val inner = dev.forgesworn.skative.protocol.KeyGen.randomSigner()
        val signer = object : dev.forgesworn.skative.protocol.Signer by inner {
            override suspend fun sign(unsigned: dev.forgesworn.skative.protocol.UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
                if (unsigned.kind == 1) ScrapbookRepository(db).deleteClaim(claimId)
                return inner.sign(unsigned)
            }
        }
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, signerProvider = loggedInSigners(signer = signer))
        val id = publisher.share(claimId, Visibility.PUBLIC)

        runJob(publisher, id)

        val claimEvent = server.events().single { it.kind == 30580 }
        val video = server.events().single { it.kind in listOf(21, 22) }
        assertTrue(server.events().none { it.kind == 1 }, "the note found the claim gone")
        val withdrawal = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.UNPUBLISH_CLAIM }
        publisher.run(withdrawal) {}
        val deletion = server.events().single { it.kind == 5 }
        assertTrue(listOf("e", claimEvent.id) in deletion.tags)
        assertTrue(listOf("e", video.id) in deletion.tags)
    }

    @Test
    fun `taking an edit Private during its video send withdraws both video IDs`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip()
        val (server, accepted) = accepting()
        var clock = 1_800_000_000_000L
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, now = { clock })
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        clock += 1_000
        val edit = requireNotNull(publisher.share(claimId, Visibility.PUBLIC))
        db.outboxDao().upsert(db.outboxDao().byId(edit)!!.copy(state = OutboxState.RUNNING.name))
        server.rejectIf = { event ->
            if (event.kind in listOf(21, 22)) {
                kotlinx.coroutines.runBlocking { publisher.share(claimId, Visibility.PRIVATE) }
            }
            null
        }
        runJob(publisher, edit)
        db.outboxDao().runnable().map { it.toJob() }.filter { it.type == OutboxJobType.UNPUBLISH_CLAIM }
            .forEach { publisher.run(it) {} }
        val videos = server.events().filter { it.kind in listOf(21, 22) }.map { it.id }.toSet()
        assertEquals(2, videos.size)
        val tags = server.events().filter { it.kind == 5 }.flatMap { it.tags }
        assertTrue(videos.all { listOf("e", it) in tags })
    }

    @Test
    fun `deleting while a Public publish is running names the claim's address`() = runTest {
        unpublishedWithClip()
        val publisher = publisher()
        publisher.share(claimId, Visibility.PUBLIC)
        val queued = db.outboxDao().runnable().single { it.toJob().type == OutboxJobType.PUBLISH_CLAIM }
        db.outboxDao().upsert(queued.copy(state = OutboxState.RUNNING.name))

        val payload = db.outboxDao().byId(publisher.deleteClaim(claimId)!!)!!.payload

        val tags = UnpublishPlan.tags(claimId, signers.requirePubkey(), UnpublishPlan.targets(payload, null))
        assertTrue(listOf("a", "30580:${signers.requirePubkey().lowercase()}:$claimId") in tags, tags.toString())
    }

    /** Review A P3-5b: withdrawing is never gated. */
    @Test
    fun `switching the note off while Public is closed still withdraws it`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); noteFlag(true); val (server, accepted) = accepting()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val publisher = publisher(SlowBlossom {}, relayPool = accepted, publicPolicy = policy)
        runJob(publisher, publisher.share(claimId, Visibility.PUBLIC))
        val note = db.claimPublicationDao().byId(claimId)!!.noteEventId!!
        noteFlag(false); policy.value = false

        assertTrue(runCatching { publisher.share(claimId, Visibility.PUBLIC) }.isFailure, "the rider is still told Public is closed")

        val job = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_CLAIM && it.payload.contains(note) }
        publisher.run(job) {}
        assertTrue(server.events().any { it.kind == 5 && listOf("e", note) in it.tags && listOf("k", "1") in it.tags })
        assertNull(db.claimPublicationDao().byId(claimId)?.noteEventId)
        assertEquals(1, server.events().count { it.kind == 30580 }, "and nothing new was published")
    }

    // ---- review W: the publish in flight, a newer share, and the tier in flight ----

    /** The claim's PUBLISH_CLAIM job, marked RUNNING as the outbox would while it uploads. */
    private suspend fun markPublishRunning() {
        val queued = db.outboxDao().runnable().single { it.toJob().type == OutboxJobType.PUBLISH_CLAIM }
        db.outboxDao().upsert(queued.copy(state = OutboxState.RUNNING.name))
    }

    /** The running PUBLISH_CLAIM job, finished. */
    private suspend fun finishRunningPublish() {
        db.outboxDao().forClaim(claimId).filter { it.state == OutboxState.RUNNING.name }
            .forEach { db.outboxDao().upsert(it.copy(state = OutboxState.DONE.name)) }
    }

    /**
     * Review W P2-1: the Public publish running at the Friends tap finishes
     * after it, and its clear blob is still this withdrawal's to take down.
     */
    @Test
    fun `a withdrawal takes back what the publish running at the tap finished writing`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        publisher.share(claimId, Visibility.PUBLIC)
        markPublishRunning()
        // Past its last look: the clear blob is up and the 30580 about to go.
        val sent = "5".repeat(64); val blob = "6".repeat(64)
        db.claimPublicationDao().setBlob(claimId, blob, "https://blossom.example/$blob", null, null, "b".repeat(64))
        db.claimPublicationDao().setSentEventId(claimId, sent)

        publisher.share(claimId, Visibility.FRIENDS)
        val withdrawal = db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.UNPUBLISH_CLAIM }
        // The relay answers and the running job records its publication.
        db.claimPublicationDao().setPublication(
            claimId, Visibility.FRIENDS.name, 2_000, null, sent, blob, "https://blossom.example/$blob", null,
            publishedClipSha256 = "b".repeat(64),
        )
        finishRunningPublish()

        runJob(publisher, withdrawal.id)

        assertTrue(server.events().single { it.kind == 5 }.tags.contains(listOf("e", sent)))
        assertTrue(blob in blossom.deleted.map { it.first }, "the clear copy does not outlive the tap")
        val row = db.claimPublicationDao().byId(claimId)!!
        assertNull(row.blobSha256); assertNull(row.nostrEventId)
    }

    /**
     * Review W P2-2: a Friends withdrawal that kept failing, a re-share that
     * then went out, and the rider's Retry of the old withdrawal.
     */
    @Test
    fun `a withdrawal retried after the re-share went out leaves the re-share alone`() = kotlinx.coroutines.runBlocking {
        friendsPublication(); val friend = kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        server.rejectIf = { event -> if (event.tags.any { it == listOf("p", friend.pubkeyHex) }) "offline friend" else null }
        val publisher = publisher(blossom, relayPool = accepted)
        val withdrawal = publisher.share(claimId, Visibility.PRIVATE)
        assertTrue(runCatching { runJob(publisher, withdrawal) }.isFailure)
        // Given up on; the rider shares to Friends again, and that goes out.
        publisher.share(claimId, Visibility.FRIENDS)
        db.claimPublicationDao().setPublication(claimId, "FRIENDS", 200, null,
            "30580:${signers.requirePubkey()}:$claimId", "b".repeat(64),
            "https://blossom.example/${"b".repeat(64)}", "https://blossom.example/${"c".repeat(64)}", contentKeyHex = "d".repeat(64))
        server.rejectIf = null
        val wraps = server.events().count { it.kind == 1059 }

        runJob(publisher, withdrawal)

        assertEquals(wraps, server.events().count { it.kind == 1059 }, "no friend is told to drop the newer share")
        assertTrue(server.events().none { it.kind == 5 })
        assertTrue(blossom.deleted.isEmpty(), "the re-share reuses the blob")
        val row = db.claimPublicationDao().byId(claimId)!!
        assertEquals("d".repeat(64), row.contentKeyHex); assertEquals(200L, row.publishedAt)
    }

    /**
     * Review W P2-1/P2-2 together: a withdrawal that caught a publish in flight
     * settles what that publish wrote on its first run, and a Retry after a
     * newer Public share names only that, by id.
     */
    @Test
    fun `a settled withdrawal retried after a newer Public share names only what it settled`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)
        publisher.share(claimId, Visibility.PUBLIC)
        markPublishRunning()
        val first = "5".repeat(64); val firstBlob = "6".repeat(64)
        db.claimPublicationDao().setBlob(claimId, firstBlob, "https://blossom.example/$firstBlob", null, null, "b".repeat(64))
        val withdrawal = publisher.share(claimId, Visibility.PRIVATE)!!
        // The running job signs, sends and records after the tap.
        db.claimPublicationDao().setPublication(
            claimId, Visibility.PRIVATE.name, 2_000, null, first, firstBlob, "https://blossom.example/$firstBlob", null,
            publishedClipSha256 = "b".repeat(64),
        )
        finishRunningPublish()
        server.rejectIf = { if (it.kind == 5) "not now" else null }
        assertTrue(runCatching { runJob(publisher, withdrawal) }.isFailure)
        val settled = db.outboxDao().byId(withdrawal)!!.payload
        assertTrue(settled.contains(first) && !settled.contains("inFlight"), settled)

        // Given up on; the rider shares Public again, and that goes out.
        publisher.share(claimId, Visibility.PUBLIC)
        val newer = "7".repeat(64); val newerBlob = "8".repeat(64)
        db.claimPublicationDao().setPublication(claimId, "PUBLIC", 3_000, null, newer, newerBlob, "https://blossom.example/$newerBlob", null)
        server.rejectIf = null

        runJob(publisher, withdrawal)

        val deletion = server.events().single { it.kind == 5 }
        assertTrue(listOf("e", first) in deletion.tags)
        assertTrue(deletion.tags.none { it[0] == "a" }, "the address would take the newer share down")
        assertTrue(deletion.tags.none { it.getOrNull(1) == newer })
        assertEquals(listOf(firstBlob), blossom.deleted.map { it.first })
        assertEquals(newer, db.claimPublicationDao().byId(claimId)?.nostrEventId)
    }

    /**
     * Review W P2-3: a Friends publish is running, the rider taps Public (its
     * job waits behind) and then Private. The row says PUBLIC, but nothing
     * public ever went out, and the claim's address stays off the relays.
     */
    @Test
    fun `Private while a Friends publish runs under a Public tap names nothing in public`() = kotlinx.coroutines.runBlocking {
        unpublishedWithClip(); kin(); val (server, accepted) = accepting()
        val publisher = publisher(SlowBlossom {}, relayPool = accepted)
        publisher.share(claimId, Visibility.FRIENDS)
        markPublishRunning()
        publisher.share(claimId, Visibility.PUBLIC)
        val withdrawal = publisher.share(claimId, Visibility.PRIVATE)

        runJob(publisher, withdrawal)

        assertTrue(server.events().none { it.kind == 5 }, "the claim only ever went to friends")
    }

    /**
     * Review W P2-4: a Private train holding a whole-train offer's key is
     * tapped Friends and, before anything went out, Private -- or deleted.
     * Kin never had it, and the riders' offers still fetch the blob.
     */
    @Test
    fun `an offer's key on a train tapped Friends tells Kin nothing and keeps the riders' blob`() = kotlinx.coroutines.runBlocking {
        db.trainDao().insert(dev.forgesworn.skative.data.db.TrainEntity(
            id = "train-1", sourceVideoId = "source-1", sport = "skate", spotId = null, contextId = "flat", sessionId = "session-1", createdAt = 1,
            visibility = Visibility.PRIVATE.name, videoEventId = null, videoKind = 21,
            blobHash = "b".repeat(64), blobUrl = "https://train.test/${"b".repeat(64)}", contentKeyHex = "d".repeat(64),
            stickerHash = "c".repeat(64), stickerUrl = "https://train.test/${"c".repeat(64)}",
        ))
        db.trainSegmentDao().upsert(dev.forgesworn.skative.data.db.TrainSegmentEntity(
            id = "segment-1", trainId = "train-1", startMs = 0, endMs = 1_000, riderPubkey = "e".repeat(64),
            trickId = "ollie", contextId = "flat", modifierIds = "", outcome = "LANDED", state = "OFFERED",
            offerId = "offer-1", offerBlobUrl = "https://train.test/${"b".repeat(64)}", offerBlobHash = "b".repeat(64),
            offerContentKeyHex = "d".repeat(64), offerClipSha256 = "f".repeat(64),
        ))
        kin(); val (server, accepted) = accepting(); val blossom = SlowBlossom {}
        val publisher = publisher(blossom, relayPool = accepted)

        publisher.publishTrain("train-1", Visibility.FRIENDS)
        publisher.publishTrain("train-1", Visibility.PRIVATE)?.let { runJob(publisher, it) }
        publisher.publishTrain("train-1", Visibility.FRIENDS)
        publisher.deleteTrain("train-1")?.let { runJob(publisher, it) }

        assertTrue(server.events().none { it.kind == 1059 }, "Kin never had it")
        assertTrue(blossom.deleted.isEmpty(), "riders' offers still fetch it")
    }
}
