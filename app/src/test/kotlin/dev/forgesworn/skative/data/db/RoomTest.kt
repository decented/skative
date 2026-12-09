package dev.forgesworn.skative.data.db

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A real Room database, on the JVM.
 *
 * Everything about a cascade, a REPLACE or a `COLLATE` is a property of
 * SQLite rather than of Kotlin, so the only test that can hold this app to
 * them is one that opens an actual database. Robolectric supplies the Android
 * framework and its own SQLite so that happens in `test` rather than
 * `androidTest`: there is no device in this build, and a rule nothing runs is
 * not a rule.
 *
 * In-memory and per-test: a database that starts empty is a database whose
 * failures name themselves.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: `SkativeApplication.onCreate` builds the whole
// container, which mints an identity in the Android keystore, and there is no
// keystore in a JVM sandbox. These tests are about SQLite and want none of it.
@Config(application = Application::class)
abstract class RoomTest {

    protected lateinit var db: SkativeDatabase

    @Before
    fun openDatabase() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SkativeDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun closeDatabase() {
        db.close()
    }
}
