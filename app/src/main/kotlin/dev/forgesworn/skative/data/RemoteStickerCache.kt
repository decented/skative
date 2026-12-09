package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.Digests
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.social.OffersRepository
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.decryptTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/**
 * A friend's sticker, opened with the key that came with their clip (§35 item 2).
 *
 * A Friends claim's sticker is encrypted under the clip's own key -- it is a
 * frame of the clip, and a plain one would put somebody's face at a spot on a
 * date on a public blob store. The Friends feed held that key and drew a
 * padlock anyway, because nothing ever fetched the sticker and opened it. This
 * is the offers inbox's sticker fetch ([OffersRepository.fetchSticker]) for a
 * row of the feed, with the same limits: https only, the same size ceiling,
 * and the plaintext in the cache directory, never the scrapbook.
 *
 * There is no digest on the wire for a sticker, so AES-GCM is the integrity
 * check: a blob that is not the one the key was made for does not decrypt, and
 * nothing is shown.
 */
class RemoteStickerCache(
    private val cacheDir: File,
    private val blossom: BlossomClient,
) {

    /**
     * Stickers this process has already tried and failed to open, so a card
     * scrolling back into view does not download a broken one again. A
     * failure is quiet and stays failed until the next launch -- a rider on
     * no signal still sees who it is from. A fetch that was merely
     * *cancelled* (the card scrolled off) is not a failure and is forgotten,
     * so the next time the card appears it is tried again.
     */
    private val attempted = Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * The name a sticker is kept under: a digest of its url and its key.
     *
     * Not the claim's address. A friend who edits a claim and re-shares it
     * sends a new sticker blob (a Blossom url names its bytes) and possibly a
     * new key, and a cache keyed by the address went on serving the old
     * frame for ever after.
     */
    internal fun keyFor(claim: RemoteClaim): String? {
        val url = claim.imageUrl ?: return null
        val key = claim.contentKeyHex ?: return null
        return keyFor(url, key)
    }

    companion object {
        fun keyFor(url: String?, key: String?): String? =
            if (url == null || key == null) null else Digests.sha256("$url\n${key.lowercase()}".toByteArray(Charsets.UTF_8)).toHex()

        fun deleteCached(cacheDir: File, name: String) {
            for (suffix in listOf("-sticker.jpg", "-sticker.blob")) {
                File(cacheDir, name + suffix).delete()
                File(cacheDir, name + suffix + BlossomClient.PART_SUFFIX).delete()
            }
        }
    }

    private fun fileFor(name: String) = File(cacheDir, "$name-sticker.jpg")

    /** The decrypted sticker, if this device already has a whole one. */
    fun cached(claim: RemoteClaim): File? =
        keyFor(claim)?.let(::fileFor)?.takeIf { RemoteClipCache.isWhole(it) }

    /** Fetches and opens the sticker, once per process; null when it cannot be had. */
    suspend fun fetch(claim: RemoteClaim): File? = withContext(Dispatchers.IO) {
        cached(claim)?.let { return@withContext it }
        val name = keyFor(claim) ?: return@withContext null
        val url = requireNotNull(claim.imageUrl)
        val key = requireNotNull(claim.contentKeyHex)
        if (!attempted.add(name)) return@withContext null
        val encrypted = File(cacheDir, "$name-sticker.blob")
        try {
            blossom.download(
                url = url,
                destination = encrypted,
                requireHttps = true,
                maxBytes = OffersRepository.MAX_STICKER_BYTES,
            )
            val plain = fileFor(name)
            decryptTo(encrypted, plain, key)
            plain
        } catch (cancelled: CancellationException) {
            // Not a failure of the sticker: the card went away. Forget the
            // attempt so it is tried again when the card comes back.
            attempted.remove(name)
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            encrypted.delete()
        }
    }
}
