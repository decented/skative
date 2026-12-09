package dev.forgesworn.skative.data.db

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `SkativeDatabase.build` no longer falls back to
 * `fallbackToDestructiveMigration`: a schema bump with no migration wired in
 * must now fail loudly (Room throws when it opens the database and cannot
 * find a path from the installed version to the current one) rather than
 * silently wiping a rider's scrapbook.
 *
 * There is no `MigrationTestHelper` here -- that needs an instrumented Room
 * implementation this project does not run -- so this is the next best thing:
 * a plain JVM check that [SkativeDatabase.MIGRATIONS] actually covers every
 * consecutive version pair up to [SKATIVE_DATABASE_VERSION]. If a future
 * schema bump forgets to add a migration, this is what catches it, in a test
 * that runs in under a second rather than on a rider's phone.
 */
class SkativeDatabaseMigrationsTest {

    @Test
    fun `a migration is wired in for every consecutive version up to the current one`() {
        val covered = SkativeDatabase.MIGRATIONS.associate { it.startVersion to it.endVersion }
        for (from in 1 until SKATIVE_DATABASE_VERSION) {
            val to = from + 1
            assertEquals(to, covered[from], "no migration from $from to $to is wired into SkativeDatabase.MIGRATIONS")
        }
    }

    @Test
    fun `every migration starts and ends where its name says`() {
        assertTrue(SkativeDatabase.MIGRATIONS.isNotEmpty())
        SkativeDatabase.MIGRATIONS.forEach { migration ->
            assertEquals(migration.endVersion, migration.startVersion + 1, "migration $migration is not a single-step upgrade")
        }
    }

    @Test
    fun `the tutorial video tables are the 48 to 49 step`() {
        assertEquals(54, SKATIVE_DATABASE_VERSION)
        val step = SkativeDatabase.MIGRATIONS.single { it.startVersion == 48 }
        assertEquals(49, step.endVersion)
    }
}
