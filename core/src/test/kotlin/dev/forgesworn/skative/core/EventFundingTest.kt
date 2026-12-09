package dev.forgesworn.skative.core

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What an event costs, who paid, and what a workshop is about
 * (decisions-v0.2 §22).
 *
 * The line §22 asks for is "Free · funded by <name>", and the reason it is one
 * line rather than two is that a funder buys the *price*: what a parent needs
 * to read is that their child can go, and who to thank.
 */
class EventFundingTest {

    private fun event(prices: List<SpotPrice> = emptyList(), funder: String? = null, topic: String? = null) =
        SpotEvent(
            address = "31922:a:e1",
            id = "e1",
            authorPubkey = "a".repeat(64),
            title = "Skateboards to Starships",
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 10, 24)),
            type = EventVocabulary.TYPE_WORKSHOP,
            prices = prices,
            fundedBy = funder,
            topic = topic,
        )

    @Test
    fun `a funded event with no price reads as §22 words it`() {
        assertEquals(
            "Free · funded by Hertfordshire County Council",
            EventFunding.priceLine(event(funder = "Hertfordshire County Council")),
        )
    }

    @Test
    fun `a price of zero is free, however it was typed`() {
        listOf("0", "0.00", "£0", "free", "FREE").forEach { amount ->
            assertTrue(EventFunding.isFree(SpotPrice("Entry", amount)), "$amount should read as free")
        }
        assertFalse(EventFunding.isFree(SpotPrice("Entry", "5.00")))
        assertEquals(
            "Free · funded by Sport England",
            EventFunding.priceLine(event(prices = listOf(SpotPrice("Entry", "0.00")), funder = "Sport England")),
        )
    }

    @Test
    fun `a funded event that still charges says the money first`() {
        assertEquals(
            "Entry: 5.00 GBP · funded by UKSPF",
            EventFunding.priceLine(event(prices = listOf(SpotPrice("Entry", "5.00")), funder = "UKSPF")),
        )
    }

    @Test
    fun `an unfunded event reads as it always did, and silence stays silence`() {
        assertEquals("Entry: 5.00 GBP", EventFunding.priceLine(event(prices = listOf(SpotPrice("Entry", "5.00")))))
        assertEquals("Free", EventFunding.priceLine(event(prices = listOf(SpotPrice("Entry", "0")))))
        assertNull(EventFunding.priceLine(event()), "no price and no funder is nothing to say")
    }

    @Test
    fun `workshop is the sixth type and the chips keep §13's order`() {
        assertEquals(
            listOf("comp", "jam", "demo", "lesson", "session", "workshop"),
            EventVocabulary.types,
        )
    }

    @Test
    fun `the topics are §22's seven, and each says itself in words`() {
        assertEquals(
            listOf("engineering", "build", "art", "design", "coaching", "officiating", "inclusion"),
            EventVocabulary.topics,
        )
        assertEquals("Board building", EventVocabulary.topicLabel("build"))
        assertEquals("Coach education", EventVocabulary.topicLabel("coaching"))
        // A word this build has never heard of is still said, not dropped.
        assertEquals("Printing", EventVocabulary.topicLabel("printing"))
    }

    @Test
    fun `a topic chip selects only what said so`() {
        val stem = event(topic = "engineering")
        val untagged = event()
        val art = event(topic = "art")
        val all = listOf(stem, untagged, art)

        assertEquals(listOf(stem), EventListing.filter(all, emptySet(), emptySet(), topics = setOf("engineering")))
        // §22 leaves an uncertain topic absent rather than guessing, and this
        // is the other end of that bargain: absent means the chips do not
        // claim it. Stricter than the sport chip, deliberately.
        assertEquals(3, EventListing.filter(all, emptySet(), emptySet()).size)
        assertEquals(
            listOf(stem, art),
            EventListing.filter(all, emptySet(), emptySet(), topics = setOf("engineering", "art")),
        )
    }
}
