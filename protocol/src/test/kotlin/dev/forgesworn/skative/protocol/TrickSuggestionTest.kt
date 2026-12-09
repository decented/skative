package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire for a friend suggesting a trick (kind 30590) and the "landed it" reply (30591), §36b. */
class TrickSuggestionTest {

    private val rider = KeyGen.randomSigner()
    private val suggester = KeyGen.randomSigner()

    private fun suggestion() = TrickSuggestion(
        id = "sug-1",
        riderPubkey = rider.pubkeyHex,
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        modifiers = listOf("fakie", "switch"),
        note = "go on, you can do this one",
    )

    @Test
    fun `a suggestion round-trips through its rumor`() {
        val original = suggestion()
        val parsed = assertNotNull(TrickSuggestion.parse(original.toUnsigned(1_757_000_000L)))

        assertEquals(original, parsed)
        assertEquals(30590, TrickSuggestion.KIND)
        assertEquals(1_757_000_000L, original.toUnsigned(1_757_000_000L).createdAt)
    }

    @Test
    fun `a suggestion round-trips through a signed event too`() {
        val original = suggestion()
        val rumor = original.toUnsigned(1_757_000_000L)
        val event = NostrEvent(
            id = "0".repeat(64), pubkey = suggester.pubkeyHex, createdAt = rumor.createdAt,
            kind = rumor.kind, tags = rumor.tags, content = rumor.content, sig = "0".repeat(128),
        )

        assertEquals(original, TrickSuggestion.parse(event))
    }

    @Test
    fun `defaults are no context, no modifiers and no note`() {
        val bare = TrickSuggestion(id = "s", riderPubkey = rider.pubkeyHex, sport = "bmx", trick = "bunnyhop")
        val parsed = assertNotNull(TrickSuggestion.parse(bare.toUnsigned()))

        assertNull(parsed.context)
        assertEquals(emptyList(), parsed.modifiers)
        assertEquals("", parsed.note)
    }

    @Test
    fun `a note is cut to 140 characters on parse`() {
        val long = "x".repeat(300)
        val rumor = UnsignedEvent(
            kind = TrickSuggestion.KIND,
            tags = suggestion().toTags(),
            content = long,
        )

        assertEquals(140, assertNotNull(TrickSuggestion.parse(rumor)).note.length)
    }

    @Test
    fun `a note is never cut through an emoji`() {
        val note = "🛹".repeat(139) + "🛹🛹" // 141 code points
        val rumor = UnsignedEvent(kind = TrickSuggestion.KIND, tags = suggestion().toTags(), content = note)
        val parsed = assertNotNull(TrickSuggestion.parse(rumor)).note

        assertEquals(140, parsed.codePointCount(0, parsed.length))
    }

    @Test
    fun `missing tags give null, never a throw`() {
        fun parseWithout(tag: String): TrickSuggestion? = TrickSuggestion.parse(
            UnsignedEvent(
                kind = TrickSuggestion.KIND,
                tags = suggestion().toTags().filterNot { it[0] == tag },
            ),
        )

        assertNull(parseWithout("d"))
        assertNull(parseWithout("p"))
        assertNull(parseWithout("sport"))
        assertNull(parseWithout("trick"))
        assertNull(TrickSuggestion.parse(UnsignedEvent(kind = TrickSuggestion.KIND, tags = emptyList())))
        assertNull(TrickSuggestion.parse(UnsignedEvent(kind = TrickSuggestion.KIND, tags = listOf(listOf("p")))))
    }

    @Test
    fun `a p tag that is not a pubkey is not a suggestion`() {
        val tags = suggestion().toTags().map { if (it[0] == "p") listOf("p", "nobody") else it }

        assertNull(TrickSuggestion.parse(UnsignedEvent(kind = TrickSuggestion.KIND, tags = tags)))
    }

    @Test
    fun `another kind is not a suggestion`() {
        assertNull(TrickSuggestion.parse(UnsignedEvent(kind = 30588, tags = suggestion().toTags())))
    }

    @Test
    fun `the client tag is last`() {
        assertEquals(listOf("client", "skative"), suggestion().toTags().last())
        assertEquals(listOf("client", "skative"), SuggestionLanded("l", "sug-1", suggester.pubkeyHex, "skate").toTags().last())
    }

    @Test
    fun `a suggestion names the rider and the variant in plain tags`() {
        val tags = suggestion().toTags()

        assertEquals(listOf("d", "sug-1"), tags.first())
        assertTrue(listOf("p", rider.pubkeyHex) in tags)
        assertTrue(listOf("sport", "skate") in tags)
        assertTrue(listOf("trick", "kickflip") in tags)
        assertTrue(listOf("context", "ledge") in tags)
        assertEquals(2, tags.count { it[0] == "m" }, "modifiers are m tags, as on a claim")
    }

    @Test
    fun `input from another phone is bounded`() {
        fun parse(tags: List<List<String>>) = TrickSuggestion.parse(UnsignedEvent(kind = TrickSuggestion.KIND, tags = tags))
        val base = suggestion().toTags()
        fun replacing(name: String, value: String) = base.map { if (it[0] == name) listOf(name, value) else it }

        assertNotNull(parse(base))
        assertNull(parse(replacing("d", "x".repeat(65))), "an id is at most 64 characters")
        assertNull(parse(replacing("trick", "x".repeat(65))))
        assertNull(parse(replacing("context", "x".repeat(65))))
        assertNull(parse(replacing("trick", "a,b")), "a comma is the storage separator")
        assertNull(parse(replacing("context", "a|b")), "and so is a bar")
        assertNull(parse(base + (1..9).map { listOf("m", "mod$it") }), "at most 8 modifiers")
        assertNull(parse(base + listOf(listOf("m", "a,b"))))
    }

    // ---- landed -------------------------------------------------------------

    @Test
    fun `a landed notice round-trips`() {
        val original = SuggestionLanded("land-1", "sug-1", suggester.pubkeyHex, "skate")
        val parsed = assertNotNull(SuggestionLanded.parse(original.toUnsigned(1_757_000_000L)))

        assertEquals(original, parsed)
        assertEquals(30591, SuggestionLanded.KIND)
        assertEquals("", original.toUnsigned().content)
    }

    @Test
    fun `a landed notice with a tag missing is nothing`() {
        val full = SuggestionLanded("land-1", "sug-1", suggester.pubkeyHex, "skate").toTags()
        for (tag in listOf("d", "suggestion", "p", "sport")) {
            val rumor = UnsignedEvent(kind = SuggestionLanded.KIND, tags = full.filterNot { it[0] == tag })
            assertNull(SuggestionLanded.parse(rumor), "without $tag")
        }
    }

    @Test
    fun `a suggestion is not a landed notice`() {
        assertNull(SuggestionLanded.parse(suggestion().toUnsigned()))
        assertNull(TrickSuggestion.parse(SuggestionLanded("l", "s", suggester.pubkeyHex, "skate").toUnsigned()))
    }
}
