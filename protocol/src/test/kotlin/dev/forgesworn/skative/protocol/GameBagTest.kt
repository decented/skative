package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A random trick from both bags on the wire (decisions v0.2 §19a): the
 * `pick` rule and the challenger's snapshot on the challenge, and the
 * opponent's snapshot as kind 30592.
 */
class GameBagTest {

    private val challengerKey = "01".repeat(32)
    private val challenger = LocalSigner(challengerKey)
    private val opponent = KeyGen.randomSigner()

    private val bag = listOf(
        BagVariant("kickflip", "flat", inTheBag = true),
        BagVariant("kickflip", "flat", inTheBag = true, modifiers = listOf("switch", "fakie")),
        BagVariant("50-50", "ledge", inTheBag = false),
        BagVariant("ollie", "", inTheBag = false),
    )

    private fun challenge(pick: SkatePickRule = SkatePickRule.BOTH_BAGS) = SkateGame(
        id = "game-1",
        opponentPubkey = opponent.pubkeyHex,
        sport = "skate",
        pick = pick,
        bag = if (pick == SkatePickRule.BOTH_BAGS) bag else emptyList(),
    )

    @Test
    fun `a both-bags challenge round-trips with its snapshot`() {
        val parsed = assertNotNull(SkateGame.parse(challenge().toUnsigned(1_757_000_000L)))
        assertEquals(SkatePickRule.BOTH_BAGS, parsed.pick)
        assertEquals(BagSnapshotTags.fit(bag), parsed.bag)
        // Modifiers come back sorted, one element each.
        assertEquals(listOf("fakie", "switch"), parsed.bag[1].modifiers)
    }

    @Test
    fun `a v tag is trick, context, tier, then one element per modifier`() {
        val tags = challenge().toTags()
        assertTrue(listOf("pick", "both-bags") in tags)
        assertTrue(listOf("v", "kickflip", "flat", "bag", "fakie", "switch") in tags)
        assertTrue(listOf("v", "50-50", "ledge", "landed") in tags)
        assertTrue(listOf("v", "ollie", "", "landed") in tags)
        assertEquals("client", tags.last()[0])
    }

    @Test
    fun `setter's choice puts nothing new on the wire`() {
        val tags = challenge(SkatePickRule.SETTERS_CHOICE).toTags()
        assertTrue(tags.none { it[0] == "pick" || it[0] == "v" })
        assertEquals(SkatePickRule.SETTERS_CHOICE, SkateGame.parse(challenge(SkatePickRule.SETTERS_CHOICE).toUnsigned())?.pick)
    }

    @Test
    fun `an unknown pick reads as setter's choice and drops any snapshot`() {
        val rumor = challenge().toUnsigned()
        val odd = rumor.copy(tags = rumor.tags.map { if (it[0] == "pick") listOf("pick", "coin-toss") else it })
        val parsed = assertNotNull(SkateGame.parse(odd))
        assertEquals(SkatePickRule.SETTERS_CHOICE, parsed.pick)
        assertTrue(parsed.bag.isEmpty())
    }

    @Test
    fun `malformed and repeated v tags are skipped, never fatal`() {
        val tags = listOf(
            listOf("v", "kickflip", "flat", "bag"),
            listOf("v", "kickflip", "flat", "landed"), // the same variant again
            listOf("v", "heelflip", "flat", "maybe"), // unknown tier
            listOf("v", "heel,flip", "flat", "bag"), // the app's join character
            listOf("v", "", "flat", "bag"), // no trick
            listOf("v", "ollie", "flat"), // no tier
            listOf("v", "shuvit", "flat", "bag") + List(9) { "m$it" }, // too many modifiers
            listOf("v", "x".repeat(65), "flat", "bag"), // too long
            listOf("v", "tre-flip", "flat", "landed", "switch", "switch"),
        )
        assertEquals(
            listOf(
                BagVariant("kickflip", "flat", true),
                BagVariant("tre-flip", "flat", false, listOf("switch")),
            ),
            BagSnapshotTags.parse(tags),
        )
    }

    @Test
    fun `a snapshot is cut at 400 entries and at the byte budget, keeping the front`() {
        val many = List(450) { BagVariant("trick-$it", "flat", inTheBag = it < 10) }
        val fitted = BagSnapshotTags.fit(many)
        assertEquals(BagSnapshotTags.MAX_ENTRIES, fitted.size)
        assertEquals(many.take(400), fitted)

        val long = List(400) { i ->
            BagVariant("t".repeat(60) + "%03d".format(i), "c".repeat(64), true, List(8) { "m".repeat(63) + it })
        }
        val cut = BagSnapshotTags.fit(long)
        assertTrue(cut.size < 400)
        assertEquals(long.take(cut.size).map { it.copy(modifiers = it.modifiers.sorted()) }, cut)
        val bytes = BagSnapshotTags.toTags(cut).sumOf { tag -> 2 + tag.sumOf { it.length + 3 } }
        assertTrue(bytes <= BagSnapshotTags.MAX_BYTES)
        // What the receiver reads is exactly what the sender kept.
        assertEquals(cut, BagSnapshotTags.parse(BagSnapshotTags.toTags(cut)))
    }

    @Test
    fun `the byte budget counts the JSON escapes a quote or a backslash costs`() {
        val escaped = List(400) { i -> BagVariant("\"".repeat(60) + "%03d".format(i), "\\".repeat(64), inTheBag = true) }
        val cut = BagSnapshotTags.fit(escaped)
        assertTrue(cut.isNotEmpty())
        val bytes = BagSnapshotTags.toTags(cut).sumOf { tag ->
            JsonArray(tag.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8).size + 1
        }
        assertTrue(bytes <= BagSnapshotTags.MAX_BYTES, "$bytes bytes of tags")
    }

    @Test
    fun `a bag round-trips, names the challenger, and puts client last`() {
        val original = GameBag("game-1", challenger.pubkeyHex, bag)
        val rumor = original.toUnsigned(1_757_000_000L)
        assertEquals(SkativeKinds.GAME_BAG, rumor.kind)
        assertEquals(listOf("d", "game-1"), rumor.tags.first())
        assertEquals("client", rumor.tags.last()[0])
        assertEquals(GameBag("game-1", challenger.pubkeyHex, BagSnapshotTags.fit(bag)), GameBag.parse(rumor))
    }

    @Test
    fun `a bag with no game or no challenger is not a bag`() {
        val rumor = GameBag("game-1", challenger.pubkeyHex, bag).toUnsigned()
        assertNull(GameBag.parse(rumor.copy(tags = rumor.tags.filterNot { it[0] == "d" })))
        assertNull(GameBag.parse(rumor.copy(tags = rumor.tags.filterNot { it[0] == "p" })))
        assertNull(GameBag.parse(rumor.copy(kind = SkativeKinds.SKATE_GAME)))
        // An empty bag is still a bag: the opponent has landed nothing yet.
        assertEquals(emptyList(), GameBag.parse(GameBag("game-1", challenger.pubkeyHex, emptyList()).toUnsigned())?.variants)
    }

    @Test
    fun `the largest snapshot still fits through the seal, the wrap and the signer`() = runTest {
        val worst = List(400) { i ->
            BagVariant("t".repeat(60) + "%03d".format(i), "c".repeat(64), true, List(8) { "m".repeat(63) + it })
        }
        val rumor = challenge().copy(bag = worst).toUnsigned(1_757_000_000L)

        val wrap = Nip59.wrap(rumor, challenger, opponent.pubkeyHex)
        assertTrue(wrap.toCompactJson().length < 64 * 1024, "wrap is ${wrap.toCompactJson().length} bytes")
        val (opened, _) = Nip59.unwrap(wrap, opponent)
        assertEquals(SkateGame.parse(rumor), SkateGame.parse(opened))

        // The seal is signed over NIP-46: the request carries the whole seal,
        // and is itself NIP-44 encrypted to the signer.
        val key = Nip44.conversationKey(challengerKey.hexToBytes(), opponent.pubkeyHex.hexToBytes())
        val sealContent = Nip44.encrypt(rumor.toRumorJson(challenger.pubkeyHex).toString(), key)
        val unsignedSeal = buildJsonObject {
            put("kind", 13)
            put("created_at", 1_757_000_000L)
            putJsonArray("tags") {}
            put("content", sealContent)
            put("pubkey", challenger.pubkeyHex)
        }.toString()
        val request = Nip46.Request("1", Nip46.METHOD_SIGN_EVENT, listOf(unsignedSeal)).encode()
        val envelope = Nip44.encrypt(request, key)
        assertTrue(envelope.length < 60_000, "the NIP-46 request is ${envelope.length} bytes")
    }
}
