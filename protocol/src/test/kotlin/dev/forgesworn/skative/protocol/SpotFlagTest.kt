package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpotFlagTest {

    private val address = "30581:${"1".repeat(64)}:osm:way:123456"

    private val flag = SpotFlag(
        spotAddress = address,
        reason = SpotFlagReason.CLOSED,
        note = "Fenced off since August.",
    )

    @Test
    fun `the kind is 1985`() {
        assertEquals(1985, SpotFlag.KIND)
        assertEquals(SkativeKinds.SPOT_FLAG, SpotFlag.KIND)
    }

    @Test
    fun `tags are a NIP-32 label in the skative-spot namespace`() {
        assertEquals(
            listOf(
                listOf("L", "skative-spot"),
                listOf("l", "closed", "skative-spot"),
                listOf("a", address),
                listOf("client", "skative"),
            ),
            flag.toTags(),
        )
    }

    @Test
    fun `a flag carries the spot's region so a regional subscription finds it`() {
        val located = flag.copy(geohash = "gcpvj27h")
        assertEquals(
            listOf(
                listOf("L", "skative-spot"),
                listOf("l", "closed", "skative-spot"),
                listOf("a", address),
                listOf("g", "gcpvj27h"),
                listOf("g", "gcpvj2"),
                listOf("g", "gcpv"),
                listOf("client", "skative"),
            ),
            located.toTags(),
        )
        assertEquals(located, SpotFlag.parseTags(located.toTags(), located.note))
    }

    @Test
    fun `the note is the content`() {
        assertEquals("Fenced off since August.", flag.toUnsigned(1).content)
    }

    @Test
    fun `every reason of the decisions list has a tag value`() {
        assertEquals(
            listOf("closed", "outdated", "wrong-location", "needs-photos", "duplicate"),
            SpotFlagReason.entries.map { it.tagValue },
        )
    }

    @Test
    fun `a round trip through an event keeps the flag`() {
        val event = NostrEvent(
            id = "0".repeat(64),
            pubkey = "1".repeat(64),
            createdAt = 1_700_000_000,
            kind = SpotFlag.KIND,
            tags = flag.toTags(),
            content = flag.note,
            sig = "2".repeat(128),
        )
        assertEquals(flag, SpotFlag.parse(event))
    }

    @Test
    fun `parse ignores a label in someone else's namespace`() {
        val parsed = SpotFlag.parseTags(
            listOf(
                listOf("L", "other-app"),
                listOf("l", "closed", "other-app"),
                listOf("a", address),
            ),
            "",
        )
        assertNull(parsed)
    }

    @Test
    fun `parse needs a spot address`() {
        assertNull(
            SpotFlag.parseTags(listOf(listOf("L", "skative-spot"), listOf("l", "closed", "skative-spot")), ""),
        )
    }

    @Test
    fun `parse refuses a reason the app does not know`() {
        assertNull(
            SpotFlag.parseTags(
                listOf(
                    listOf("L", "skative-spot"),
                    listOf("l", "on fire", "skative-spot"),
                    listOf("a", address),
                ),
                "",
            ),
        )
    }

    @Test
    fun `parse refuses an address that is not a spot`() {
        assertNull(
            SpotFlag.parseTags(
                listOf(
                    listOf("L", "skative-spot"),
                    listOf("l", "closed", "skative-spot"),
                    listOf("a", "30580:${"1".repeat(64)}:some-claim"),
                ),
                "",
            ),
        )
    }
}
