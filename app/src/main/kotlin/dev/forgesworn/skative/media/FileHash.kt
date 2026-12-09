package dev.forgesworn.skative.media

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Streaming sha256. A claim references the hash of its trimmed clip
 * (decisions-v0.2 §6), and the source video is identified by the hash of the
 * file the rider picked, so neither is ever read into memory whole.
 */
object FileHash {

    private const val BUFFER_BYTES = 64 * 1024

    fun sha256(file: File): String = file.inputStream().use(::sha256)

    fun sha256(stream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
