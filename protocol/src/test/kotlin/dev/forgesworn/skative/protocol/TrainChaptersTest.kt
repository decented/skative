package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `chapter` tag (§42): round-trips, and never lets a bad one cost the rumor. */
class TrainChaptersTest {

    private val ada = TrainChapter(0, 1_800, "Ada", "ollie")
    private val cass = TrainChapter(1_500, 4_000, "Cass", "kickflip")

    @Test
    fun `a chapter round-trips through its tag`() {
        assertEquals(listOf("chapter", "0|1800|Ada|ollie"), ada.toTag())
        assertEquals(listOf(ada, cass), TrainChapters.parse(listOf(cass.toTag(), ada.toTag())), "in time order")
    }

    @Test
    fun `a name with the separator in it keeps its trick`() {
        val odd = TrainChapter(0, 10, "A|B", "ollie")
        assertEquals("0|10|A/B|ollie", odd.tagValue(), "the separator is not written into a name")
        assertEquals(TrainChapter(0, 10, "A/B", "ollie"), TrainChapters.parseValue("0|10|A|B|ollie"))
    }

    @Test
    fun `malformed chapters are dropped, one by one, without a throw`() {
        val tags = listOf(
            listOf("chapter"),
            listOf("chapter", ""),
            listOf("chapter", "0|10|Ada"),
            listOf("chapter", "x|10|Ada|ollie"),
            listOf("chapter", "-5|10|Ada|ollie"),
            listOf("chapter", "+5|10|Ada|ollie"),
            listOf("chapter", "10|10|Ada|ollie"),
            listOf("chapter", "20|10|Ada|ollie"),
            listOf("chapter", "0|10||ollie"),
            listOf("chapter", "0|10|Ada|ollie/../x"),
            listOf("chapter", "0|99999999999999999999|Ada|ollie"),
            listOf("chapter", "0|10|Ada|"),
            listOf("chapter", "0|10|Ada|ollie"),
        )
        assertEquals(listOf(TrainChapter(0, 10, "Ada", "ollie")), TrainChapters.parse(tags))
    }

    @Test
    fun `control and bidi characters are stripped from a name`() {
        assertEquals("Ada", TrainChapters.parseValue("0|10|‮Ada\n|ollie")?.name)
        assertNull(TrainChapters.parseValue("0|10|‮|ollie"), "nothing left is no name at all")
    }

    @Test
    fun `a rumor cannot make the player draw a thousand chapters`() {
        val tags = (0 until 1_000).map { listOf("chapter", "${it * 10}|${it * 10 + 5}|R$it|ollie") }
        assertEquals(TrainChapters.MAX_CHAPTERS, TrainChapters.parse(tags).size)
    }

    @Test
    fun `the column encoding round-trips and forgives garbage`() {
        assertEquals(listOf(ada, cass), TrainChapters.decode(TrainChapters.encode(listOf(ada, cass))))
        assertNull(TrainChapters.encode(emptyList()))
        assertTrue(TrainChapters.decode(null).isEmpty())
        assertTrue(TrainChapters.decode("not json").isEmpty())
        assertTrue(TrainChapters.decode("{\"a\":1}").isEmpty())
        assertEquals(listOf(ada), TrainChapters.decode("[\"0|1800|Ada|ollie\", 7, \"bad\"]"))
    }

    @Test
    fun `an offer carries its chapters, and one without them is a segment-only offer`() {
        val key = ClipCrypto.ClipKey(blobHash = "c".repeat(64), keyHex = "d".repeat(64))
        val offer = ClipOffer(
            id = "offer-1",
            sport = "skate",
            trick = "kickflip",
            train = "train-1",
            segment = TrainSegments.Span(1_500, 4_000),
            chapters = listOf(ada, cass),
            filmerPubkey = "a".repeat(64),
            clipKey = key,
        )
        val parsed = ClipOffer.parse(offer.toUnsigned(1))!!
        assertEquals(listOf(ada, cass), parsed.chapters)
        assertTrue(parsed.isWholeTrain)
        assertEquals(offer.contentHash(), parsed.contentHash(), "chapters are outside the predicted claim hash")

        val old = ClipOffer.parse(offer.copy(chapters = emptyList()).toUnsigned(1))!!
        assertTrue(old.chapters.isEmpty())
        assertTrue(!old.isWholeTrain)
    }

    @Test
    fun `no chapter tag carries a pubkey`() {
        val tag = TrainChapter(0, 10, "Ada", "ollie").toTag()
        assertTrue(tag.none { Regex("[0-9a-f]{64}").containsMatchIn(it) })
    }
}
