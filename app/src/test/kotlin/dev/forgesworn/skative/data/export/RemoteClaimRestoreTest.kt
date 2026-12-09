package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.protocol.Events
import kotlin.test.Test
import kotlin.test.assertEquals

/** A friend's claim a backup says arrived signed and public has to be signed, by its author. */
class RemoteClaimRestoreTest {

    private val secret = ByteArray(32) { 1 }
    private val signed = Events.sign(secret, 30580, 1_700_000_000, listOf(listOf("d", "claim-9")), "")

    private fun row(eventId: String?, eventJson: String, author: String = signed.pubkey) = ManifestRemoteClaim(
        address = "30580:$author:claim-9", authorPubkey = author, claimId = "claim-9", eventId = eventId,
        eventJson = eventJson, sport = "skate", trickId = "ollie", modifierIds = "", caption = "",
        visibility = "PUBLIC", contentHash = "2".repeat(64), createdAt = 1_700_000_000, receivedAt = 1,
    )

    private fun restored(vararg rows: ManifestRemoteClaim) =
        RestorePlan.of(ScrapbookManifest(exportedAt = 1, remoteClaims = rows.toList()), RestorePlan.Existing()).newRemoteClaims

    @Test
    fun `a signed public claim by its author comes back`() {
        assertEquals(1, restored(row(signed.id, signed.toCompactJson())).size)
    }

    @Test
    fun `a public claim with no valid signature, or someone else's, does not`() {
        val forged = signed.copy(content = "edited")
        assertEquals(0, restored(row(signed.id, """{"kind":30580}""")).size)
        assertEquals(0, restored(row(forged.id, forged.toCompactJson())).size)
        assertEquals(0, restored(row(signed.id, signed.toCompactJson(), author = "c".repeat(64))).size)
    }

    @Test
    fun `a claim out of a gift wrap has nothing to check and comes back`() {
        assertEquals(1, restored(row(null, """{"kind":30580}""")).size)
    }
}
