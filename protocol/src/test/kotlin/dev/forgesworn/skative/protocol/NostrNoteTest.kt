package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NostrNoteTest {
    private val author = "a".repeat(64)
    private val hash = "b".repeat(64)
    private val url = "https://blossom.test/$hash"
    private val address = "30580:$author:clip-1"

    private fun video(sport: String = "skate", outcome: ClaimOutcome = ClaimOutcome.LANDED, warning: Boolean = false) = Nip71Video.fromClaim(
        sport = sport, label = "Kickflip on Stair set", videoUrl = url, sha256 = hash,
        imageUrl = "https://blossom.test/sticker", width = 1080, height = 1920,
        durationSeconds = 4.125, outcome = outcome, claimAddress = address, createdAt = 100,
        contentWarningU18 = warning,
    )

    @Test fun `content includes label outcome Blossom URL and hashtags`() {
        val note = NostrNote.fromClaim(video(), ClaimOutcome.LANDED, 101)
        assertEquals(1, note.kind)
        assertEquals(101L, note.createdAt)
        assertEquals("Kickflip on Stair set, landed\n\n$url\n\n#skative #skateboarding", note.content)
        assertTrue(listOf("a", address) in note.tags)
        assertTrue(listOf("client", "skative") in note.tags)
    }

    @Test fun `every outcome and sport uses the video vocabulary`() {
        for (outcome in ClaimOutcome.entries) {
            for (sport in listOf("skate", "scooter", "bmx")) {
                val video = video(sport, outcome)
                val note = NostrNote.fromClaim(video, outcome, 100)
                assertTrue(note.content.startsWith("${video.title}, ${outcome.tagValue}\n\n"))
                assertEquals(video.toTags().filter { it[0] == "t" }, note.tags.filter { it[0] == "t" })
                assertEquals(video.hashtags.joinToString(" ") { "#$it" }, note.content.substringAfterLast("\n\n"))
            }
        }
    }

    @Test fun `imeta is byte for byte the NIP-71 variant`() {
        val video = video()
        assertEquals(video.toTags().filter { it[0] == "imeta" }, NostrNote.fromClaim(video, ClaimOutcome.LANDED, 100).tags.filter { it[0] == "imeta" })
        val imeta = NostrNote.fromClaim(video, ClaimOutcome.LANDED, 100).tags.first { it[0] == "imeta" }
        assertTrue("m video/mp4" in imeta); assertTrue("x $hash" in imeta)
        assertTrue("dim 1080x1920" in imeta); assertTrue("duration 4.125" in imeta)
    }

    @Test fun `brand and participant p tags never notify anyone from the note`() {
        val video = video().copy(participants = listOf(author), brandIds = listOf("vans"), brandNames = mapOf("vans" to "Vans"))
        val note = NostrNote.fromClaim(video, ClaimOutcome.LANDED, 100)
        assertTrue(note.tags.all { it[0] in setOf("imeta", "t", "a", "client", "content-warning") })
        assertFalse(note.tags.any { it[0] in setOf("p", "g", "spot", "spotname", "location") })
        assertFalse(note.content.contains("Vans"))
    }

    @Test fun `not for under-18s carries the same content warning`() {
        val tag = listOf("content-warning", "u18")
        assertTrue(tag in NostrNote.fromClaim(video(warning = true), ClaimOutcome.LANDED, 100).tags)
        assertFalse(tag in NostrNote.fromClaim(video(), ClaimOutcome.LANDED, 100).tags)
    }
}
