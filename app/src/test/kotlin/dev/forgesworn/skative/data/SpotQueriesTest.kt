package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Filters a relay will actually answer (§12, §13, review round 2).
 *
 * NIP-01 indexes **single-letter** tags and nothing else. `#spot` is four
 * letters, so a relay is entitled to ignore it -- and the ones that do not
 * ignore it reject the REQ instead. Either way the two subscriptions built on
 * it returned nothing: a park's ownership claims and "what is on at my parks"
 * both quietly answered empty on every relay in the default set.
 *
 * The values were always there to query by. An ownership attestation's `d` is
 * `ownership:<spot id>` (a verifier's is `verifier:<spot id>`), and a Skative
 * calendar event already carries `g` at the spot's own precision-8 geohash --
 * about twenty metres, which is one park. The `spot` tag stays on the wire for
 * readers; only what is asked for changes.
 */
class SpotQueriesTest {

    @Test
    fun `an ownership query asks for both kinds of attestation about each spot`() {
        assertEquals(
            listOf(
                "ownership:osm:way:1",
                "verifier:osm:way:1",
                "ownership:osm:way:2",
                "verifier:osm:way:2",
            ),
            SpotQueries.ownershipIdentifiers(listOf("osm:way:1", "osm:way:2")),
        )
    }

    @Test
    fun `every value is a d tag, which is a letter a relay indexes`() {
        SpotQueries.ownershipIdentifiers(listOf("osm:way:1")).forEach {
            assertTrue(it.startsWith("ownership:") || it.startsWith("verifier:"))
        }
    }

    @Test
    fun `blank and duplicate spot ids are dropped rather than sent`() {
        assertEquals(
            listOf("ownership:a", "verifier:a"),
            SpotQueries.ownershipIdentifiers(listOf("a", "", "   ", "a")),
        )
    }

    @Test
    fun `no spots means no filter at all`() {
        assertTrue(SpotQueries.ownershipIdentifiers(emptyList()).isEmpty())
    }

    @Test
    fun `events at my parks are asked for by the spot's own geohash`() {
        // Precision 8 is about twenty metres, so it names one park rather than
        // a region -- and `g` is a letter, unlike `spot`.
        assertEquals(
            listOf("gcpvj27h", "u10hfr2c"),
            SpotQueries.spotGeohashes(listOf("gcpvj27h", "u10hfr2c", "gcpvj27h", "", "gcpv")),
        )
    }

    @Test
    fun `a geohash too short to name one spot is not sent`() {
        // Precision 4 is twenty kilometres. Asking for that under the "my
        // parks" filter would be a second, much wider regional query.
        assertTrue(SpotQueries.spotGeohashes(listOf("gcpv", "gcpvj2")).isEmpty())
    }
}
