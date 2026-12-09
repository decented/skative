package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip51MuteList
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Whose mute list this device is willing to read (§14).
 *
 * Kind 10000 is replaceable, and Skative does not add to it -- it reads the
 * whole list, edits it, and publishes the whole list again. So a foreign list
 * accepted here is not a display bug: the rider's very next mute signs it
 * under their own key, and everybody they had ever blocked is unblocked, on
 * every relay, by them.
 *
 * A relay is free to answer an `authors` filter with anything at all, which is
 * why the filter is not the check.
 */
class MuteRepositoryTest {

    private val me = LocalSigner(ByteArray(32) { 3 })
    private val stranger = LocalSigner(ByteArray(32) { 9 })

    private suspend fun muteList(signer: LocalSigner, muted: String, createdAt: Long): NostrEvent =
        signer.sign(
            UnsignedEvent(
                kind = Nip51MuteList.KIND,
                createdAt = createdAt,
                tags = listOf(listOf("p", muted)),
            ),
        )

    @Test
    fun `a mute list somebody else signed is not this rider's list`() = runTest {
        val foreign = muteList(stranger, muted = "f".repeat(64), createdAt = 1_700_000_900)

        assertNull(
            MuteRepository.newest(listOf(foreign), me.pubkeyHex),
            "a relay answering the filter with a stranger's list has answered with nothing",
        )
    }

    @Test
    fun `a stranger's newer list does not beat the rider's own older one`() = runTest {
        val mine = muteList(me, muted = "a".repeat(64), createdAt = 1_700_000_100)
        val foreign = muteList(stranger, muted = "f".repeat(64), createdAt = 1_700_000_900)

        val chosen = MuteRepository.newest(listOf(foreign, mine), me.pubkeyHex)

        assertEquals(mine.id, chosen?.id)
    }

    @Test
    fun `among the rider's own, the newest still wins`() = runTest {
        val older = muteList(me, muted = "a".repeat(64), createdAt = 1_700_000_100)
        val newer = muteList(me, muted = "b".repeat(64), createdAt = 1_700_000_900)

        assertEquals(newer.id, MuteRepository.newest(listOf(older, newer), me.pubkeyHex)?.id)
    }

    /**
     * The second half of the same door. [MuteRepository.newest] picks the
     * event; the parse is what turns it into the list about to be republished,
     * and it refuses a foreign author too -- so a caller that forgets the first
     * check still cannot sign somebody else's list.
     */
    @Test
    fun `parsing refuses a list whose author is not the one expected`() = runTest {
        val foreign = muteList(stranger, muted = "f".repeat(64), createdAt = 1_700_000_900)

        assertNull(Nip51MuteList.parse(foreign, me, expectedAuthor = me.pubkeyHex))
        assertEquals(
            listOf("f".repeat(64)),
            Nip51MuteList.parse(foreign, null)?.publicPubkeys,
            "reading somebody else's public list on purpose is still allowed",
        )
    }
}
