package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.data.ScrapbookRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Finding a spot the way a rider types it, and finding one at all (§12).
 *
 * `COLLATE NOCASE` is a property of SQLite, not of Kotlin, so this needs a
 * real database. The rule it holds is small and the cost of getting it wrong
 * is not: the de-dupe behind
 * [dev.forgesworn.skative.data.ScrapbookRepository.spotIdFor] compared names
 * case-sensitively, so "Mile End" and "mile end" minted two spots, and a
 * rider's claims at one park ended up split across as many ids as they had
 * ways of typing it.
 */
class SpotLookupsTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)

    @Test
    fun `a name typed in another case finds the spot that is already there`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = null, precision = 0))

        assertEquals("spot-1", scrapbook.spotIdFor(null, "mile end"))
        assertEquals("spot-1", scrapbook.spotIdFor(null, "MILE END"))
        assertEquals(1, db.spotDao().count(), "a second row for the same park is the whole bug")
    }

    @Test
    fun `a name nobody has used before still mints a spot`() = runTest {
        val id = assertNotNull(scrapbook.spotIdFor(null, "Southbank"))

        assertEquals("Southbank", db.spotDao().byId(id)?.name)
    }

    @Test
    fun `one spot is read by id rather than out of the whole directory`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = "gcpv", precision = 4))
        db.spotDao().upsert(SpotEntity(id = "spot-2", name = "Southbank", geohash = null, precision = 0))

        assertEquals("Mile End", scrapbook.spot("spot-1")?.name)
        assertNull(scrapbook.spot("spot-3"), "a publish for a spot that is gone gets no spot, not a wrong one")
    }

    // §1 of the fix (bug sweep 2026-09-15, "the map of your tricks is empty"):
    // a name typed free-hand becomes a spot with no coordinate, so a clip
    // tagged at it can never draw a pin. `here` is the fix already held for
    // ranking suggestions, now also stamped onto the spot itself.

    @Test
    fun `a freshly minted spot is stamped with the rider's own fix`() = runTest {
        val id = assertNotNull(scrapbook.spotIdFor(null, "Southbank", here = "gcpvj0du"))

        val row = assertNotNull(db.spotDao().byId(id))
        assertEquals("gcpvj", row.geohash, "the phone's fix is kept no finer than a district (§4)")
        assertEquals(5, row.precision, "precision is the geohash's own length, the way Spots.kt derives it")
    }

    @Test
    fun `a freshly minted spot with no fix stays coordinate-less`() = runTest {
        val id = assertNotNull(scrapbook.spotIdFor(null, "Southbank", here = null))

        val row = assertNotNull(db.spotDao().byId(id))
        assertNull(row.geohash)
        assertEquals(0, row.precision)
    }

    // §2, the back-fill: a rider-created spot that has always had no
    // coordinate gets one the next time a clip is tagged there and a fix is
    // available -- and never in the background, only on this resolution.

    @Test
    fun `a bare rider spot is back-filled the next time it is tagged with a fix`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = null, precision = 0, source = "user"))

        val id = assertNotNull(scrapbook.spotIdFor(null, "Mile End", here = "gcpvj0du"))

        assertEquals("spot-1", id)
        val row = assertNotNull(db.spotDao().byId(id))
        assertEquals("gcpvj", row.geohash, "the phone's fix is kept no finer than a district (§4)")
        assertEquals(5, row.precision)
    }

    @Test
    fun `a bare rider spot resolved by id is back-filled too`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = null, precision = 0, source = "user"))

        val id = assertNotNull(scrapbook.spotIdFor("spot-1", null, here = "gcpvj0du"))

        assertEquals("spot-1", id)
        assertEquals("gcpvj", db.spotDao().byId(id)?.geohash)
    }

    @Test
    fun `back-fill never runs without a fix`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = null, precision = 0, source = "user"))

        scrapbook.spotIdFor(null, "Mile End", here = null)

        assertNull(db.spotDao().byId("spot-1")?.geohash)
    }

    @Test
    fun `a spot that already has a coordinate is left alone`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = "gbsuv", precision = 5, source = "user"))

        scrapbook.spotIdFor(null, "Mile End", here = "gcpvj0du")

        assertEquals("gbsuv", db.spotDao().byId("spot-1")?.geohash, "a real coordinate is never overwritten by where the rider happens to be now")
    }

    @Test
    fun `a directory spot with no coordinate is never back-filled from the rider's own fix`() = runTest {
        db.spotDao().upsert(SpotEntity(id = "spot-1", name = "Mile End", geohash = null, precision = 0, source = "osm"))

        scrapbook.spotIdFor(null, "Mile End", here = "gcpvj0du")

        assertNull(
            db.spotDao().byId("spot-1")?.geohash,
            "the directory's own park location is not the rider's to overwrite with theirs",
        )
    }
}
