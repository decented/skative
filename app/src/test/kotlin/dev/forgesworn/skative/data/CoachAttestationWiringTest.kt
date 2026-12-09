package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.CoachAttestationTypes
import dev.forgesworn.skative.protocol.CoachAttestations
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The seam between the two halves of §21d.
 *
 * `core` states the trust rules and `protocol` states the wire, and `core` has
 * no dependency on `protocol` -- so the four type strings exist twice. That is
 * the same arrangement `EventCancellation` has, and it needs the same test:
 * `app` is the one module that sees both, so it is the one place the two can
 * be held against each other. Without this, a rename on one side would leave
 * the store filing records under a type the resolver never asks for, and every
 * coach's badges would quietly go blank.
 */
class CoachAttestationWiringTest {

    @Test
    fun `the four type names are the same on both sides`() {
        assertEquals(CoachAttestations.TYPE_COACHES_AT, CoachAttestationTypes.COACHES_AT)
        assertEquals(CoachAttestations.TYPE_COACHED_BY, CoachAttestationTypes.COACHED_BY)
        assertEquals(CoachAttestations.TYPE_QUALIFIED, CoachAttestationTypes.QUALIFIED)
        assertEquals(CoachAttestations.TYPE_DBS, CoachAttestationTypes.DBS)
    }

    @Test
    fun `every type the wire knows has a name in core`() {
        val core = setOf(
            CoachAttestationTypes.COACHES_AT,
            CoachAttestationTypes.COACHED_BY,
            CoachAttestationTypes.QUALIFIED,
            CoachAttestationTypes.DBS,
        )
        assertEquals(core, CoachAttestations.TYPES.toSet())
    }

    @Test
    fun `a slot is one live word per issuer, type, coach and place`() {
        val issuer = "a".repeat(64)
        val coach = "b".repeat(64)
        val at = CoachesRepositorySlot(issuer, CoachAttestationTypes.COACHES_AT, coach, "osm:way:1")
        assertEquals(at, CoachesRepositorySlot(issuer.uppercase(), CoachAttestationTypes.COACHES_AT, coach, "osm:way:1"))
        // A different place, a different coach, a different issuer or a
        // different type is a different statement, and must not overwrite.
        assertNotEquals(at, CoachesRepositorySlot(issuer, CoachAttestationTypes.COACHES_AT, coach, "osm:way:2"))
        assertNotEquals(at, CoachesRepositorySlot(issuer, CoachAttestationTypes.COACHED_BY, coach, "osm:way:1"))
        assertNotEquals(at, CoachesRepositorySlot(issuer, CoachAttestationTypes.COACHES_AT, "c".repeat(64), "osm:way:1"))
        assertNotEquals(at, CoachesRepositorySlot("d".repeat(64), CoachAttestationTypes.COACHES_AT, coach, "osm:way:1"))
        assertTrue(at.contains(coach))
    }

    private fun CoachesRepositorySlot(issuer: String, type: String, coach: String, spot: String): String =
        CoachesRepository.slotOf(issuer, type, coach, spot)
}
