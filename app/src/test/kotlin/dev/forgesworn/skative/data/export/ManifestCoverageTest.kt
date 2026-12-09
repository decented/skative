package dev.forgesworn.skative.data.export

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every table that says it is in the backup really is in the backup.
 *
 * This has now gone wrong three times in the same shape: a DAO grows a
 * `SELECT * FROM <table>` documented "for the export", nothing ever calls it,
 * and the rider's rows are silently absent from their only backup --
 * `GameDao` in round 5, `ClipOfferDao` and `SessionAttendeeDao` in round 6. A
 * query with no callers is invisible to the compiler and to every other test,
 * so the doc comment is the only thing that says what it is for, and this is
 * what holds it to it.
 *
 * [MANIFEST_FIELD_FOR] is deliberately hand-written: adding a table to the
 * export means naming the manifest field it lands in, and a table with no
 * entry fails here rather than being quietly forgotten.
 */
class ManifestCoverageTest {

    /** Table name in the `all()` query, to the [ScrapbookManifest] field it becomes. */
    private val manifestFieldFor = mapOf(
        "source_videos" to "sourceVideos",
        "clips" to "clips",
        "sessions" to "sessions",
        "spots" to "spots",
        "claims" to "claims",
        "trick_goals" to "goals",
        "trains" to "trains",
        "train_segments" to "trainSegments",
        "lines" to "lines",
        "line_segments" to "lineSegments",
        "games" to "games",
        "game_moves" to "gameMoves",
        "game_angle_requests" to "gameAngleRequests",
        "game_bags" to "gameBags",
        "friends" to "friends",
        "remote_claims" to "remoteClaims",
        "vouches" to "vouches",
        "sponsorships" to "sponsorships",
        "clip_offers" to "clipOffers",
        "session_attendees" to "sessionAttendees",
        "remote_trains" to "remoteTrains",
        "deleted_games" to "deletedGames",
        "tutorial_links" to "tutorialLinks",
        "tutorial_videos" to "tutorialVideos",
    )

    /**
     * Tables that are deliberately not in the backup, each with why. A tutorial
     * table that is in neither this map nor [manifestFieldFor] fails
     * `every tutorial table is either exported or excluded with a reason`,
     * which is the point.
     */
    private val notExported = mapOf(
        "tutorial_link_tombstones" to
            "the same bookkeeping for saved YouTube links: a phone's own record of what a friend withdrew, pruned after 30 days",
        "tutorial_video_tombstones" to
            "a phone's own record of what a friend withdrew, pruned after 30 days; a restore starts without it " +
            "and the sender's next re-send is what matters",
        "tutorial_marks" to
            "other riders' statements that a tutorial of the rider's worked for them, held by this phone alone; " +
            "they are not the rider's scrapbook, and each friend can mark again",
    )

    /**
     * `SELECT * FROM <table>`, optionally narrowed by a `WHERE`: the export of
     * a table that also holds rows that must not be in the backup (a friend's
     * saved links beside the rider's own) says which in the query.
     */
    private val selectAll = Regex("""@Query\("SELECT \* FROM (\w+)(?: WHERE [^"]*)?"\)""")

    /**
     * The tables one DAO file declares an `all()` for and says is for the
     * export.
     *
     * A line scan rather than one regex over the file: the shape is always the
     * same three lines -- a doc comment mentioning the export, the query, then
     * `fun all(` -- and a pattern that spans a KDoc comment is the kind that
     * takes a minute to fail.
     */
    private fun exportedTables(source: String): List<String> {
        val lines = source.lines()
        return lines.indices.mapNotNull { index ->
            val table = selectAll.find(lines[index])?.groupValues?.get(1) ?: return@mapNotNull null
            val declaresAll = lines.drop(index + 1).take(3).any { it.contains("fun all(") }
            val saysExport = lines.take(index).takeLast(8)
                .takeLastWhile { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
                .any { it.contains("export", ignoreCase = true) }
            table.takeIf { declaresAll && saysExport }
        }
    }

    private fun daoSources(): List<File> {
        val relative = "app/src/main/kotlin/dev/forgesworn/skative/data/db"
        var here: File? = File(System.getProperty("user.dir")).absoluteFile
        while (here != null) {
            val dir = File(here, relative)
            if (dir.isDirectory) return dir.listFiles().orEmpty().filter { it.extension == "kt" }
            here = here.parentFile
        }
        fail("could not find $relative from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `every table whose all() is for the export is in the manifest`() {
        val fields = ScrapbookManifest::class.java.declaredFields.map { it.name }.toSet()
        val sources = daoSources()
        assertTrue(sources.isNotEmpty(), "no DAO sources to read")

        val tables = sources.flatMap { exportedTables(it.readText()) }.distinct()

        assertTrue(
            "clip_offers" in tables && "session_attendees" in tables && "games" in tables && "tutorial_links" in tables && "lines" in tables && "line_segments" in tables,
            "the scan stopped finding the DAOs it is meant to police; found $tables",
        )

        tables.forEach { table ->
            val field = manifestFieldFor[table]
                ?: fail("`$table` has an all() for the export and no manifest field named for it")
            assertTrue(field in fields, "ScrapbookManifest has no `$field` for `$table`")
        }
    }

    @Test
    fun `every tutorial table is either exported or excluded with a reason`() {
        val entities = daoSources().first { it.name == "Entities.kt" }.readText()
        val tutorialTables = Regex("""@Entity\(\s*tableName = "(tutorial_\w+)"""").findAll(entities).map { it.groupValues[1] }.toSet()

        assertTrue(
            tutorialTables.containsAll(setOf("tutorial_links", "tutorial_videos", "tutorial_video_tombstones", "tutorial_marks")),
            "the scan stopped finding the tutorial tables; found $tutorialTables",
        )
        tutorialTables.forEach { table ->
            val where = listOfNotNull("exported".takeIf { table in manifestFieldFor }, "excluded".takeIf { table in notExported })
            assertTrue(where.size == 1, "`$table` must be in exactly one of the export map and the excluded-with-reason map, was in $where")
        }
        notExported.forEach { (table, reason) -> assertTrue(reason.isNotBlank(), "`$table` is excluded without a reason") }
    }

    @Test
    fun `the tables a backup leaves out have no all() for the export`() {
        val exported = daoSources().flatMap { exportedTables(it.readText()) }.toSet()
        notExported.keys.forEach { table ->
            assertTrue(table !in exported, "`$table` is excluded from the backup but has an all() for the export")
        }
        // The one query for the uploaded tutorials is own uploads only: a friend's are theirs to send again.
        val daos = daoSources().first { it.name == "Daos.kt" }.readText()
        assertTrue(
            daos.contains("""@Query("SELECT * FROM tutorial_videos WHERE fromPubkey = ''")"""),
            "the uploaded tutorials' export must leave received rows out, in the query itself",
        )
    }
}
