package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire for a shared tutorial link (kind 30593) and its withdrawal, §32. */
class TutorialLinkTest {

    private val saver = KeyGen.randomSigner()

    private fun link() = TutorialLink(
        id = "row-1",
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90",
        title = "How to ollie, properly",
        sport = "skate",
        trick = "ollie",
        context = "flat",
        modifiers = listOf("fakie", "switch"),
    )

    private fun parse(tags: List<List<String>>) = TutorialLink.parse(UnsignedEvent(kind = TutorialLink.KIND, tags = tags))

    @Test
    fun `a link round-trips through its rumor`() {
        val original = link()
        val rumor = original.toUnsigned(1_757_000_000L)

        assertEquals(original, assertNotNull(TutorialLink.parse(rumor)))
        assertEquals(30593, TutorialLink.KIND)
        assertEquals(1_757_000_000L, rumor.createdAt)
        assertEquals("", rumor.content)
    }

    @Test
    fun `a link round-trips through a signed event too`() {
        val rumor = link().toUnsigned(1_757_000_000L)
        val event = NostrEvent(
            id = "0".repeat(64), pubkey = saver.pubkeyHex, createdAt = rumor.createdAt,
            kind = rumor.kind, tags = rumor.tags, content = rumor.content, sig = "0".repeat(128),
        )

        assertEquals(link(), TutorialLink.parse(event))
    }

    @Test
    fun `a link names its variant in plain tags, with the client last`() {
        val tags = link().toTags()

        assertEquals(listOf("d", "row-1"), tags.first())
        assertTrue(listOf("url", "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90") in tags)
        assertTrue(listOf("title", "How to ollie, properly") in tags)
        assertTrue(listOf("sport", "skate") in tags)
        assertTrue(listOf("trick", "ollie") in tags)
        assertTrue(listOf("context", "flat") in tags)
        assertEquals(2, tags.count { it[0] == "m" }, "modifiers are m tags, as on a claim")
        assertEquals(listOf("client", "skative"), tags.last())
    }

    @Test
    fun `no context and no modifiers is a flat bare variant`() {
        val bare = TutorialLink(id = "r", url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "t", sport = "bmx", trick = "bunnyhop")
        val parsed = assertNotNull(TutorialLink.parse(bare.toUnsigned()))

        assertNull(parsed.context)
        assertEquals(emptyList(), parsed.modifiers)
    }

    // ---- withdrawal -----------------------------------------------------------------

    @Test
    fun `a withdrawal is the same kind with the same d and nothing else`() {
        val rumor = TutorialLink.withdrawal("row-1").toUnsigned(1_757_000_001L)

        assertEquals(30593, rumor.kind)
        assertEquals(
            listOf(listOf("d", "row-1"), listOf("deleted", "1"), listOf("client", "skative")),
            rumor.tags,
        )
        val parsed = assertNotNull(TutorialLink.parse(rumor))
        assertTrue(parsed.deleted)
        assertEquals("row-1", parsed.id)
        assertEquals("", parsed.url)
    }

    @Test
    fun `a share is not a withdrawal`() {
        assertFalse(assertNotNull(TutorialLink.parse(link().toUnsigned())).deleted)
    }

    @Test
    fun `a withdrawal with no d is nothing`() {
        assertNull(parse(listOf(listOf("deleted", "1"))))
        assertNull(parse(listOf(listOf("d", "x".repeat(65)), listOf("deleted", "1"))))
    }

    @Test
    fun `deleted with any value but 1 is a share`() {
        val tags = link().toTags() + listOf(listOf("deleted", "0"))
        assertFalse(assertNotNull(parse(tags)).deleted)
    }

    // ---- junk -----------------------------------------------------------------------

    @Test
    fun `missing tags give null, never a throw`() {
        for (tag in listOf("d", "url", "sport", "trick")) {
            assertNull(parse(link().toTags().filterNot { it[0] == tag }), "without $tag")
        }
        assertNull(parse(emptyList()))
        assertNull(parse(listOf(listOf("d"))))
        assertNull(parse(listOf(listOf("d", "x"), listOf("url"))))
    }

    @Test
    fun `another kind is not a tutorial link`() {
        assertNull(TutorialLink.parse(UnsignedEvent(kind = 30590, tags = link().toTags())))
        assertNull(TrickSuggestion.parse(link().toUnsigned()))
    }

    @Test
    fun `input from another phone is bounded`() {
        val base = link().toTags()
        fun replacing(name: String, value: String) = base.map { if (it[0] == name) listOf(name, value) else it }

        assertNotNull(parse(base))
        assertNull(parse(replacing("d", "x".repeat(65))), "an id is at most 64 characters")
        assertNull(parse(replacing("trick", "x".repeat(65))))
        assertNull(parse(replacing("context", "x".repeat(65))))
        assertNull(parse(replacing("trick", "a,b")), "a comma is the storage separator")
        assertNull(parse(replacing("context", "a|b")), "and so is a bar")
        assertNull(parse(replacing("url", "https://www.youtube.com/watch?v=" + "x".repeat(300))), "a url is bounded")
        assertNull(parse(base + (1..9).map { listOf("m", "mod$it") }), "at most 8 modifiers")
        assertNull(parse(base + listOf(listOf("m", "a,b"))))
    }

    @Test
    fun `a title is tidied and cut on parse`() {
        fun titleOf(raw: String) = assertNotNull(parse(link().toTags().map { if (it[0] == "title") listOf("title", raw) else it })).title

        assertEquals("a b c", titleOf("  a\n\nb\t\tc  "))
        assertEquals(120, titleOf("x".repeat(500)).length)
        assertEquals("", titleOf(""))
        val emoji = titleOf("🛹".repeat(200))
        assertEquals(120, emoji.codePointCount(0, emoji.length), "never cut through an emoji")
    }

    @Test
    fun `a title loses its format characters, bidi controls and zero-width ones included`() {
        // Right-to-left override and its pop, isolates, zero-width space, joiner, non-joiner, word joiner,
        // soft hyphen, byte order mark, a tag character.
        val sneaky = "ol\u202Eli\u202Ce\u2066 \u2069f\u200Bl\u200Di\u200Cp\u2060\u00AD\uFEFF" + String(Character.toChars(0xE0041))
        assertEquals("ollie flip", TutorialLink.tidyTitle(sneaky))
        assertEquals("a b", TutorialLink.tidyTitle("a\u00A0\u2003b"), "other spaces are still spaces")
        assertEquals("", TutorialLink.tidyTitle("\u200B\u202E\uFEFF"))
        assertEquals("🛹 ollie", TutorialLink.tidyTitle("🛹 ollie"), "an emoji on its own is kept")
    }

    @Test
    fun `the parts of a restored link are held to what a share carries`() {
        assertTrue(TutorialLink.fitsWire("id-1", "skate", "ollie", "flat", listOf("fakie", "switch")))
        assertTrue(TutorialLink.fitsWire("id-1", "skate", "ollie", "", emptyList()))
        assertFalse(TutorialLink.fitsWire("a,b", "skate", "ollie", "flat", emptyList()))
        assertFalse(TutorialLink.fitsWire("a|b", "skate", "ollie", "flat", emptyList()))
        assertFalse(TutorialLink.fitsWire("", "skate", "ollie", "flat", emptyList()))
        assertFalse(TutorialLink.fitsWire("x".repeat(65), "skate", "ollie", "flat", emptyList()))
        assertFalse(TutorialLink.fitsWire("id", "skate", "", "flat", emptyList()))
        assertFalse(TutorialLink.fitsWire("id", "skate", "ollie", "fl,at", emptyList()))
        assertFalse(TutorialLink.fitsWire("id", "skate", "ollie", "flat", listOf("a|b")))
        assertFalse(TutorialLink.fitsWire("id", "skate", "ollie", "flat", List(TrickSuggestion.MAX_MODIFIERS + 1) { "m$it" }))
    }

    @Test
    fun `a missing title is allowed, and a title is cut on the way out too`() {
        assertEquals("", assertNotNull(parse(link().toTags().filterNot { it[0] == "title" })).title)
        assertEquals(120, link().copy(title = "y".repeat(300)).toTags().first { it[0] == "title" }[1].length)
    }

    @Test
    fun `building one from nothing is refused`() {
        for (bad in listOf(
            { TutorialLink(id = "", url = "u", sport = "s", trick = "t").toTags() },
            { TutorialLink(id = "i", url = "", sport = "s", trick = "t").toTags() },
            { TutorialLink(id = "i", url = "u", sport = "", trick = "t").toTags() },
            { TutorialLink(id = "i", url = "u", sport = "s", trick = "").toTags() },
        )) {
            runCatching { bad() }.let { assertTrue(it.isFailure) }
        }
    }
}
