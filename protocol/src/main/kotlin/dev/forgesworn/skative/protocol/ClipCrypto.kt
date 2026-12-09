package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A blob that will not decrypt, or that has been altered. */
class ClipCryptoException(message: String) : Exception(message)

/**
 * Encryption for the Friends tier (decisions v0.2 section 2, resolution 1).
 *
 * A Friends clip gets its own random 32-byte content key, is encrypted with
 * AES-256-GCM before it goes anywhere near Blossom, and the key is delivered to
 * each friend individually inside a NIP-59 gift wrap. This mirrors Dominion's
 * model so that swapping in the Dominion library later is an adapter change,
 * and revocation is forward-only in the MVP: a friend who already has the key
 * keeps it, and a re-share means a new key and a new blob.
 *
 * ## The format
 *
 * A header, then a sequence of encrypted chunks:
 *
 * ```
 * "SKCL" | version (1) | chunk size (4, BE) | base nonce (8)
 * chunk 0 ciphertext + 16-byte tag
 * chunk 1 ...
 * ```
 *
 * Each chunk gets its own 12-byte GCM nonce: the 8-byte base followed by the
 * chunk index as a 4-byte big-endian counter. GCM is catastrophic under nonce
 * reuse, so the counter is derived rather than drawn, which makes a repeat
 * impossible rather than merely unlikely.
 *
 * The AAD for every chunk is the header, the chunk index and a flag saying
 * whether it is the last one. That binds each chunk to its position and to the
 * parameters it was encrypted under, so a blob cannot be truncated, reordered,
 * or spliced with chunks from another blob without the tag check failing.
 *
 * Chunking exists because a clip is tens of megabytes on a phone: neither side
 * has to hold the whole thing in memory, and playback could later start before
 * the download finishes.
 */
object ClipCrypto {

    private val MAGIC = byteArrayOf('S'.code.toByte(), 'K'.code.toByte(), 'C'.code.toByte(), 'L'.code.toByte())

    const val VERSION: Int = 1

    /** 1 MiB, the plaintext size of every chunk but the last. */
    const val CHUNK_SIZE: Int = 1024 * 1024

    /**
     * The largest chunk size a header may declare.
     *
     * The header is the first thing read off a blob a stranger's relay pointed
     * at, and its chunk size is what [decrypt] sizes its buffer from. 4 MiB is
     * four times what this app ever writes and small enough that a hostile
     * header cannot make a phone allocate its way into an OutOfMemoryError.
     */
    const val MAX_CHUNK_SIZE: Int = 4 * 1024 * 1024

    /** GCM's tag, appended to each chunk's ciphertext. */
    const val TAG_BYTES: Int = 16

    const val KEY_BYTES: Int = 32
    const val BASE_NONCE_BYTES: Int = 8
    const val HEADER_BYTES: Int = 4 + 1 + 4 + BASE_NONCE_BYTES

    /** The algorithm name published in the key payload. */
    const val ALGORITHM: String = "aes-256-gcm"

    private val JSON = Json { ignoreUnknownKeys = true }

    /** A fresh content key. One per clip, never reused across clips. */
    fun randomKey(): ByteArray = Entropy.bytes(KEY_BYTES)

    /** The header of an encrypted blob. */
    data class Header(val version: Int, val chunkSize: Int, val baseNonce: ByteArray) {
        fun toBytes(): ByteArray {
            val out = ByteArray(HEADER_BYTES)
            MAGIC.copyInto(out, 0)
            out[4] = version.toByte()
            writeIntBe(out, 5, chunkSize)
            baseNonce.copyInto(out, 9)
            return out
        }

        override fun equals(other: Any?): Boolean = other is Header &&
            version == other.version && chunkSize == other.chunkSize && baseNonce.contentEquals(other.baseNonce)

        override fun hashCode(): Int = (version * 31 + chunkSize) * 31 + baseNonce.contentHashCode()
    }

    /**
     * Encrypts everything in [plaintext] to [ciphertext].
     *
     * Neither stream is closed: the caller owns them, and for the Blossom
     * upload path [ciphertext] is a file the caller must flush and hash itself.
     */
    fun encrypt(
        plaintext: InputStream,
        ciphertext: OutputStream,
        key: ByteArray,
        baseNonce: ByteArray = Entropy.bytes(BASE_NONCE_BYTES),
        chunkSize: Int = CHUNK_SIZE,
    ): Header {
        require(key.size == KEY_BYTES) { "a content key is $KEY_BYTES bytes" }
        require(baseNonce.size == BASE_NONCE_BYTES) { "a base nonce is $BASE_NONCE_BYTES bytes" }
        require(chunkSize in 1..MAX_CHUNK_SIZE) { "chunk size out of range" }

        val header = Header(VERSION, chunkSize, baseNonce)
        val headerBytes = header.toBytes()
        ciphertext.write(headerBytes)

        var index = 0
        var current = ByteArray(chunkSize)
        var currentLength = readFully(plaintext, current, chunkSize)
        while (true) {
            // Look one chunk ahead: a chunk is only the last one if nothing
            // follows it, and a plaintext that is an exact multiple of the
            // chunk size otherwise looks full right up to the end.
            var next: ByteArray? = null
            var nextLength = 0
            if (currentLength == chunkSize) {
                val lookahead = ByteArray(chunkSize)
                nextLength = readFully(plaintext, lookahead, chunkSize)
                if (nextLength > 0) next = lookahead
            }
            val isLast = next == null
            ciphertext.write(seal(key, headerBytes, baseNonce, index, isLast, current.copyOf(currentLength)))
            if (isLast) break
            current = next
            currentLength = nextLength
            index++
        }
        return header
    }

    /** Decrypts [ciphertext] into [plaintext]. Throws if anything has been altered. */
    fun decrypt(ciphertext: InputStream, plaintext: OutputStream, key: ByteArray) {
        require(key.size == KEY_BYTES) { "a content key is $KEY_BYTES bytes" }

        val headerBytes = ByteArray(HEADER_BYTES)
        if (readFully(ciphertext, headerBytes, HEADER_BYTES) != HEADER_BYTES) {
            throw ClipCryptoException("the blob is too short to hold a header")
        }
        val header = parseHeader(headerBytes)

        val stream = PushbackInputStream(ciphertext, 1)
        val sealedSize = header.chunkSize + TAG_BYTES
        val buffer = ByteArray(sealedSize)
        var index = 0
        while (true) {
            val read = readFully(stream, buffer, sealedSize)
            if (read < TAG_BYTES) throw ClipCryptoException("chunk $index is truncated")
            // A full chunk that is followed by nothing is still the last one.
            val isLast = if (read < sealedSize) {
                true
            } else {
                val peek = stream.read()
                if (peek < 0) true else { stream.unread(peek); false }
            }
            val opened = open(key, headerBytes, header.baseNonce, index, isLast, buffer.copyOf(read))
            plaintext.write(opened)
            if (isLast) return
            index++
        }
    }

    fun encrypt(plaintext: ByteArray, key: ByteArray, baseNonce: ByteArray = Entropy.bytes(BASE_NONCE_BYTES), chunkSize: Int = CHUNK_SIZE): ByteArray =
        ByteArrayOutputStream().also { encrypt(ByteArrayInputStream(plaintext), it, key, baseNonce, chunkSize) }.toByteArray()

    fun decrypt(ciphertext: ByteArray, key: ByteArray): ByteArray =
        ByteArrayOutputStream().also { decrypt(ByteArrayInputStream(ciphertext), it, key) }.toByteArray()

    fun parseHeader(bytes: ByteArray): Header {
        if (bytes.size < HEADER_BYTES) throw ClipCryptoException("the blob is too short to hold a header")
        if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) throw ClipCryptoException("not a Skative encrypted clip")
        val version = bytes[4].toInt() and 0xff
        if (version != VERSION) throw ClipCryptoException("unsupported clip format version $version")
        val chunkSize = readIntBe(bytes, 5)
        // Checked before the caller allocates anything from it.
        if (chunkSize !in 1..MAX_CHUNK_SIZE) throw ClipCryptoException("implausible chunk size $chunkSize")
        return Header(version, chunkSize, bytes.copyOfRange(9, 9 + BASE_NONCE_BYTES))
    }

    // ---- Key delivery --------------------------------------------------

    /**
     * The key material a friend needs, and nothing else.
     *
     * [blobHash] is the sha256 of the **encrypted** blob, which is what Blossom
     * addresses it by and what the claim's `x` tag carries for a Friends clip.
     * A friend can therefore check they decrypted the file they were told
     * about, without the plaintext hash ever being published.
     */
    data class ClipKey(
        val blobHash: String,
        val keyHex: String,
        val algorithm: String = ALGORITHM,
        val chunkSize: Int = CHUNK_SIZE,
        /** The caption, which for a Friends clip travels inside the wrap. */
        val caption: String = "",
    ) {
        fun toJson(): JsonObject = buildJsonObject {
            put("v", VERSION)
            put("alg", algorithm)
            put("x", blobHash)
            put("key", keyHex)
            put("chunk", chunkSize)
            if (caption.isNotEmpty()) put("caption", caption)
        }

        fun key(): ByteArray = keyHex.hexToBytes()

        companion object {
            fun parse(content: String): ClipKey? = try {
                val json = JSON.parseToJsonElement(content) as? JsonObject
                val blobHash = json?.get("x")?.jsonPrimitive?.content
                val keyHex = json?.get("key")?.jsonPrimitive?.content
                if (blobHash == null || keyHex == null) {
                    null
                } else if (!HEX64.matches(blobHash) || !HEX64.matches(keyHex)) {
                    null
                } else {
                    ClipKey(
                        blobHash = blobHash.normaliseHex(),
                        keyHex = keyHex.normaliseHex(),
                        algorithm = json["alg"]?.jsonPrimitive?.content ?: ALGORITHM,
                        chunkSize = json["chunk"]?.jsonPrimitive?.int ?: CHUNK_SIZE,
                        caption = json["caption"]?.jsonPrimitive?.content ?: "",
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * The rumor to gift-wrap to one friend: the claim's own tags, with the key
     * material as the content.
     *
     * Decisions v0.2 section 6 says a Friends-tier claim is "the same rumor
     * gift-wrapped to each friend", so the shape is the claim, not a new kind.
     * The caption moves into the key JSON because the content slot is taken --
     * and because on a Friends claim the caption is private too.
     *
     * One rumor per friend, each wrapped separately: a single wrap readable by
     * several people would tell each of them who else can see it.
     */
    fun wrapKeyForFriend(
        claim: SkativeClaim,
        contentKey: ByteArray,
        blobHash: String,
        chunkSize: Int = CHUNK_SIZE,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ): UnsignedEvent {
        require(contentKey.size == KEY_BYTES) { "a content key is $KEY_BYTES bytes" }
        require(HEX64.matches(blobHash)) { "the blob hash is a sha256 in hex" }
        val payload = ClipKey(
            blobHash = blobHash.normaliseHex(),
            keyHex = contentKey.toHex(),
            chunkSize = chunkSize,
            caption = claim.caption,
        )
        return UnsignedEvent(
            kind = SkativeClaim.KIND,
            createdAt = createdAt,
            tags = claim.copy(visibility = Visibility.FRIENDS, caption = "").toTags(),
            content = payload.toJson().toString(),
        )
    }

    /** Reads back what [wrapKeyForFriend] built, once the wrap has been opened. */
    fun parseFriendRumor(rumor: UnsignedEvent): Pair<SkativeClaim, ClipKey>? {
        val claim = SkativeClaim.parse(rumor) ?: return null
        val clipKey = ClipKey.parse(rumor.content) ?: return null
        return claim.copy(caption = clipKey.caption) to clipKey
    }

    // ---- Internals -----------------------------------------------------

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    private fun nonceFor(baseNonce: ByteArray, index: Int): ByteArray {
        val nonce = ByteArray(12)
        baseNonce.copyInto(nonce, 0)
        writeIntBe(nonce, BASE_NONCE_BYTES, index)
        return nonce
    }

    private fun aad(header: ByteArray, index: Int, isLast: Boolean): ByteArray {
        val out = ByteArray(header.size + 5)
        header.copyInto(out, 0)
        writeIntBe(out, header.size, index)
        out[header.size + 4] = if (isLast) 1 else 0
        return out
    }

    private fun seal(key: ByteArray, header: ByteArray, baseNonce: ByteArray, index: Int, isLast: Boolean, chunk: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonceFor(baseNonce, index), aad(header, index, isLast)).doFinal(chunk)

    private fun open(key: ByteArray, header: ByteArray, baseNonce: ByteArray, index: Int, isLast: Boolean, chunk: ByteArray): ByteArray =
        try {
            cipher(Cipher.DECRYPT_MODE, key, nonceFor(baseNonce, index), aad(header, index, isLast)).doFinal(chunk)
        } catch (_: Exception) {
            throw ClipCryptoException("chunk $index does not authenticate: the blob or its key is wrong")
        }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(aad)
        }

    /** Reads until [length] bytes are in [buffer] or the stream ends. */
    private fun readFully(input: InputStream, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = input.read(buffer, total, length - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    private fun writeIntBe(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value ushr 24).toByte()
        out[offset + 1] = (value ushr 16).toByte()
        out[offset + 2] = (value ushr 8).toByte()
        out[offset + 3] = value.toByte()
    }

    private fun readIntBe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
