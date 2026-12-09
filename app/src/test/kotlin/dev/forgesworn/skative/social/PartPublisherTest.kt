package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.PartSourceChapter
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.net.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*

/** Real Room, signatures, NIP59 and clip encryption; no rider media or live relay. */
class PartPublisherTest : RoomTest() {
    private val signer = KeyGen.randomSigner()
    private val kin = KeyGen.randomSigner()
    private val me = loggedInSigners(signer = signer)
    private val directory = Files.createTempDirectory("parts-publish").toFile()
    private var allowed = true
    private var accept: (NostrEvent) -> Boolean = { true }
    private val sent = mutableListOf<NostrEvent>()
    private var clock = 1_800_000_000_000L
    private var kinKeys = listOf(kin.pubkeyHex)
    private val blobs = FakeBlossom()
    private val publisher by lazy { PartPublisher(db, me, PartTransport { sent += it; accept(it) }, blobs,
        { "https://blossom.test" }, { kinKeys }, { allowed }, directory.resolve("cache"), { clock }) }

    private inner class FakeBlossom : BlossomClient() {
        val uploaded = mutableListOf<Pair<String, ByteArray>>()
        val deleted = mutableListOf<String>()
        val absent = mutableSetOf<String>()
        var during: suspend (String) -> Unit = {}
        var presence = BlobPresence.Present
        var failPoster = false
        var loseAck = false
        var refused = false
        override suspend fun checkUpload(file: File, mimeType: String, server: String) {
            if (refused) throw BlossomRefused(413, server, "Part too large")
        }
        override suspend fun has(sha256: String, server: String) = if (sha256 in absent) BlobPresence.Gone else presence
        override suspend fun upload(file: File, mimeType: String, signer: Signer, server: String, reason: String,
            onProgress: (Long, Long) -> Unit): BlobDescriptor {
            during(mimeType)
            if (failPoster && mimeType == "image/jpeg") {
                absent += Digests.sha256(file.readBytes()).toHex(); throw IOException("Poster refused")
            }
            val bytes = file.readBytes()
            val hash = Digests.sha256(bytes).toHex()
            absent.remove(hash)
            uploaded += hash to bytes
            onProgress(bytes.size.toLong(), bytes.size.toLong())
            if (loseAck) throw IOException("PUT acknowledgement lost")
            return BlobDescriptor("$server/$hash", hash, bytes.size.toLong(), mimeType)
        }
        override suspend fun delete(sha256: String, server: String, signer: Signer, reason: String) { deleted += sha256 }
    }

    @AfterTest fun cleanup() { directory.deleteRecursively() }

    private suspend fun saved(id: String = "p1", poster: Boolean = true): PartEntity {
        val file = directory.resolve("$id.mp4").apply { writeText("rendered part $id") }
        val image = if (poster) directory.resolve("$id.jpg").apply { writeText("poster") } else null
        return PartEntity(id, signer.pubkeyHex, "Part", "skate", file.absolutePath, image?.absolutePath,
            120000, 1280, 720, Json.encodeToString(listOf(PartSourceChapter("source", 1000, 6000, "Ollie", "skate", "ollie"))),
            renderSha256 = Digests.sha256(file.readBytes()).toHex(), hasMusic = false, notForU18 = false,
            visibility = "PRIVATE", createdAt = clock).also { db.partDao().upsert(it) }
    }
    private suspend fun run(id: String) {
        val row = assertNotNull(db.outboxDao().byId(id))
        publisher.run(row.toJob()) {}
        db.outboxDao().upsert(row.copy(state = "DONE"))
    }
    private suspend fun withdrawals() = db.outboxDao().runnable().filter { it.type == "UNPUBLISH_PART" }

    @Test fun `Friends encrypts both media and wraps to Kin plus self`() = runBlocking<Unit> {
        val local = saved()
        run(assertNotNull(publisher.share(local.id, Visibility.FRIENDS)))
        assertEquals(listOf(1059, 1059), sent.map { it.kind })
        assertEquals(setOf(kin.pubkeyHex, signer.pubkeyHex), sent.map { it.tagValue("p") }.toSet())
        val (rumor, author) = Nip59.unwrap(sent.first { it.tagValue("p") == kin.pubkeyHex }, kin)
        val wire = assertNotNull(SkativePart.parse(rumor, author))
        assertNull(wire.chapters.single().claimAddress)
        val key = assertNotNull(wire.key).keyHex.hexToBytes()
        assertContentEquals(File(local.filePath).readBytes(), ClipCrypto.decrypt(blobs.uploaded[0].second, key))
        assertContentEquals(File(local.posterPath!!).readBytes(), ClipCrypto.decrypt(blobs.uploaded[1].second, key))
        assertEquals("FRIENDS", db.partDao().byId(local.id)?.publishedTier)
        assertTrue(directory.resolve("cache").listFiles().orEmpty().isEmpty())
    }

    @Test fun `partial delivery retries reuse ciphertext and key with current Kin`() = runBlocking<Unit> {
        saved(); var refuse = true
        accept = { it.tagValue("p") != kin.pubkeyHex || !refuse }
        val job = assertNotNull(publisher.share("p1", Visibility.FRIENDS))
        assertFailsWith<IOException> { run(job) }
        val first = assertNotNull(db.partDao().byId("p1"))
        val replacement = KeyGen.randomSigner(); kinKeys = listOf(replacement.pubkeyHex); refuse = false
        sent.clear(); run(job)
        assertEquals(2, blobs.uploaded.size)
        assertEquals(first.contentKeyHex, db.partDao().byId("p1")?.contentKeyHex)
        assertEquals(setOf(replacement.pubkeyHex, signer.pubkeyHex), sent.map { it.tagValue("p") }.toSet())
    }

    @Test fun `Private withdraws Friends bytes and reshare gets a fresh key`() = runBlocking<Unit> {
        val local = saved(); run(assertNotNull(publisher.share("p1", Visibility.FRIENDS)))
        val first = assertNotNull(db.partDao().byId("p1")); sent.clear()
        assertNull(publisher.share("p1", Visibility.PRIVATE)); run(withdrawals().single().id)
        assertTrue(sent.all { it.kind == 1059 })
        assertEquals("p1", SkativePart.parseWithdrawal(Nip59.unwrap(sent.first { it.tagValue("p") == kin.pubkeyHex }, kin).first))
        assertTrue(first.blobHash in blobs.deleted && first.posterHash in blobs.deleted)
        assertNull(db.partDao().byId("p1")?.contentKeyHex)
        assertTrue(File(local.filePath).exists())
        run(assertNotNull(publisher.share("p1", Visibility.FRIENDS)))
        val second = assertNotNull(db.partDao().byId("p1"))
        assertNotEquals(first.contentKeyHex, second.contentKeyHex)
        assertNotEquals(first.blobHash, second.blobHash)
        assertTrue(second.lastEventAt > first.lastEventAt)
    }

    @Test fun `Public delete keeps every signed trace after local media is removed`() = runBlocking<Unit> {
        val local = saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        clock += 1000
        run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        val videos = sent.filter { it.kind in listOf(21, 22) }.map { it.id }
        val manifest = assertNotNull(db.partDao().byId("p1")).manifestEventId
        assertEquals(2, videos.size)
        publisher.delete("p1")
        assertNull(db.partDao().byId("p1")); assertFalse(File(local.filePath).exists())
        assertFalse(File(local.posterPath!!).exists())
        sent.clear(); run(withdrawals().single().id)
        val deletion = sent.single()
        assertEquals(5, deletion.kind)
        assertEquals((videos + manifest).toSet(), deletion.tags.filter { it[0] == "e" }.map { it[1] }.toSet())
        assertEquals(SkativePart.address(signer.pubkeyHex, "p1"), deletion.tagValue("a"))
        assertEquals(2, blobs.deleted.size)
    }

    @Test fun `narrowing during PUT captures pending hash and prevents any metadata escaping`() = runBlocking<Unit> {
        saved(); blobs.during = { if (it == "video/mp4") publisher.share("p1", Visibility.PRIVATE) }
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC)); run(job)
        assertTrue(sent.isEmpty()); assertNotNull(db.partDao().byId("p1")?.blobHash)
        run(withdrawals().single().id)
        assertNull(db.partDao().byId("p1")?.blobHash)
        assertTrue(blobs.deleted.isNotEmpty())
    }

    @Test fun `Lost PUT acknowledgement retries safely`() = runBlocking<Unit> {
        saved(poster = false); blobs.loseAck = true
        val job = assertNotNull(publisher.share("p1", Visibility.FRIENDS))
        assertFailsWith<IOException> { run(job) }
        val pending = assertNotNull(db.partDao().byId("p1")); assertFalse(pending.blobReady); assertNotNull(pending.contentKeyHex)
        // HEAD says the PUT finished: the same bytes and key go out, nothing is uploaded twice.
        blobs.loseAck = false; blobs.presence = BlobPresence.Present; run(job)
        assertEquals(1, blobs.uploaded.size); assertEquals(pending.contentKeyHex, db.partDao().byId("p1")?.contentKeyHex)
        assertEquals(2, sent.size)
    }

    @Test fun `interrupted upload on a server that withholds HEAD uploads again with a fresh key`() = runBlocking<Unit> {
        saved(poster = false); blobs.loseAck = true
        val job = assertNotNull(publisher.share("p1", Visibility.FRIENDS))
        assertFailsWith<IOException> { run(job) }
        val pending = assertNotNull(db.partDao().byId("p1"))
        blobs.loseAck = false; blobs.presence = BlobPresence.Unknown; run(job)
        val again = assertNotNull(db.partDao().byId("p1"))
        assertEquals(2, blobs.uploaded.size); assertNotEquals(pending.contentKeyHex, again.contentKeyHex)
        assertTrue(again.blobReady); assertEquals(2, sent.size)
        // The copy whose acknowledgement was lost is queued for removal.
        run(withdrawals().single().id)
        assertTrue(pending.blobHash in blobs.deleted)
    }

    @Test fun `poster upload failure retries poster without uploading accepted video`() = runBlocking<Unit> {
        saved(); blobs.failPoster = true
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC))
        assertFailsWith<IOException> { run(job) }; assertTrue(sent.isEmpty())
        blobs.failPoster = false; run(job)
        assertEquals(2, blobs.uploaded.size); assertEquals(2, sent.size)
    }

    @Test fun `preflight refusal corrupt saved render and changed owner never publish`() = runBlocking<Unit> {
        val local = saved(); blobs.refused = true
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC))
        assertFailsWith<BlossomRefused> { run(job) }; assertTrue(blobs.uploaded.isEmpty())
        blobs.refused = false; File(local.filePath).appendText("tampered")
        assertFailsWith<IOException> { run(job) }; assertTrue(sent.isEmpty())
        me.useSignet(kin, "bunker://${kin.pubkeyHex}?relay=wss://test")
        assertFailsWith<IOException> { run(job) }; assertTrue(sent.isEmpty())
    }

    @Test fun `policy closed before queued job sends no bytes or metadata`() = runBlocking<Unit> {
        saved(); val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC)); allowed = false
        assertFailsWith<IOException> { run(job) }; assertTrue(blobs.uploaded.isEmpty()); assertTrue(sent.isEmpty())
        assertFailsWith<IOException> { publisher.share("p1", Visibility.PUBLIC) }
    }

    @Test fun `Policy closes during upload and removes plaintext bytes`() = runBlocking<Unit> {
        saved(); blobs.during = { allowed = false; kotlinx.coroutines.delay(300) }
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC))
        assertFailsWith<IOException> { run(job) }
        assertTrue(sent.isEmpty()); assertTrue(blobs.deleted.isNotEmpty())
        assertNull(db.partDao().byId("p1")?.blobHash)
    }

    @Test fun `Policy closes during approval before metadata escapes`() = runBlocking<Unit> {
        saved()
        me.useSignet(object : Signer by signer {
            override suspend fun sign(unsigned: UnsignedEvent): NostrEvent {
                val signed = signer.sign(unsigned)
                if (unsigned.kind == SkativePart.KIND) allowed = false
                return signed
            }
        }, "bunker://${signer.pubkeyHex}?relay=wss://test")
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC))
        assertFailsWith<IOException> { run(job) }
        assertTrue(sent.isEmpty()); assertEquals(2, blobs.deleted.size)
        assertNull(db.partDao().byId("p1")?.blobHash)
    }

    @Test fun `failed withdrawal blocks a new audience until withdrawal is retried`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        publisher.share("p1", Visibility.PRIVATE)
        val withdrawal = withdrawals().single()
        db.outboxDao().upsert(withdrawal.copy(state = "FAILED"))
        val job = assertNotNull(publisher.share("p1", Visibility.FRIENDS)); sent.clear()
        assertFailsWith<IOException> { run(job) }; assertTrue(sent.isEmpty())
        run(withdrawal.id); sent.clear(); run(job)
        assertTrue(sent.all { it.kind == 1059 })
    }

    private suspend fun source(tier: Visibility, owner: Signer = signer, accepted: Boolean = true) {
        val hash = "a".repeat(64)
        val wire = SkativeClaim("source", "skate", "ollie", visibility = tier, clipHash = hash,
            urls = listOf("https://blossom.test/$hash"))
        val rumor = wire.toUnsigned(100).let { if (tier == Visibility.FRIENDS)
            it.copy(content = ClipCrypto.ClipKey(hash, "b".repeat(64)).toJson().toString()) else it }
        val text = if (tier == Visibility.FRIENDS) rumor.toRumorJson(owner.pubkeyHex).toString() else owner.sign(rumor).toJson().toString()
        db.claimDao().upsert(ClaimEntity("source", "skate", "ollie", "flat", "", "skate|ollie|flat|", "Ollie",
            "source-clip", "session", 1, 1, if (accepted) 100 else null, tier.name, null, null, null, "LANDED", nostrEventJson = text))
    }

    @Test fun `Chapter links require accepted same-owner source at the right tier`() = runBlocking<Unit> {
        val row = saved()
        source(Visibility.PUBLIC)
        assertEquals("30580:${signer.pubkeyHex}:source", publisher.chaptersFor(row, Visibility.PUBLIC).single().claimAddress)
        assertTrue(publisher.chaptersFor(row, Visibility.PUBLIC).single().claimPublic)
        source(Visibility.PUBLIC, kin)
        assertNull(publisher.chaptersFor(row, Visibility.FRIENDS).single().claimAddress)
        source(Visibility.PUBLIC, accepted = false)
        assertNull(publisher.chaptersFor(row, Visibility.PUBLIC).single().claimAddress)
        source(Visibility.FRIENDS)
        assertNull(publisher.chaptersFor(row, Visibility.PUBLIC).single().claimAddress)
        assertEquals("30580:${signer.pubkeyHex}:source", publisher.chaptersFor(row, Visibility.FRIENDS).single().claimAddress)
        assertFalse(publisher.chaptersFor(row, Visibility.FRIENDS).single().claimPublic)
        run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        assertEquals("FRIENDS", db.claimPublicationDao().byId("source")?.visibility)
        publisher.delete("p1"); run(withdrawals().single().id)
        assertNotNull(db.claimDao().byId("source"))
    }

    @Test fun `shared blob owned by another part is preserved on Delete`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        val first = assertNotNull(db.partDao().byId("p1")); saved("p2")
        db.partDao().upsert(assertNotNull(db.partDao().byId("p2")).copy(blobHash = first.blobHash, posterHash = first.posterHash))
        publisher.delete("p1"); run(withdrawals().single().id)
        assertTrue(blobs.deleted.isEmpty()); assertNotNull(db.partDao().byId("p2"))
    }

    private suspend fun flagSource() {
        db.claimDao().upsert(assertNotNull(db.claimDao().byId("source")).claim.copy(notForU18 = true))
    }
    private fun manifestOf(event: NostrEvent) = assertNotNull(SkativePart.parse(event))

    @Test fun `a flagged source locks the part's under-18 flag and the share cannot clear it`() = runBlocking<Unit> {
        saved(); source(Visibility.PUBLIC); flagSource()
        assertTrue(publisher.u18Locked(assertNotNull(db.partDao().byId("p1"))))
        run(assertNotNull(publisher.share("p1", Visibility.PUBLIC, notForU18 = false)))
        assertTrue(assertNotNull(db.partDao().byId("p1")).notForU18)
        assertTrue(manifestOf(sent.first { it.kind == SkativePart.KIND }).notForU18)
    }

    @Test fun `parts with no flagged source keep a free choice`() = runBlocking<Unit> {
        saved(); source(Visibility.PUBLIC)
        assertFalse(publisher.u18Locked(assertNotNull(db.partDao().byId("p1"))))
        run(assertNotNull(publisher.share("p1", Visibility.PUBLIC, notForU18 = false)))
        assertFalse(assertNotNull(db.partDao().byId("p1")).notForU18)
        clock += 1000
        run(assertNotNull(publisher.share("p1", Visibility.PUBLIC, notForU18 = true)))
        assertTrue(assertNotNull(db.partDao().byId("p1")).notForU18)
        // A source that is gone cannot be asked: the part's saved flag stands only if it was set.
        val local = assertNotNull(db.partDao().byId("p1"))
        db.claimDao().delete("source")
        assertTrue(publisher.u18Locked(local))
        assertFalse(publisher.u18Locked(local.copy(notForU18 = false)))
    }

    @Test fun `confirming the audience already being sent is a no-op`() = runBlocking<Unit> {
        saved()
        val job = assertNotNull(publisher.share("p1", Visibility.FRIENDS))
        val revision = assertNotNull(db.partDao().byId("p1")).revision
        assertEquals(job, publisher.share("p1", Visibility.FRIENDS))
        assertEquals(revision, assertNotNull(db.partDao().byId("p1")).revision)
        assertEquals(1, db.outboxDao().forClaim("p1").count { it.type == "PUBLISH_PART" })
        assertTrue(withdrawals().isEmpty())
        // A different audience, or a changed under-18 flag, is a real change.
        assertNotEquals(job, publisher.share("p1", Visibility.FRIENDS, notForU18 = true))
    }

    @Test fun `a re-share after a withdrawal is later than the deletion request`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        publisher.share("p1", Visibility.PRIVATE)
        clock += 5_000_000
        sent.clear(); run(withdrawals().single().id)
        val deletion = sent.single { it.kind == 5 }
        assertTrue(assertNotNull(db.partDao().byId("p1")).lastEventAt >= deletion.createdAt)
        sent.clear(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        assertTrue(sent.first { it.kind == SkativePart.KIND }.createdAt > deletion.createdAt)
    }

    @Test fun `Delete puts a failed withdrawal back and a deleted part's withdrawal keeps retrying`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        publisher.share("p1", Visibility.PRIVATE)
        val failed = withdrawals().single()
        db.outboxDao().upsert(failed.copy(state = "FAILED", attempts = 5, lastError = "relay said no"))
        publisher.delete("p1")
        val revived = assertNotNull(db.outboxDao().byId(failed.id))
        assertEquals("PENDING", revived.state); assertEquals(0, revived.attempts)
        // The part is gone, so no screen can retry: a failing withdrawal waits like a missing network, not FAILED.
        accept = { false }
        assertFailsWith<NoNetworkYet> { publisher.run(assertNotNull(db.outboxDao().byId(failed.id)).toJob()) {} }
        // After a month it gives up as any other job does.
        clock += 31L * 24 * 60 * 60 * 1000
        val failure = assertFailsWith<IOException> { publisher.run(assertNotNull(db.outboxDao().byId(failed.id)).toJob()) {} }
        assertFalse(failure is NoNetworkYet)
    }

    @Test fun `a live part's failing withdrawal still fails normally so its screen can retry it`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        publisher.share("p1", Visibility.PRIVATE)
        accept = { false }
        val failure = assertFailsWith<IOException> { publisher.run(withdrawals().single().toJob()) {} }
        assertFalse(failure is NoNetworkYet)
    }

    @Test fun `a source flagged after the share was queued flags the part when the job runs`() = runBlocking<Unit> {
        saved(); source(Visibility.PUBLIC)
        val job = assertNotNull(publisher.share("p1", Visibility.PUBLIC))
        assertFalse(assertNotNull(db.partDao().byId("p1")).notForU18)
        flagSource()
        run(job)
        assertTrue(assertNotNull(db.partDao().byId("p1")).notForU18)
        assertTrue(manifestOf(sent.first { it.kind == SkativePart.KIND }).notForU18)
    }

    @Test fun `Delete queues one withdrawal even when a failed one is revived`() = runBlocking<Unit> {
        saved(); run(assertNotNull(publisher.share("p1", Visibility.PUBLIC)))
        publisher.share("p1", Visibility.PRIVATE)
        db.outboxDao().upsert(withdrawals().single().let { it.copy(state = "FAILED", attempts = 5) })
        publisher.delete("p1")
        assertEquals(1, withdrawals().size)
    }
}
