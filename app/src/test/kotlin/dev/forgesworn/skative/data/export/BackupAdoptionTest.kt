package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Whose rows a restore brings in, and what of their publication survives (§45). */
class BackupAdoptionTest {

    private val me = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun claim(id: String, eventPubkey: String?) = ManifestClaim(
        id = id, sport = "skate", trickId = "kickflip", contextId = "flat", modifierIds = "",
        variantKey = "skate|kickflip|flat|", label = "Kickflip", clipId = "clip-1", sessionId = "session-1",
        performedAt = 1, claimedAt = 1, visibility = "PUBLIC", outcome = "LANDED", publishedAt = 5,
        nostrEventJson = eventPubkey?.let { """{"pubkey":"$it","kind":30580}""" }, nostrEventId = "e".repeat(64),
        blobUrl = "https://blossom.test/x", videoEventId = "f".repeat(64),
        blobServer = "https://upload.test", videoEventJson = """{"id":"${"f".repeat(64)}"}""",
    )

    private fun train() = ManifestTrain(
        id = "t1", sourceVideoId = "src-1", sport = "skate", contextId = "flat", sessionId = "session-1",
        createdAt = 1, visibility = "PUBLIC", publishedAt = 5, videoEventId = "f".repeat(64),
        blobServer = "https://upload.test", videoEventJson = """{"id":"${"f".repeat(64)}"}""",
    )

    private fun move(rider: String) = ManifestGameMove(
        gameId = "g1", claimAddress = "30580:$rider:c", moveIndex = 0, riderPubkey = rider, role = "set",
        mode = "collection", sport = "skate", trickId = "ollie", contextId = "flat", modifierIds = "", label = "Ollie",
        outcome = "landed", createdAt = 1, blobSha256 = "c".repeat(64), blobUrl = "https://blossom.test/c",
        contentKeyHex = "d".repeat(64), blobServer = "https://upload.test",
    )

    private fun link(owner: String) = ManifestTutorialLink(
        id = "l1", ownerPubkey = owner, url = "https://youtu.be/dQw4w9WgXcQ", kind = "VIDEO", title = "How to",
        sport = "skate", trickId = "ollie", contextId = "flat", modifierIds = "", shared = true, createdAt = 1, updatedAt = 1,
    )

    private fun manifest() = ScrapbookManifest(
        exportedAt = 1,
        claims = listOf(claim("mine", me), claim("theirs", other), claim("unsigned", null)),
        trains = listOf(train()),
        tutorialLinks = listOf(link(other)),
        gameMoves = listOf(move(me), move(other)),
    )

    @Test
    fun `a backup naming another account is refused`() {
        assertFailsWith<ForeignBackupException> { BackupAdoption.adopt(manifest(), me, BackupIdentity(other)) }
    }

    @Test
    fun `a backup naming this account keeps its publication state`() {
        val adopted = BackupAdoption.adopt(manifest(), me, BackupIdentity(me))
        assertEquals(listOf("PUBLIC", "PUBLIC", "PUBLIC"), adopted.claims.map { it.visibility })
        assertEquals("PUBLIC", adopted.trains.single().visibility)
    }

    @Test
    fun `a backup naming nobody keeps publication only on claims the rider signed`() {
        val adopted = BackupAdoption.adopt(manifest(), me, identity = null)
        val byId = adopted.claims.associateBy { it.id }
        assertEquals("PUBLIC", byId.getValue("mine").visibility)
        assertEquals(5, byId.getValue("mine").publishedAt)
        for (id in listOf("theirs", "unsigned")) {
            val claim = byId.getValue(id)
            assertEquals("PRIVATE", claim.visibility)
            assertNull(claim.publishedAt)
            assertNull(claim.nostrEventJson)
            assertNull(claim.videoEventJson)
            // The handles stay, for the withdrawal the restore queues: if
            // these were the rider's own videos they come down.
            assertEquals("f".repeat(64), claim.videoEventId)
            assertEquals("https://blossom.test/x", claim.blobUrl)
            assertEquals("https://upload.test", claim.blobServer)
        }
        assertEquals("https://upload.test", byId.getValue("mine").blobServer)
        assertEquals("PRIVATE", adopted.trains.single().visibility)
        assertNull(adopted.trains.single().publishedAt)
        assertNull(adopted.trains.single().videoEventJson)
        assertEquals("f".repeat(64), adopted.trains.single().videoEventId)
        assertEquals("https://upload.test", adopted.trains.single().blobServer)
        // A game move's own blob (review 0.5.2, H2) is kept only on the rider's own moves.
        val moves = adopted.gameMoves.associateBy { it.riderPubkey }
        assertEquals("c".repeat(64), moves.getValue(me).blobSha256)
        assertEquals("https://upload.test", moves.getValue(me).blobServer)
        assertNull(moves.getValue(other).blobSha256)
        assertNull(moves.getValue(other).contentKeyHex)
        assertNull(moves.getValue(other).blobServer)
    }

    @Test
    fun `a backup naming nobody withdraws what it could not show is the rider's, and only that`() {
        val withdrawals = BackupAdoption.withdrawals(manifest(), me, identity = null)
        assertEquals(setOf("theirs", "unsigned"), withdrawals.claims)
        assertEquals(setOf("t1"), withdrawals.trains)
        val named = BackupAdoption.withdrawals(manifest(), me, BackupIdentity(me))
        assertEquals(emptySet(), named.claims + named.trains)
    }

    @Test
    fun `owner-keyed rows are re-owned and stop being shared`() {
        val adopted = BackupAdoption.adopt(manifest(), me, BackupIdentity(me))
        val link = adopted.tutorialLinks.single()
        assertEquals(me, link.ownerPubkey)
        assertEquals(false, link.shared)
    }
}
