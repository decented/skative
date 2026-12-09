package dev.forgesworn.skative.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Remove on the roll shelf deletes the roll's files, and only that roll's (device check 2026-10-01). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStorageRollFilesTest {

    private val storage = MediaStorage(ApplicationProvider.getApplicationContext<Application>())

    private fun write(file: java.io.File) = file.also { it.parentFile?.mkdirs(); it.writeText("x") }

    @Test
    fun `remove deletes the roll files and spares another roll`() {
        val files = listOf(
            write(storage.takeFile("roll-1")),
            write(storage.rollThumbFile("roll-1")),
            write(storage.quickKeepMarker("roll-1")),
            write(storage.takeMarker("roll-1")),
        )
        val other = listOf(write(storage.takeFile("roll-2")), write(storage.quickKeepMarker("roll-2")))

        storage.deleteRollFiles("roll-1")

        files.forEach { assertFalse(it.exists(), "${it.name} should be gone") }
        other.forEach { assertTrue(it.exists(), "${it.name} belongs to another roll") }
    }

    @Test
    fun `remove with no files is no error`() {
        storage.deleteRollFiles("never-there")
    }
}
