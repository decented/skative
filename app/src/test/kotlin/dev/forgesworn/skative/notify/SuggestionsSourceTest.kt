package dev.forgesworn.skative.notify

import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.social.FriendSource
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.IncomingSuggestion
import dev.forgesworn.skative.social.SuggestionState
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** "<name> wants to see: <trick>" for NEW incoming suggestions only (§25d). */
class SuggestionsSourceTest : RoomTest() {

    private val me = "a".repeat(64)
    private val sam = "5".repeat(64)
    private val gone = "7".repeat(64)

    private val friends by lazy { FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())) }

    private fun suggestion(id: String, from: String, state: SuggestionState = SuggestionState.NEW) = IncomingSuggestion(
        id = id, fromPubkey = from, sport = Sport.fromId("skate"), trickId = "kickflip", contextId = "flat",
        modifierIds = emptyList(), note = "", state = state, createdAt = 1,
    )

    @Test
    fun `only a new suggestion is news`() = runBlocking {
        db.friendDao().upsert(FriendEntity(pubkey = sam, name = "Sam", nip05 = null, addedAt = 1L, source = FriendSource.QR.name, sharedSecret = null))
        val source = SuggestionsSource(
            incoming = { listOf(suggestion("s1", sam), suggestion("s2", sam, SuggestionState.TAKEN)) },
            friends = friends,
            label = { "Kickflip on Flat ground" },
        )

        assertEquals(
            listOf(InboxItem("suggestion:s1", "Sam wants to see: Kickflip on Flat ground", InboxTarget.Bag)),
            source.items(me, 0),
        )
    }

    @Test
    fun `an ex-friend is just a friend`() = runBlocking {
        val source = SuggestionsSource(incoming = { listOf(suggestion("s3", gone)) }, friends = friends, label = { "Kickflip" })

        assertEquals("A friend wants to see: Kickflip", source.items(me, 0).single().title)
    }
}
