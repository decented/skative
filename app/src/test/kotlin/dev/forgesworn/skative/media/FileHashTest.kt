package dev.forgesworn.skative.media

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FileHashTest {

    @Test
    fun `hashes the empty input to the known sha256`() {
        val file = File.createTempFile("skative", ".bin").also { it.deleteOnExit() }
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", FileHash.sha256(file))
    }

    @Test
    fun `hashes a known string to the known sha256`() {
        val file = File.createTempFile("skative", ".bin").also { it.deleteOnExit() }
        file.writeText("abc")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", FileHash.sha256(file))
    }

    @Test
    fun `hashes data larger than one buffer`() {
        val file = File.createTempFile("skative", ".bin").also { it.deleteOnExit() }
        file.writeBytes(ByteArray(300_000) { (it % 251).toByte() })
        val hash = FileHash.sha256(file)
        assertEquals(64, hash.length)
        assertEquals(hash, FileHash.sha256(file))
    }
}
