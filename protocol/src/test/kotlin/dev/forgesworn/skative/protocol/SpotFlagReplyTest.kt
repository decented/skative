package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An owner answering a flag (decisions v0.2 §12): a kind 1985 that replies to
 * the flag's event id rather than a new label of its own.
 */
class SpotFlagReplyTest {

    private val flagId = "c".repeat(64)

    @Test
    fun `a reply names the flag it answers and carries the words as content`() {
        val reply = SpotFlagReply(flagEventId = flagId, spotAddress = "30581:${"a".repeat(64)}:osm:way:9", note = "Gate code is 1234.")
        val tags = reply.toTags()
        assertTrue(tags.any { it[0] == "e" && it[1] == flagId })
        assertEquals("Gate code is 1234.", reply.toUnsigned(1).content)
        assertEquals(SpotFlag.KIND, reply.toUnsigned(1).kind)
    }

    @Test
    fun `a reply is recognisable as one, and an ordinary flag is not`() {
        val reply = SpotFlagReply(flagEventId = flagId, spotAddress = "30581:${"a".repeat(64)}:osm:way:9", note = "Fixed.")
        val parsed = SpotFlagReply.parseTags(reply.toTags(), "Fixed.")
        assertEquals(flagId, parsed?.flagEventId)
        assertNull(SpotFlagReply.parseTags(SpotFlag("30581:${"a".repeat(64)}:osm:way:9", SpotFlagReason.CLOSED).toTags(), ""))
    }

    @Test
    fun `a reply with no words is not a reply worth showing`() {
        val tags = listOf(listOf("e", flagId), listOf("L", SpotFlag.NAMESPACE))
        assertNull(SpotFlagReply.parseTags(tags, "   "))
    }

    @Test
    fun `a reply pointing at something that is not an event id is refused`() {
        val tags = listOf(listOf("e", "not-an-id"), listOf("L", SpotFlag.NAMESPACE))
        assertNull(SpotFlagReply.parseTags(tags, "Fixed."))
    }
}
