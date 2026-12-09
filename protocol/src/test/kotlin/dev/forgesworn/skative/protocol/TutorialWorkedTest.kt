package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire for "it worked for me" (kind 30597) and taking it back, §29b. */
class TutorialWorkedTest {

    private val author = KeyGen.randomSigner().pubkeyHex
    private val other = KeyGen.randomSigner().pubkeyHex
    private val address = "30596:$author:tut-1"

    private fun mark() = TutorialWorked(authorPubkey = author, tutorialId = "tut-1")

    private fun parse(tags: List<List<String>>) = TutorialWorked.parse(UnsignedEvent(kind = TutorialWorked.KIND, tags = tags))

    @Test
    fun `a mark round-trips through its rumor`() {
        val rumor = mark().toUnsigned(1_757_000_000L)

        assertEquals(mark(), assertNotNull(TutorialWorked.parse(rumor)))
        assertEquals(30597, TutorialWorked.KIND)
        assertEquals(1_757_000_000L, rumor.createdAt)
        assertEquals("", rumor.content)
    }

    @Test
    fun `a mark round-trips through a signed event too`() {
        val rumor = mark().toUnsigned(1_757_000_000L)
        val event = NostrEvent(
            id = "0".repeat(64), pubkey = other, createdAt = rumor.createdAt,
            kind = rumor.kind, tags = rumor.tags, content = rumor.content, sig = "0".repeat(128),
        )

        assertEquals(mark(), TutorialWorked.parse(event))
    }

    @Test
    fun `a mark names the tutorial by address, in d and a, and its author in p`() {
        assertEquals(
            listOf(listOf("d", address), listOf("a", address), listOf("p", author), listOf("client", "skative")),
            mark().toTags(),
        )
        assertEquals(address, mark().address)
    }

    @Test
    fun `a withdrawal is the same d and nothing else`() {
        val rumor = TutorialWorked.withdrawal(author, "tut-1").toUnsigned(1_757_000_001L)

        assertEquals(
            listOf(listOf("d", address), listOf("deleted", "1"), listOf("client", "skative")),
            rumor.tags,
        )
        assertEquals("", rumor.content)
        val parsed = assertNotNull(TutorialWorked.parse(rumor))
        assertTrue(parsed.deleted)
        assertEquals(address, parsed.address)
        assertFalse(assertNotNull(parse(mark().toTags() + listOf(listOf("deleted", "0")))).deleted)
    }

    @Test
    fun `the address is built and parsed in lower case`() {
        assertEquals(address, TutorialWorked.address(author.uppercase(), "tut-1"))
        assertEquals(author to "tut-1", TutorialWorked.parseAddress("30596:${author.uppercase()}:tut-1"))
        assertEquals(address, TutorialVideo(id = "tut-1").address(author))
    }

    @Test
    fun `only a tutorial video address parses as one`() {
        assertNull(TutorialWorked.parseAddress("30593:$author:tut-1"), "another kind")
        assertNull(TutorialWorked.parseAddress("30580:$author:tut-1"))
        assertNull(TutorialWorked.parseAddress("30596:${"a".repeat(63)}:tut-1"), "short pubkey")
        assertNull(TutorialWorked.parseAddress("30596:$author:"), "no d")
        assertNull(TutorialWorked.parseAddress("30596:$author"))
        assertNull(TutorialWorked.parseAddress("30596:$author:${"x".repeat(65)}"), "d too long")
        assertNull(TutorialWorked.parseAddress("nonsense"))
    }

    @Test
    fun `a mark whose d, a and p disagree is nothing`() {
        val base = mark().toTags()
        fun replacing(name: String, value: String) = base.map { if (it[0] == name) listOf(name, value) else it }

        assertNotNull(parse(base))
        assertNull(parse(replacing("a", "30596:$author:tut-2")), "a names another tutorial")
        assertNull(parse(replacing("a", "30596:$other:tut-1")))
        assertNull(parse(replacing("p", other)), "p is not the author")
        assertNull(parse(replacing("p", "short")))
        assertNull(parse(replacing("d", "30593:$author:tut-1")), "not a tutorial video address")
        assertNull(parse(base.filterNot { it[0] == "a" }))
        assertNull(parse(base.filterNot { it[0] == "p" }))
        assertNull(parse(base.filterNot { it[0] == "d" }))
    }

    @Test
    fun `junk gives null, never a throw`() {
        assertNull(parse(emptyList()))
        assertNull(parse(listOf(listOf("d"))))
        assertNull(parse(listOf(listOf("d", ""), listOf("deleted", "1"))))
        assertNull(TutorialWorked.parse(UnsignedEvent(kind = TutorialVideo.KIND, tags = mark().toTags())), "another kind")
    }

    @Test
    fun `building one from nothing is refused`() {
        for (bad in listOf(
            { TutorialWorked("short", "tut-1").toTags() },
            { TutorialWorked(author, "").toTags() },
        )) {
            assertTrue(runCatching { bad() }.isFailure)
        }
    }
}
