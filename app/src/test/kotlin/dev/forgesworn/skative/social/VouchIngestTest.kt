package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Entropy
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NipVa
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Schnorr
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.VouchMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Review M12: how many vouches one voucher's events can leave under a claim.
 *
 * Rows were keyed by event id alone, so a voucher (or a relay re-spelling an
 * id) could count several times, a claimant could vouch for themselves, and a
 * revoked vouch stayed counted for good.
 */
class VouchIngestTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val claimantKey = Entropy.bytes(32)
    private val claimant = Schnorr.publicKeyHex(claimantKey)
    private val voucherKey = Entropy.bytes(32)
    private val voucher = Schnorr.publicKeyHex(voucherKey)
    private val address = "30580:$claimant:claim-1"

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private fun feed(): FeedSync {
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = loggedInSigners(identity)
        val pool = RelayPool(scope = scope, initialRelays = emptyList(), transportFactory = { DeadTransport() })
        return FeedSync(db = db, friends = FriendsRepository(db, identity), signers = signers, pool = pool)
    }

    private fun vouch(at: Long, key: ByteArray = voucherKey, tags: List<List<String>>? = null): NostrEvent {
        val record = Vouch(
            claimAddress = address,
            claimantPubkey = claimant,
            claimContentHash = "a".repeat(64),
            method = VouchMethod.WITNESSED_IN_PERSON,
        )
        val unsigned = record.toUnsigned(createdAt = at)
        return Events.sign(key, unsigned.kind, unsigned.createdAt, tags ?: unsigned.tags, unsigned.content)
    }

    private fun revocation(at: Long): NostrEvent {
        val tags = listOf(
            listOf("d", NipVa.assertionDTag(address)),
            listOf("type", Vouch.TYPE),
            listOf("p", claimant),
            listOf("status", NipVa.STATUS_REVOKED),
        )
        return Events.sign(voucherKey, Vouch.KIND, at, tags, "")
    }

    @Test
    fun `one voucher counts once however many vouches they publish`() = runTest {
        val sync = feed()
        sync.receivePublicVouch(vouch(at = 1_000))
        sync.receivePublicVouch(vouch(at = 2_000))
        // A `d` of their own invention for the same claim is not a second slot.
        val stray = vouch(at = 3_000).tags.map { if (it[0] == "d") listOf("d", "assertion:somewhere-else") else it }
        sync.receivePublicVouch(vouch(at = 3_000, tags = stray))

        val rows = db.vouchDao().forClaim(address)
        assertEquals(1, rows.size)
        assertEquals(2_000, rows.single().createdAt)
    }

    @Test
    fun `an older copy does not replace the newer vouch`() = runTest {
        val sync = feed()
        sync.receivePublicVouch(vouch(at = 2_000))
        sync.receivePublicVouch(vouch(at = 1_000))

        assertEquals(2_000, db.vouchDao().forClaim(address).single().createdAt)
    }

    @Test
    fun `a claimant cannot vouch for their own claim`() = runTest {
        feed().receivePublicVouch(vouch(at = 1_000, key = claimantKey))

        assertTrue(db.vouchDao().forClaim(address).isEmpty())
    }

    @Test
    fun `a revocation takes the vouch out and an older copy does not bring it back`() = runTest {
        val sync = feed()
        val original = vouch(at = 1_000)
        sync.receivePublicVouch(original)
        sync.receivePublicVouch(revocation(at = 2_000))
        assertTrue(db.vouchDao().forClaim(address).isEmpty(), "the voucher took it back")

        sync.receivePublicVouch(original)
        assertTrue(db.vouchDao().forClaim(address).isEmpty(), "a stale relay put it back")

        sync.receivePublicVouch(vouch(at = 3_000))
        assertEquals(1, db.vouchDao().forClaim(address).size, "vouching again, later, counts")
    }
}
