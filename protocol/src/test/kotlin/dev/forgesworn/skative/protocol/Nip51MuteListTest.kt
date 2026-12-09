package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip51MuteListTest {

    private val me = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
    private val stranger = LocalSigner("0000000000000000000000000000000000000000000000000000000000000002")

    private val spammer = "a".repeat(64)
    private val creep = "b".repeat(64)

    @Test
    fun `the kind is NIP-51's 10000`() {
        assertEquals(10000, Nip51MuteList.KIND)
    }

    @Test
    fun `public entries are plain p and t tags`() {
        val list = Nip51MuteList(
            publicPubkeys = listOf(spammer),
            publicHashtags = listOf("nsfw"),
        )
        assertEquals(
            listOf(
                listOf("p", spammer),
                listOf("t", "nsfw"),
            ),
            list.toTags(),
        )
    }

    @Test
    fun `a list with nothing private has empty content`() = runTest {
        val list = Nip51MuteList(publicPubkeys = listOf(spammer))
        assertEquals("", list.toUnsigned(me, createdAt = 1).content)
    }

    @Test
    fun `a public-only list round trips`() = runTest {
        val list = Nip51MuteList(publicPubkeys = listOf(spammer), publicHashtags = listOf("nsfw"))
        val event = me.sign(list.toUnsigned(me, createdAt = 1_757_030_400))

        assertEquals(10000, event.kind)
        assertTrue(event.verify())
        assertEquals(list, Nip51MuteList.parse(event, me))
    }

    @Test
    fun `a list with a private section round trips through its own signer`() = runTest {
        val list = Nip51MuteList(
            publicPubkeys = listOf(spammer),
            publicHashtags = listOf("nsfw"),
            privatePubkeys = listOf(creep),
            privateHashtags = listOf("politics"),
        )
        val event = me.sign(list.toUnsigned(me, createdAt = 1_757_030_400))

        assertEquals(list, Nip51MuteList.parse(event, me))
    }

    @Test
    fun `the private section is opaque on the wire`() = runTest {
        val list = Nip51MuteList(privatePubkeys = listOf(creep))
        val event = me.sign(list.toUnsigned(me, createdAt = 1))

        assertTrue(event.tags.none { it.contains(creep) })
        assertFalse(event.content.contains(creep))
        assertTrue(event.content.isNotEmpty())
    }

    @Test
    fun `without a signer only the public section is readable`() = runTest {
        val list = Nip51MuteList(publicPubkeys = listOf(spammer), privatePubkeys = listOf(creep))
        val event = me.sign(list.toUnsigned(me, createdAt = 1))

        assertEquals(Nip51MuteList(publicPubkeys = listOf(spammer)), Nip51MuteList.parse(event, null))
    }

    @Test
    fun `somebody else's signer cannot read the private section`() = runTest {
        val list = Nip51MuteList(publicPubkeys = listOf(spammer), privatePubkeys = listOf(creep))
        val event = me.sign(list.toUnsigned(me, createdAt = 1))

        // A failed decrypt drops the private section rather than the whole
        // list: the public half is still what its author said.
        assertEquals(Nip51MuteList(publicPubkeys = listOf(spammer)), Nip51MuteList.parse(event, stranger))
    }

    @Test
    fun `the parser refuses another kind and never throws`() = runTest {
        val note = me.sign(UnsignedEvent(kind = 1, createdAt = 1, tags = listOf(listOf("p", spammer))))
        assertNull(Nip51MuteList.parse(note, me))

        val garbled = me.sign(
            UnsignedEvent(
                kind = 10000,
                createdAt = 1,
                tags = listOf(listOf("p"), listOf("p", ""), listOf("t", "ok"), listOf("word", "x")),
                content = "not base64 at all!!",
            ),
        )
        assertEquals(
            Nip51MuteList(publicHashtags = listOf("ok"), otherPublicTags = listOf(listOf("word", "x"))),
            Nip51MuteList.parse(garbled, me),
        )
    }

    @Test
    fun `muting keeps entries this client does not model`() = runTest {
        // A rider who muted a word and a thread in another client must not have
        // those silently erased the next time Skative replaces the list.
        val elsewhere = me.sign(
            UnsignedEvent(
                kind = 10000,
                createdAt = 1,
                tags = listOf(listOf("p", spammer), listOf("word", "idiot"), listOf("e", "f".repeat(64))),
            ),
        )
        val read = Nip51MuteList.parse(elsewhere, me)!!
        assertEquals(listOf(listOf("word", "idiot"), listOf("e", "f".repeat(64))), read.otherPublicTags)

        val replaced = Nip51MuteList.mute(creep, read, me, createdAt = 2)
        assertTrue(replaced.tags.contains(listOf("word", "idiot")))
        assertTrue(replaced.tags.contains(listOf("e", "f".repeat(64))))
    }

    @Test
    fun `the private section keeps entries this client does not model`() = runTest {
        val list = Nip51MuteList(
            privatePubkeys = listOf(creep),
            otherPrivateTags = listOf(listOf("word", "idiot")),
        )
        val event = me.sign(list.toUnsigned(me, createdAt = 1))
        assertEquals(list, Nip51MuteList.parse(event, me))
    }

    @Test
    fun `muting is private by default`() = runTest {
        val event = Nip51MuteList.mute(spammer, Nip51MuteList(), me, createdAt = 1)

        assertEquals(10000, event.kind)
        assertTrue(event.verify())
        assertTrue(event.tags.none { it.contains(spammer) })

        val list = Nip51MuteList.parse(event, me)!!
        assertEquals(listOf(spammer), list.privatePubkeys)
        assertTrue(Nip51MuteList.isMuted(spammer, list))
    }

    @Test
    fun `a mute can be made public`() = runTest {
        val event = Nip51MuteList.mute(spammer, Nip51MuteList(), me, private = false, createdAt = 1)
        val list = Nip51MuteList.parse(event, me)!!

        assertEquals(listOf(spammer), list.publicPubkeys)
        assertEquals(emptyList(), list.privatePubkeys)
        assertTrue(Nip51MuteList.isMuted(spammer, list))
    }

    @Test
    fun `muting keeps everything already on the list`() = runTest {
        val existing = Nip51MuteList(
            publicPubkeys = listOf(spammer),
            publicHashtags = listOf("nsfw"),
            privateHashtags = listOf("politics"),
        )
        val list = Nip51MuteList.parse(Nip51MuteList.mute(creep, existing, me, createdAt = 2), me)!!

        assertEquals(listOf(spammer), list.publicPubkeys)
        assertEquals(listOf("nsfw"), list.publicHashtags)
        assertEquals(listOf("politics"), list.privateHashtags)
        assertEquals(listOf(creep), list.privatePubkeys)
    }

    @Test
    fun `muting somebody already muted changes nothing`() = runTest {
        val existing = Nip51MuteList(publicPubkeys = listOf(spammer))
        val list = Nip51MuteList.parse(Nip51MuteList.mute(spammer, existing, me, createdAt = 2), me)!!

        assertEquals(listOf(spammer), list.publicPubkeys)
        assertEquals(emptyList(), list.privatePubkeys)
    }

    @Test
    fun `unmuting clears both sections`() = runTest {
        val existing = Nip51MuteList(publicPubkeys = listOf(spammer, creep), privatePubkeys = listOf(spammer))
        val list = Nip51MuteList.parse(Nip51MuteList.unmute(spammer, existing, me, createdAt = 3), me)!!

        assertEquals(listOf(creep), list.publicPubkeys)
        assertEquals(emptyList(), list.privatePubkeys)
        assertFalse(Nip51MuteList.isMuted(spammer, list))
        assertTrue(Nip51MuteList.isMuted(creep, list))
    }

    @Test
    fun `a mute list is a replaceable event, so the mute is the whole list again`() = runTest {
        val first = Nip51MuteList.mute(spammer, Nip51MuteList(), me, createdAt = 1)
        val second = Nip51MuteList.mute(creep, Nip51MuteList.parse(first, me)!!, me, createdAt = 2)

        assertEquals(me.pubkeyHex, second.pubkey)
        assertEquals(setOf(spammer, creep), Nip51MuteList.parse(second, me)!!.privatePubkeys.toSet())
    }

    @Test
    fun `a pubkey is matched whatever its case`() {
        val list = Nip51MuteList(publicPubkeys = listOf(spammer.uppercase()))
        assertTrue(Nip51MuteList.isMuted(spammer, list))
        assertTrue(Nip51MuteList.isMuted(spammer.uppercase(), list))
        assertFalse(Nip51MuteList.isMuted(creep, list))
    }

    @Test
    fun `an empty list mutes nobody`() {
        assertFalse(Nip51MuteList.isMuted(spammer, Nip51MuteList()))
    }
}
