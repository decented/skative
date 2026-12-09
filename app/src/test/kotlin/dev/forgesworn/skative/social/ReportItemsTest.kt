package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a feed item is to the filter, and what a report of it names. */
class ReportItemsTest {

    private val author = "ab".repeat(32)

    private fun claim(isTrain: Boolean, clipHash: String? = null, u18: Boolean = false) = RemoteClaim(
        address = if (isTrain) "train:x" else "30580:$author:c1",
        authorPubkey = author,
        claimId = "c1",
        label = "Kickflip",
        trickId = "kickflip",
        sport = "skate",
        performed = null,
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = clipHash,
        clipUrl = null,
        imageUrl = null,
        contentHash = "h",
        contentKeyHex = null,
        createdAt = 1,
        isTrain = isTrain,
        contentWarningU18 = u18,
    )

    @Test
    fun `a friend's claim is judged and reported by its address`() {
        val claim = claim(isTrain = false, u18 = true)
        val item = ReportItems.filterItem(claim)
        assertEquals("30580:$author:c1", item.itemKey)
        assertEquals(author, item.authorPubkey)
        assertEquals(true, item.contentWarningU18)
        assertEquals(ReportTarget(author, address = "30580:$author:c1"), ReportItems.target(claim))
    }

    @Test
    fun `a friend's train is keyed by its clip's blob hash, which a report names as the event`() {
        val hash = "CD".repeat(32)
        val claim = claim(isTrain = true, clipHash = hash)
        assertEquals(hash.lowercase(), ReportItems.filterItem(claim).itemKey)
        assertEquals(ReportTarget(author, eventId = hash.lowercase()), ReportItems.target(claim))
        assertNull(ReportItems.target(claim).address)
    }
}
