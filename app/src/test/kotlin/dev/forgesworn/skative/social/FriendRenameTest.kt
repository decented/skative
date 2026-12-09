package dev.forgesworn.skative.social

import android.app.Application
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Rename friends (§35 session 3, review): a local-only label that is never
 * clobbered by the friend's own wire name and never leaks onto the wire.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FriendRenameTest : RoomTest() {

    private val me = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
    private val friendPubkey = dev.forgesworn.skative.protocol.KeyGen.randomSigner().pubkeyHex

    private fun repository() = FriendsRepository(db, me)

    /**
     * A friend already on the phone, as an in-person scan left them. Seeded
     * straight into the table to exercise the archived legacy record.
     */
    private suspend fun seedSam() {
        db.friendDao().upsert(
            FriendEntity(
                pubkey = friendPubkey,
                name = "Sam",
                nip05 = null,
                addedAt = 1L,
                source = FriendSource.QR.name,
                sharedSecret = null,
            ),
        )
    }

    @Test
    fun `rename sets only the local label, leaving the friend's own name untouched`() = runBlocking {
        val repo = repository()
        seedSam()

        repo.rename(friendPubkey, "Sammy from the park")

        val friend = repo.friend(friendPubkey)!!
        assertEquals("Sammy from the park", friend.localName)
        assertEquals("Sam", friend.name)
    }

    @Test
    fun `displayName prefers the local rename, wireName never does`() = runBlocking {
        val repo = repository()
        seedSam()
        repo.rename(friendPubkey, "Sammy from the park")

        val friend = repo.friend(friendPubkey)!!
        assertEquals("Sammy from the park", friend.displayName)
        assertEquals("Sam", friend.wireName)
    }

    @Test
    fun `an empty rename clears the local label back to the friend's own name`() = runBlocking {
        val repo = repository()
        seedSam()
        repo.rename(friendPubkey, "Sammy from the park")

        repo.rename(friendPubkey, "  ")

        val friend = repo.friend(friendPubkey)!!
        assertNull(friend.localName)
        assertEquals("Sam", friend.displayName)
    }
}
