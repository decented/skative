package dev.forgesworn.skative.ui.settings

import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.FriendSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Who Settings lists as muted for suggestions, and by what name. */
class MutedSuggestersTest {

    private val sam = "a".repeat(64)
    private val kit = "b".repeat(64)
    private val stranger = "c".repeat(64)

    private fun friend(pubkey: String, name: String?, localName: String? = null) =
        Friend(pubkey = pubkey, name = name, addedAt = 0, source = FriendSource.SIGNET, localName = localName, tier = "kin")

    @Test
    fun `nobody muted is no rows`() {
        assertTrue(MutedSuggesters.rows(emptySet(), listOf(friend(sam, "Sam"))).isEmpty())
    }

    @Test
    fun `a muted friend is listed by the rider's own label, A to Z`() {
        val rows = MutedSuggesters.rows(
            setOf(sam, kit),
            listOf(friend(sam, "Sam", localName = "Zed"), friend(kit, "kit")),
        )
        assertEquals(listOf("kit", "Zed"), rows.map { it.name })
        assertEquals(listOf(kit, sam), rows.map { it.pubkey })
    }

    @Test
    fun `someone who is no longer a friend is listed by a short npub and can still be unmuted`() {
        val row = MutedSuggesters.rows(setOf(stranger), listOf(friend(sam, "Sam"))).single()

        assertEquals(stranger, row.pubkey)
        assertTrue(row.name.startsWith("npub1"), row.name)
    }
}
