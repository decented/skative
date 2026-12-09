package dev.forgesworn.skative.data

import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.hexToBytes
import dev.forgesworn.skative.social.RemoteClaim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Somebody else's clip, on this device only for as long as the OS allows.
 *
 * The decrypted file lands in the cache directory and never in the scrapbook:
 * it is their clip, not the rider's, and the OS is free to reclaim it. Pulled
 * out of the old remote-clip screen when the player took that screen's place
 * (§20b) so that the download rules -- which are the whole of the caution here
 * -- have one home rather than one per screen that plays a stranger's video.
 *
 * Every url this handles arrived on an event somebody else signed, and for a
 * claim opened from the Everyone feed that somebody is a stranger. So three
 * rules, and none of them is about trusting the author:
 *
 * - **https only.** A url in the clear is a url anyone on the network can
 *   answer, and this device is about to write the answer to disk.
 * - **A size ceiling.** Blossom is addressed by hash, so a server that wants
 *   to fill the phone's storage need only keep sending; the cap is the same
 *   one an offer's blob gets.
 * - **A hash to check it against.** A blob is only worth anything if it is the
 *   blob the claim named. A claim with a `url` and no `x` is one this device
 *   cannot verify at all, and it is refused rather than fetched --
 *   `SkativeClaim.parse` stays lenient, because a claim missing one tag is
 *   still a trick that happened and still belongs in the feed.
 */
class RemoteClipCache(
    private val cacheDir: File,
    private val blossom: BlossomClient,
) {

    /**
     * Digests already checked, so a deck rebuild does not re-hash a hundred
     * megabytes of video per page. Keyed by path, stamped with the size and
     * modification time that were verified: a file that changes underneath
     * this is checked again.
     */
    private val verified = ConcurrentHashMap<String, String>()

    /** The playable file for a claim, if this device already has a whole one. */
    fun cached(claim: RemoteClaim): File? = cached(claim.cacheKey, claim.clipHash, claim.isEncrypted)

    /**
     * The playable file kept under [cacheKey], if this device already has a
     * whole one. [blobHash] is the digest the ciphertext has to have when a
     * still-encrypted blob is what is there.
     *
     * The blob itself is playable only when it was never [encrypted]. For an
     * encrypted item a `.blob` is ciphertext a decrypt never finished with --
     * the process died between the download and the clean-up -- and handing
     * it to a player is a video that will not play and no fetch on offer.
     */
    fun cached(cacheKey: String, blobHash: String?, encrypted: Boolean): File? {
        // The decrypted clip. Its own digest is not the claim's `x` -- that
        // names the *ciphertext* -- so being whole is all there is to check.
        val plain = File(cacheDir, "$cacheKey.mp4")
        if (isPlayable(plain)) return plain
        if (encrypted) return null
        // The blob, which is addressed by hash, so it is checked against the
        // one the claim named before a byte of it is played.
        val blob = File(cacheDir, "$cacheKey.blob")
        return blob.takeIf { isPlayable(it, blobHash) }
    }

    /** Forgets whatever is kept under [cacheKey]: the decrypted file, the blob, and any half-written part. */
    fun evict(cacheKey: String) = deleteCached(cacheDir, cacheKey)

    /**
     * [Companion.accepts], with the digest remembered.
     *
     * A file whose hash is wrong is deleted rather than merely refused: it is
     * not the blob the claim named, nothing will ever accept it, and leaving
     * it there is a re-hash of a video on every rebuild of the deck.
     */
    private fun isPlayable(file: File, expectedSha256: String? = null): Boolean {
        if (!isWhole(file)) return false
        if (expectedSha256 == null) return true
        val stamp = "${file.length()}@${file.lastModified()}:${expectedSha256.lowercase()}"
        if (verified[file.absolutePath] == stamp) return true
        if (!accepts(file, expectedSha256)) {
            file.delete()
            verified.remove(file.absolutePath)
            return false
        }
        verified[file.absolutePath] = stamp
        return true
    }

    /**
     * Downloads the blob, decrypting it first if it came with a key.
     *
     * Returns the path of something playable. Throws with a readable message
     * where the claim itself makes the fetch impossible, because "nothing
     * happened" on a tap is the worst of the answers available.
     */
    suspend fun fetch(claim: RemoteClaim, onProgress: (Int) -> Unit = {}): String {
        cached(claim)?.let { return it.absolutePath }
        val url = claim.clipUrl ?: throw IOException("There is no clip on this claim.")
        val expected = claim.clipHash
            ?: throw IOException("This claim does not say what its clip should be, so it was not fetched.")
        // Named after a digest of the claim address, never after the `d` tag:
        // that is a string the claim's author chose.
        return fetchBlob(claim.cacheKey, expected, url, claim.contentKeyHex,
            if (claim.isPart) dev.forgesworn.skative.social.PartPublisher.MAX_DOWNLOAD_BYTES else MAX_CLIP_BYTES, onProgress)
    }

    /**
     * The download, decrypt and hash check of one blob, kept under [cacheKey]:
     * what a claim's [fetch] and a tutorial video both do (§29a). [hash] is
     * the ciphertext's sha256 and [url] is https or refused; [keyHex] is the
     * content key, or null for a blob that was never encrypted; [maxBytes] is
     * how much of somebody else's video this device will write.
     *
     * Returns the path of the decrypted file, or the downloaded blob itself
     * when there is no key. A whole copy already kept is returned as it is.
     */
    suspend fun fetchBlob(
        cacheKey: String,
        hash: String,
        url: String,
        keyHex: String?,
        maxBytes: Long,
        onProgress: (Int) -> Unit = {},
    ): String {
        cached(cacheKey, hash, encrypted = keyHex != null)?.let { return it.absolutePath }
        cacheDir.mkdirs()
        val downloaded = File(cacheDir, "$cacheKey.blob")
        blossom.download(
            url = url,
            destination = downloaded,
            expectedSha256 = hash,
            requireHttps = true,
            maxBytes = maxBytes,
        ) { read, total ->
            if (total > 0) onProgress(((read * 100) / total).toInt().coerceIn(0, 100))
        }
        if (keyHex == null) return downloaded.absolutePath
        val plain = File(cacheDir, "$cacheKey.mp4")
        // The decrypt gets the same treatment as the download, and for the
        // same reason: it is cancellable, and half a plaintext left at the
        // name [cached] looks under is a clip that plays as a broken file
        // for ever after. Its digest is nobody's -- the claim's `x` names the
        // ciphertext -- so being whole is the only check there can be, which
        // makes finishing before taking the name the whole of the rule.
        val partial = File(cacheDir, plain.name + BlossomClient.PART_SUFFIX)
        withContext(Dispatchers.IO) {
            var decrypted = false
            try {
                downloaded.inputStream().use { input ->
                    partial.outputStream().use { output ->
                        ClipCrypto.decrypt(input, output, keyHex.hexToBytes())
                    }
                }
                plain.delete()
                if (!partial.renameTo(plain)) throw IOException("could not put the decrypted clip in place")
                decrypted = true
            } finally {
                if (!decrypted) partial.delete()
                // The ciphertext goes whatever happened, and in the `finally`
                // rather than after the rename: a swipe away between the two
                // used to leave the blob sitting beside its own plaintext,
                // doubling what a friend's clip costs until the OS reclaimed
                // it. Nothing reads it again either way -- a retry downloads
                // it afresh, and it is addressed by a hash that is checked.
                downloaded.delete()
            }
        }
        return plain.absolutePath
    }

    companion object {
        /**
         * Whether a file in the cache is one this device may hand to a player.
         *
         * Three rules, and they are all about a download that did not finish.
         * A file of no length is nothing. A file with a `.part` beside it is
         * one somebody is still writing, or stopped writing when the rider
         * swiped away -- [BlossomClient] downloads to that name and moves the
         * file into place only when it is whole, so the two never coexist for
         * a finished fetch. And where the claim said what the blob's digest
         * should be, that is checked before a byte of it is played: a blob is
         * only worth anything if it is the blob the claim named.
         *
         * Pure, and static, so the rule can be read and tested on files in a
         * temporary directory without a Blossom server behind it.
         */
        internal fun accepts(file: File, expectedSha256: String? = null, parent: File? = file.parentFile): Boolean {
            if (!isWhole(file, parent)) return false
            if (expectedSha256 == null) return true
            return FileHash.sha256(file).equals(expectedSha256, ignoreCase = true)
        }

        /** The cheap half of [accepts]: a file that is there, has bytes, and is nobody's half-download. */
        internal fun isWhole(file: File, parent: File? = file.parentFile): Boolean =
            file.isFile && file.length() > 0 && !File(parent, file.name + BlossomClient.PART_SUFFIX).exists()

        /** Removes the files [cacheKey] names in [cacheDir]: its decrypted copy, its blob and any half-written part. */
        fun deleteCached(cacheDir: File, cacheKey: String) {
            for (name in listOf("$cacheKey.mp4", "$cacheKey.blob")) {
                File(cacheDir, name).delete()
                File(cacheDir, name + BlossomClient.PART_SUFFIX).delete()
            }
        }

        /** Where a fetched clip has always lived, kept so nothing already on the device is orphaned. */
        const val DIRECTORY: String = "feed"

        /**
         * As much of somebody else's clip as this device will write to disk.
         *
         * Generous -- a couple of minutes of phone video -- because refusing a
         * real clip is a worse failure than storing a large one. It is a
         * ceiling, not a budget.
         */
        const val MAX_CLIP_BYTES: Long = 256L * 1024 * 1024
    }
}
