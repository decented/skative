package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire for an uploaded tutorial (kind 30596) and its withdrawal, §29a. */
class TutorialVideoTest {

    private val uploader = KeyGen.randomSigner()
    private val hash = "ab".repeat(32)
    private val clipKey = ClipCrypto.ClipKey(blobHash = hash, keyHex = "cd".repeat(32))

    private fun video() = TutorialVideo(
        id = "row-1",
        title = "How to ollie, properly",
        sport = "skate",
        trick = "ollie",
        context = "flat",
        modifiers = listOf("fakie", "switch"),
        url = "https://blossom.example.com/$hash",
        key = clipKey,
        durationSeconds = 95,
        width = 720,
        height = 1280,
        contentWarningU18 = true,
    )

    private fun parse(tags: List<List<String>>, content: String = clipKey.toJson().toString()) =
        TutorialVideo.parse(UnsignedEvent(kind = TutorialVideo.KIND, tags = tags, content = content))

    private fun replacing(name: String, value: String) = video().toTags().map { if (it[0] == name) listOf(name, value) else it }

    // ---- round trip ----------------------------------------------------------------

    @Test
    fun `a tutorial round-trips through its rumor`() {
        val original = video()
        val rumor = original.toUnsigned(1_757_000_000L)

        assertEquals(original, assertNotNull(TutorialVideo.parse(rumor)))
        assertEquals(30596, TutorialVideo.KIND)
        assertEquals(1_757_000_000L, rumor.createdAt)
        assertEquals(clipKey, ClipCrypto.ClipKey.parse(rumor.content), "the content is the clip key")
    }

    @Test
    fun `a tutorial round-trips through a signed event too`() {
        val rumor = video().toUnsigned(1_757_000_000L)
        val event = NostrEvent(
            id = "0".repeat(64), pubkey = uploader.pubkeyHex, createdAt = rumor.createdAt,
            kind = rumor.kind, tags = rumor.tags, content = rumor.content, sig = "0".repeat(128),
        )

        assertEquals(video(), TutorialVideo.parse(event))
    }

    @Test
    fun `the tags come in the planned order, with the client last`() {
        assertEquals(
            listOf(
                listOf("d", "row-1"),
                listOf("title", "How to ollie, properly"),
                listOf("sport", "skate"),
                listOf("trick", "ollie"),
                listOf("context", "flat"),
                listOf("m", "fakie"),
                listOf("m", "switch"),
                listOf("url", "https://blossom.example.com/$hash"),
                listOf("x", hash),
                listOf("duration", "95"),
                listOf("dim", "720x1280"),
                listOf("content-warning", "u18"),
                listOf("client", "skative"),
            ),
            video().toTags(),
        )
    }

    @Test
    fun `the optional tags are left out when there is nothing to say`() {
        val bare = video().copy(context = null, modifiers = emptyList(), width = null, height = null, contentWarningU18 = false)
        val tags = bare.toTags()

        for (name in listOf("context", "m", "dim", "content-warning")) assertTrue(tags.none { it[0] == name }, name)
        assertEquals(bare, assertNotNull(TutorialVideo.parse(bare.toUnsigned())))
    }

    @Test
    fun `the address is the tutorial's key`() {
        assertEquals("30596:${uploader.pubkeyHex}:row-1", video().address(uploader.pubkeyHex.uppercase()))
    }

    @Test
    fun `a malformed dim is dropped, not a refusal`() {
        for (bad in listOf("720", "0x0", "ax1", "720x1280x3", "123456x1")) {
            val parsed = assertNotNull(parse(replacing("dim", bad)), bad)
            assertNull(parsed.width, bad)
            assertNull(parsed.height, bad)
        }
    }

    // ---- withdrawal ----------------------------------------------------------------

    @Test
    fun `a withdrawal is the same kind with the same d and nothing else`() {
        val rumor = TutorialVideo.withdrawal("row-1").toUnsigned(1_757_000_001L)

        assertEquals(30596, rumor.kind)
        assertEquals(
            listOf(listOf("d", "row-1"), listOf("deleted", "1"), listOf("client", "skative")),
            rumor.tags,
        )
        assertEquals("", rumor.content)
        val parsed = assertNotNull(TutorialVideo.parse(rumor))
        assertTrue(parsed.deleted)
        assertEquals("row-1", parsed.id)
        assertNull(parsed.key)
        assertEquals("", parsed.url)
    }

    @Test
    fun `a share is not a withdrawal, and deleted with any value but 1 is a share`() {
        assertFalse(assertNotNull(TutorialVideo.parse(video().toUnsigned())).deleted)
        assertFalse(assertNotNull(parse(video().toTags() + listOf(listOf("deleted", "0")))).deleted)
    }

    @Test
    fun `a withdrawal with no d, or a d that is too long, is nothing`() {
        assertNull(parse(listOf(listOf("deleted", "1")), ""))
        assertNull(parse(listOf(listOf("d", "x".repeat(65)), listOf("deleted", "1")), ""))
    }

    // ---- refusals ------------------------------------------------------------------

    @Test
    fun `a url that is not https is refused`() {
        assertNull(parse(replacing("url", "http://blossom.example.com/$hash")))
        assertNull(parse(replacing("url", "ftp://blossom.example.com/$hash")))
        assertNull(parse(replacing("url", "javascript:alert(1)")))
        assertNull(parse(replacing("url", "blossom.example.com/$hash")))
    }

    @Test
    fun `a url over 200 characters is refused`() {
        assertNotNull(parse(replacing("url", "https://b.example.com/" + "x".repeat(178))), "exactly 200")
        assertNull(parse(replacing("url", "https://b.example.com/" + "x".repeat(179))))
    }

    @Test
    fun `an x that is not 64 hex characters is refused`() {
        assertNull(parse(replacing("x", "ab".repeat(31))))
        assertNull(parse(replacing("x", "ab".repeat(33))))
        assertNull(parse(replacing("x", "zz".repeat(32))))
        assertNull(parse(replacing("x", "")))
    }

    @Test
    fun `a clip key that does not parse is refused`() {
        assertNull(parse(video().toTags(), content = ""))
        assertNull(parse(video().toTags(), content = "not json"))
        assertNull(parse(video().toTags(), content = "[]"))
        assertNull(parse(video().toTags(), content = """{"x":"$hash"}"""), "no key")
        assertNull(parse(video().toTags(), content = """{"x":"$hash","key":"short"}"""))
    }

    @Test
    fun `a clip key whose x disagrees with the tag is refused`() {
        val other = clipKey.copy(blobHash = "ef".repeat(32))

        assertNull(parse(video().toTags(), content = other.toJson().toString()))
        assertNull(parse(replacing("x", "ef".repeat(32))), "and the other way round")
    }

    @Test
    fun `an upper-case x that names the same blob is accepted`() {
        assertEquals(hash, assertNotNull(parse(replacing("x", hash.uppercase()))).blobHash)
    }

    @Test
    fun `a duration outside 1 to 180 seconds is refused`() {
        for (bad in listOf("0", "-1", "181", "9999", "12345678901", "1.5", "ninety", "")) {
            assertNull(parse(replacing("duration", bad)), "duration $bad")
        }
        assertEquals(1, assertNotNull(parse(replacing("duration", "1"))).durationSeconds)
        assertEquals(180, assertNotNull(parse(replacing("duration", "180"))).durationSeconds)
        assertNull(parse(video().toTags().filterNot { it[0] == "duration" }), "and none at all")
    }

    @Test
    fun `a title that is empty after tidying is refused`() {
        assertNull(parse(replacing("title", "")))
        assertNull(parse(replacing("title", "   \n\t ")))
        assertNull(parse(replacing("title", "​‮﻿")), "format characters only")
        assertNull(parse(video().toTags().filterNot { it[0] == "title" }), "and none at all")
    }

    @Test
    fun `a title is tidied and cut on parse`() {
        assertEquals("a b c", assertNotNull(parse(replacing("title", "  a\n\nb\t\tc  "))).title)
        assertEquals(120, assertNotNull(parse(replacing("title", "x".repeat(500)))).title.length)
    }

    @Test
    fun `anything TrickSuggestion sane refuses is refused`() {
        val base = video().toTags()

        assertNull(parse(replacing("d", "x".repeat(65))), "an id is at most 64 characters")
        assertNull(parse(replacing("d", "a,b")))
        assertNull(parse(replacing("sport", "x".repeat(65))))
        assertNull(parse(replacing("trick", "x".repeat(65))))
        assertNull(parse(replacing("trick", "a,b")), "a comma is the storage separator")
        assertNull(parse(replacing("context", "a|b")), "and so is a bar")
        assertNull(parse(base + (1..7).map { listOf("m", "mod$it") }), "two plus seven modifiers is over 8")
        assertNull(parse(base + listOf(listOf("m", "a,b"))))
        assertNotNull(parse(base))
    }

    @Test
    fun `missing tags give null, never a throw`() {
        for (tag in listOf("d", "url", "x", "sport", "trick", "duration", "title")) {
            assertNull(parse(video().toTags().filterNot { it[0] == tag }), "without $tag")
        }
        assertNull(parse(emptyList()))
        assertNull(parse(listOf(listOf("d"))))
        assertNull(parse(listOf(listOf("d", "x"), listOf("url"))))
    }

    @Test
    fun `another kind is not a tutorial video`() {
        assertNull(TutorialVideo.parse(UnsignedEvent(kind = TutorialLink.KIND, tags = video().toTags(), content = clipKey.toJson().toString())))
        assertNull(TutorialLink.parse(video().toUnsigned()))
    }

    // ---- building ------------------------------------------------------------------

    @Test
    fun `building one from nothing is refused`() {
        for (bad in listOf(
            { video().copy(id = "").toTags() },
            { video().copy(url = "").toTags() },
            { video().copy(sport = "").toTags() },
            { video().copy(trick = "").toTags() },
            { video().copy(key = null).toTags() },
            { video().copy(title = " ​ ").toTags() },
            { video().copy(durationSeconds = 0).toTags() },
            { video().copy(durationSeconds = 181).toTags() },
            { video().copy(height = null).toTags() },
        )) {
            assertTrue(runCatching { bad() }.isFailure)
        }
    }
}
