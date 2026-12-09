package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.RemoteStickerCache
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class PartIngestTest : RoomTest() {
    private val author = KeyGen.randomSigner()
    private val other = KeyGen.randomSigner()
    private val directory = Files.createTempDirectory("parts-ingest").toFile()
    private var clock = 1_800_000_000_000L
    private val intake by lazy { PartIngest(db, directory) { clock } }
    private val address get() = SkativePart.address(author.pubkeyHex, "p1")
    private val hash = "a".repeat(64)
    private val key = "b".repeat(64)
    private fun part(id: String = "p1", tier: Visibility = Visibility.FRIENDS) = SkativePart(id, "Part", "skate", tier,
        Nip71Video.Imeta("https://blossom.test/$hash", "video/mp4", hash, "https://blossom.test/${"c".repeat(64)}", durationSeconds = 120.0),
        listOf(PartChapter(1000, 6000, "Ollie", "skate", "ollie")), notForU18 = true,
        key = if (tier == Visibility.FRIENDS) ClipCrypto.ClipKey(hash, key) else null)
    @AfterTest fun cleanup() { directory.deleteRecursively() }
    private suspend fun receive(at: Long, id: String = "p1") = intake.receive(part(id).toUnsigned(at), author.pubkeyHex)

    @Test fun `authenticated withdrawal evicts video poster partial files and keeps tombstone`() = runBlocking<Unit> {
        assertTrue(receive(100))
        val row = assertNotNull(db.remotePartDao().byAddress(address))
        assertTrue(row.toFeedItem().isPart); assertTrue(row.toFeedItem().contentWarningU18)
        val cacheKey = row.toFeedItem().cacheKey
        val sticker = assertNotNull(RemoteStickerCache.keyFor(row.imageUrl, key))
        val files = listOf("$cacheKey.mp4", "$cacheKey.blob", "$cacheKey.mp4.part", "$cacheKey.blob.part",
            "$sticker-sticker.jpg", "$sticker-sticker.blob", "$sticker-sticker.blob.part")
            .map { directory.resolve(it).apply { writeText("cached") } }
        assertFalse(intake.withdraw(address, other.pubkeyHex, 101)); assertNotNull(db.remotePartDao().byAddress(address))
        assertTrue(intake.withdraw(address, author.pubkeyHex, 101)); assertNull(db.remotePartDao().byAddress(address))
        assertTrue(files.none { it.exists() }); assertEquals(101, db.remoteWithdrawalDao().byAddress(author.pubkeyHex, address)?.withdrawnAt?.toInt())
        assertFalse(receive(100)); assertFalse(receive(101)); assertTrue(receive(102))
        assertNull(db.remoteWithdrawalDao().byAddress(author.pubkeyHex, address))
    }

    @Test fun `withdrawal before arrival blocks replay held share wins tie and canonicalises owner`() = runBlocking<Unit> {
        intake.withdraw("30598:${author.pubkeyHex.uppercase()}:p1", author.pubkeyHex.uppercase(), 100)
        assertFalse(receive(99)); assertFalse(receive(100)); assertTrue(receive(101))
        intake.withdraw(address, author.pubkeyHex, 101)
        assertNotNull(db.remotePartDao().byAddress(address))
        intake.withdraw(address, author.pubkeyHex, 99)
        assertEquals(101, db.remoteWithdrawalDao().byAddress(author.pubkeyHex, address)?.withdrawnAt?.toInt())
        assertFalse(intake.withdraw("30580:${author.pubkeyHex}:p1", author.pubkeyHex, 200))
    }

    @Test fun `public proof cannot be manufactured from Friends or unsigned public metadata`() = runBlocking<Unit> {
        assertFalse(intake.receive(part().toUnsigned(100), author.pubkeyHex, "event"))
        assertFalse(intake.receive(part(tier = Visibility.PUBLIC).toUnsigned(100), author.pubkeyHex))
        assertTrue(intake.receive(part(tier = Visibility.PUBLIC).toUnsigned(100), author.pubkeyHex, "event", "signed"))
        val row = assertNotNull(db.remotePartDao().byAddress(address)); assertTrue(row.arrivedPublic); assertNull(row.contentKeyHex)
        db.remotePartDao().upsert(row.copy(arrivedPublic = false))
        assertTrue(intake.receive(part(tier = Visibility.PUBLIC).toUnsigned(100), author.pubkeyHex, "event", "signed"))
        assertTrue(assertNotNull(db.remotePartDao().byAddress(address)).arrivedPublic)
    }

    @Test fun `newer metadata replaces cache older metadata and future timestamps are refused`() = runBlocking<Unit> {
        assertTrue(receive(100)); val cached = directory.resolve("${assertNotNull(db.remotePartDao().byAddress(address)).toFeedItem().cacheKey}.mp4").apply { writeText("old") }
        val next = part().copy(video = part().video.copy(sha256 = "d".repeat(64)), key = ClipCrypto.ClipKey("d".repeat(64), key))
        assertTrue(intake.receive(next.toUnsigned(102), author.pubkeyHex)); assertFalse(cached.exists())
        assertFalse(receive(101)); assertFalse(receive(clock / 1000 + 86401))
        assertEquals("d".repeat(64), db.remotePartDao().byAddress(address)?.clipHash)
    }

    @Test fun `part rows and withdrawal history are bounded and skew capped`() = runBlocking<Unit> {
        for (i in 0..100) assertTrue(receive(100L + i, "p$i"))
        assertEquals(100, db.remotePartDao().all().size)
        intake.withdraw(address, author.pubkeyHex, Long.MAX_VALUE)
        assertEquals(clock / 1000 + 86400, db.remoteWithdrawalDao().byAddress(author.pubkeyHex, address)?.withdrawnAt)
        for (i in 0..200) { clock += 1000; intake.withdraw(SkativePart.address(author.pubkeyHex, "w$i"), author.pubkeyHex, clock / 1000) }
        assertNull(db.remoteWithdrawalDao().byAddress(author.pubkeyHex, address))
        clock += 31L * 86400 * 1000; intake.withdraw(address, author.pubkeyHex, clock / 1000)
        assertEquals(1, db.remoteWithdrawalDao().all().size)
    }
}
