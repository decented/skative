package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §21d's four attestations, on the wire.
 *
 * Two of them are issued by `tools/verify/verify.mjs` on a laptop and read
 * here, so the tag shapes have to agree exactly -- an app that read `expires`
 * where the tool wrote `expiration` would show a lapsed award as current, and
 * one that expected a kind 5 where the tool re-published with `status` =
 * `revoked` would go on believing a withdrawn one forever. The fixtures below
 * are the tool's own output, tag for tag.
 */
class CoachAttestationsTest {

    private val coach = "b".repeat(64)
    private val venue = "a".repeat(64)
    private val rider = "c".repeat(64)

    private fun tag(tags: List<List<String>>, name: String): List<String>? = tags.firstOrNull { it[0] == name }

    private fun value(tags: List<List<String>>, name: String): String? = tag(tags, name)?.getOrNull(1)

    // ---- coaches-at -------------------------------------------------------

    @Test
    fun `a venue's attestation round-trips, naming the coach and the place`() {
        val record = CoachesAt(coachPubkey = coach, spotId = "osm:way:9", note = "Runs our Tuesday group.")
        val parsed = CoachesAt.parse(
            NipVa.parse(NipVa.KIND, venue, 1, record.toTags(), record.note),
            venue,
        )
        assertEquals(coach, parsed?.coachPubkey)
        assertEquals("osm:way:9", parsed?.spotId)
        assertEquals(venue, parsed?.issuerPubkey)
        assertEquals("Runs our Tuesday group.", parsed?.note)
        assertFalse(parsed?.revoked == true)
    }

    @Test
    fun `the slot is one live word per venue and coach`() {
        val tags = CoachesAt(coachPubkey = coach, spotId = "osm:way:9").toTags()
        assertEquals("dev.skative:coaches-at:osm:way:9:$coach", value(tags, "d"))
        assertEquals(CoachAttestations.TYPE_COACHES_AT, value(tags, "type"))
        assertEquals(coach, value(tags, "p"))
        assertEquals("osm:way:9", value(tags, "spot"))
        assertEquals(listOf("l", CoachAttestations.TYPE_COACHES_AT, NipVa.LABEL_NAMESPACE), tag(tags, "l"))
    }

    @Test
    fun `a d tag naming a different pair from the tags is refused`() {
        // Otherwise one venue's statement could occupy another's slot, which
        // is how a record about Asylum ends up on Rampworx's page.
        val tags = listOf(
            listOf("d", "dev.skative:coaches-at:osm:way:1:$coach"),
            listOf("type", CoachAttestations.TYPE_COACHES_AT),
            listOf("p", coach),
            listOf("spot", "osm:way:9"),
        )
        assertNull(CoachesAt.parse(NipVa.parse(NipVa.KIND, venue, 1, tags, ""), venue))
    }

    @Test
    fun `a withdrawal is the same record republished as revoked`() {
        val record = CoachesAt(coachPubkey = coach, spotId = "osm:way:9", revoked = true, reason = "no longer with us")
        val tags = record.toTags()
        assertEquals(NipVa.STATUS_REVOKED, value(tags, "status"))
        assertEquals("no longer with us", value(tags, "reason"))
        val parsed = CoachesAt.parse(NipVa.parse(NipVa.KIND, venue, 2, tags, ""), venue)
        assertTrue(parsed?.revoked == true, "a reader that ignored this would trust a withdrawn attestation forever")
        assertEquals("dev.skative:coaches-at:osm:way:9:$coach", value(tags, "d"))
    }

    @Test
    fun `an unrevoked attestation carries no status at all`() {
        assertNull(tag(CoachesAt(coachPubkey = coach, spotId = "x").toTags(), "status"))
    }

    // ---- coached-by -------------------------------------------------------

    @Test
    fun `a rider's attestation names the coach and where`() {
        val record = CoachedBy(coachPubkey = coach, spotId = "osm:way:9")
        val tags = record.toTags()
        assertEquals("dev.skative:coached-by:$coach:osm:way:9", value(tags, "d"))
        val parsed = CoachedBy.parse(NipVa.parse(NipVa.KIND, rider, 1, tags, ""), rider)
        assertEquals(coach, parsed?.coachPubkey)
        assertEquals("osm:way:9", parsed?.spotId)
        assertEquals(rider, parsed?.issuerPubkey)
    }

    @Test
    fun `the two rider-facing types are not each other`() {
        val at = CoachesAt(coachPubkey = coach, spotId = "x").toTags()
        val by = CoachedBy(coachPubkey = coach, spotId = "x").toTags()
        assertNull(CoachedBy.parse(NipVa.parse(NipVa.KIND, venue, 1, at, ""), venue))
        assertNull(CoachesAt.parse(NipVa.parse(NipVa.KIND, rider, 1, by, ""), rider))
    }

    // ---- qualified --------------------------------------------------------

    /**
     * The exact event `node verify.mjs qualified <coach> --body "Skateboard GB"
     * --level "Level 2" --expires 2028-06-30 --checked "saw the certificate"`
     * signs, tag for tag and in order.
     */
    private fun toolsQualifiedTags(): List<List<String>> = listOf(
        listOf("d", "dev.skative:qualified:$coach"),
        listOf("type", "dev.skative:qualified"),
        listOf("p", coach),
        listOf("body", "Skateboard GB"),
        listOf("level", "Level 2"),
        listOf("expiration", "1846018800"),
        listOf("expires", "2028-06-30"),
        listOf("L", "nip-va"),
        listOf("l", "dev.skative:qualified", "nip-va"),
        listOf("client", "skative"),
    )

    @Test
    fun `the builder writes exactly what the verifier tool writes`() {
        val built = CoachQualification(
            coachPubkey = coach,
            body = "Skateboard GB",
            level = "Level 2",
            expiration = 1_846_018_800,
            expires = "2028-06-30",
            checked = "saw the certificate",
        ).toTags()
        assertEquals(toolsQualifiedTags(), built)
    }

    @Test
    fun `the tool's own event parses, and its expiry is the one that works`() {
        val parsed = CoachQualification.parse(
            NipVa.parse(NipVa.KIND, venue, 1, toolsQualifiedTags(), "saw the certificate"),
            venue,
        )
        assertEquals("Skateboard GB", parsed?.body)
        assertEquals("Level 2", parsed?.level)
        // NIP-40 seconds, read through NipVa. A parser that took `expires`
        // instead would never see an award lapse.
        assertEquals(1_846_018_800L, parsed?.expiration)
        assertEquals("2028-06-30", parsed?.expires)
        assertTrue(parsed?.isValid(1_846_018_799) == true)
        assertFalse(parsed?.isValid(1_846_018_800) == true)
    }

    @Test
    fun `an award with no body or no level is not an award`() {
        val noBody = toolsQualifiedTags().filterNot { it[0] == "body" }
        assertNull(CoachQualification.parse(NipVa.parse(NipVa.KIND, venue, 1, noBody, ""), venue))
        val noLevel = toolsQualifiedTags().filterNot { it[0] == "level" }
        assertNull(CoachQualification.parse(NipVa.parse(NipVa.KIND, venue, 1, noLevel, ""), venue))
    }

    @Test
    fun `an award that does not lapse carries neither expiry tag`() {
        val tags = CoachQualification(coachPubkey = coach, body = "British Cycling", level = "BMX Freestyle").toTags()
        assertNull(tag(tags, "expiration"))
        assertNull(tag(tags, "expires"))
        assertTrue(CoachQualification.parse(NipVa.parse(NipVa.KIND, venue, 1, tags, ""), venue)?.isValid() == true)
    }

    // ---- dbs --------------------------------------------------------------

    private fun toolsDbsTags(): List<List<String>> = listOf(
        listOf("d", "dev.skative:dbs:$coach"),
        listOf("type", "dev.skative:dbs"),
        listOf("p", coach),
        listOf("date", "2026-01-15"),
        listOf("L", "nip-va"),
        listOf("l", "dev.skative:dbs", "nip-va"),
        listOf("client", "skative"),
    )

    @Test
    fun `the DBS builder writes exactly what the verifier tool writes`() {
        assertEquals(
            toolsDbsTags(),
            CoachDbs(coachPubkey = coach, date = "2026-01-15", checked = "saw the certificate and date").toTags(),
        )
    }

    @Test
    fun `a DBS is a date and nothing else`() {
        val parsed = CoachDbs.parse(NipVa.parse(NipVa.KIND, venue, 1, toolsDbsTags(), "saw it"), venue)
        assertEquals("2026-01-15", parsed?.date)
        assertEquals(venue, parsed?.issuerPubkey)
        assertTrue(toolsDbsTags().none { it[0] == "body" || it[0] == "level" || it[0] == "expiration" })
    }

    @Test
    fun `a DBS with no readable date is refused`() {
        // "DBS checked" with no date is exactly the vague reassurance §21d
        // refuses to print.
        val tags = toolsDbsTags().map { if (it[0] == "date") listOf("date", "15-01-2026") else it }
        assertNull(CoachDbs.parse(NipVa.parse(NipVa.KIND, venue, 1, tags, ""), venue))
    }

    // ---- the type roster --------------------------------------------------

    @Test
    fun `all four types are well-formed NIP-VA namespaced types`() {
        CoachAttestations.TYPES.forEach { type ->
            assertTrue(NipVa.isWellFormedType(type), "$type is not a type NIP-VA allows")
            assertTrue(type.startsWith("dev.skative:"), "$type is not namespaced to this client")
        }
        assertEquals(
            listOf(CoachAttestations.TYPE_QUALIFIED, CoachAttestations.TYPE_DBS),
            CoachAttestations.VERIFIER_ONLY_TYPES,
        )
    }

    @Test
    fun `typeOf recognises the four and nothing else`() {
        val tags = CoachesAt(coachPubkey = coach, spotId = "x").toTags()
        assertEquals(
            CoachAttestations.TYPE_COACHES_AT,
            CoachAttestations.typeOf(NipVa.parse(NipVa.KIND, venue, 1, tags, "")),
        )
        val vouch = listOf(listOf("d", "vouch:1"), listOf("type", "vouch"))
        assertNull(CoachAttestations.typeOf(NipVa.parse(NipVa.KIND, venue, 1, vouch, "")))
    }
}
