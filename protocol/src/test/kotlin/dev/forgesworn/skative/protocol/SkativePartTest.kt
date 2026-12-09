package dev.forgesworn.skative.protocol

import kotlinx.coroutines.runBlocking
import kotlin.test.*

class SkativePartTest {
    private val signer = KeyGen.randomSigner()
    private val hash = "a".repeat(64)
    private fun part(tier: Visibility = Visibility.PUBLIC) = SkativePart(
        "part-1", "First part", "skate", tier,
        Nip71Video.Imeta("https://blossom.test/$hash", "video/mp4", hash, durationSeconds = 120.0),
        listOf(PartChapter(1000, 6000, "Ollie", "skate", "ollie")), hasMusic = true, notForU18 = true,
        key = if (tier == Visibility.FRIENDS) ClipCrypto.ClipKey(hash, "b".repeat(64)) else null,
    )

    @Test fun `public manifest and standalone NIP71 retain chapters music and warning`() = runBlocking<Unit> {
        val p = part().copy(chapters = listOf(PartChapter(1000, 6000, "Ollie", "skate", "ollie", "30580:${signer.pubkeyHex}:c1", true)))
        assertEquals(p, SkativePart.parse(signer.sign(p.toUnsigned(100))))
        val event = signer.sign(p.publicVideo(signer.pubkeyHex, 101))
        assertEquals(p.chapters, SkativePart.chaptersOfVideo(event))
        assertEquals(SkativePart.address(signer.pubkeyHex, p.id), Nip71Video.parse(event)?.claimAddress)
        assertTrue(assertNotNull(Nip71Video.parse(event)).contentWarningU18)
    }

    @Test fun `friends manifest is accepted only as authenticated rumor and carries ciphertext key`() = runBlocking<Unit> {
        val p = part(Visibility.FRIENDS)
        assertEquals(p, SkativePart.parse(p.toUnsigned(100), signer.pubkeyHex))
        assertNull(SkativePart.parse(signer.sign(p.toUnsigned(100))))
        assertNull(SkativePart.parse(p.copy(key = null).toUnsigned(100), signer.pubkeyHex))
        assertNull(SkativePart.parse(p.copy(key = ClipCrypto.ClipKey("c".repeat(64), "b".repeat(64))).toUnsigned(100), signer.pubkeyHex))
        assertFailsWith<IllegalArgumentException> { p.publicVideo(signer.pubkeyHex, 101) }
    }

    @Test fun `private and public keys or private links cannot enter open part metadata`() = runBlocking<Unit> {
        assertNull(SkativePart.parse(part(Visibility.PRIVATE).toUnsigned(100), signer.pubkeyHex))
        assertNull(SkativePart.parse(part().copy(key = ClipCrypto.ClipKey(hash, "b".repeat(64))).toUnsigned(100), signer.pubkeyHex))
        val p = part().copy(chapters = listOf(PartChapter(0, 5000, "Ollie", "skate", "ollie", "30580:${signer.pubkeyHex}:private")))
        assertNull(SkativePart.parse(p.toUnsigned(100), signer.pubkeyHex))
        assertTrue(SkativePart.chaptersOfVideo(signer.sign(p.publicVideo(signer.pubkeyHex, 101))).isEmpty())
    }

    @Test fun `foreign source links malformed coordinates and unordered chapters are refused`() {
        val base = part().chapters.single()
        val bad = listOf(base.copy(claimAddress = "30580:${KeyGen.randomSigner().pubkeyHex}:c1", claimPublic = true),
            base.copy(claimAddress = "30598:${signer.pubkeyHex}:c1", claimPublic = true), base.copy(trickId = "../ollie"),
            base.copy(startMs = -1), base.copy(endMs = 0), base.copy(endMs = 122000), base.copy(label = ""))
        for (chapter in bad) assertNull(SkativePart.parse(part().copy(chapters = listOf(chapter)).toUnsigned(100), signer.pubkeyHex))
        assertNull(SkativePart.parse(part().copy(chapters = listOf(base, base.copy(startMs = 500))).toUnsigned(100), signer.pubkeyHex))
        assertTrue(SkativePart.decodeChapters("[]").isEmpty())
        assertTrue(SkativePart.decodeChapters("invalid").isEmpty())
        assertNull(SkativePart.parseAddress("30598:${signer.pubkeyHex}:../part"))
    }

    @Test fun `future format invalid hashes insecure media and invalid durations are refused`() {
        val event = part().toUnsigned(100)
        assertNull(SkativePart.parse(event.copy(content = event.content.replace("\"version\":1", "\"version\":2")), signer.pubkeyHex))
        for (video in listOf(part().video.copy(url = "http://blossom.test/a"), part().video.copy(sha256 = "bad"),
            part().video.copy(durationSeconds = -1.0))) {
            assertNull(SkativePart.parse(part().copy(video = video).toUnsigned(100), signer.pubkeyHex))
        }
        assertTrue(SkativePart.decodeChapters(" ".repeat(48001)).isEmpty())
    }

    @Test fun `withdrawal is intentionally not a playable part and preserves safe identity`() {
        val deletion = SkativePart.withdrawal("part-1", 100)
        assertEquals("part-1", SkativePart.parseWithdrawal(deletion))
        assertNull(SkativePart.parse(deletion, signer.pubkeyHex))
        assertNull(SkativeClaim.parse(deletion))
        assertNull(SkativePart.parseWithdrawal(SkativePart.withdrawal("../part", 100)))
        assertEquals(signer.pubkeyHex to "part-1", SkativePart.parseAddress("30598:${signer.pubkeyHex.uppercase()}:part-1"))
    }
}
