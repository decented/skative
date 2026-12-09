package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The padlock on a Friends feed card means the key is missing, and nothing
 * else (§35 item 2). It used to go up whenever a key was *held*.
 */
class FeedThumbnailTest {

    private val claim = RemoteClaim(
        address = "30580:${"a".repeat(64)}:claim-1",
        authorPubkey = "a".repeat(64),
        claimId = "claim-1",
        label = null,
        trickId = "kickflip",
        sport = "skate",
        performed = null,
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = "c".repeat(64),
        clipUrl = "https://blossom.example/clip",
        imageUrl = "https://blossom.example/sticker",
        contentHash = "b".repeat(64),
        contentKeyHex = "d".repeat(64),
        createdAt = 1,
    )

    private val opened = File("/cache/feed/sticker.jpg")

    @Test
    fun `a key is held and the sticker is open, so the sticker shows`() {
        assertEquals(FeedThumb.Picture(opened), FeedThumbnail.of(claim, opened))
    }

    @Test
    fun `a key is held and the sticker is still being opened, so no padlock`() {
        assertEquals(FeedThumb.Opening, FeedThumbnail.of(claim, decrypted = null))
        assertTrue(FeedThumbnail.wantsDecrypt(claim))
    }

    @Test
    fun `a Friends clip with no key is the one that gets the padlock`() {
        val keyless = claim.copy(contentKeyHex = null)
        assertEquals(FeedThumb.Locked, FeedThumbnail.of(keyless, decrypted = null))
        assertFalse(FeedThumbnail.wantsDecrypt(keyless))
    }

    @Test
    fun `a key held with no sticker to open is not a padlock either`() {
        assertEquals(FeedThumb.None, FeedThumbnail.of(claim.copy(imageUrl = null), decrypted = null))
    }

    @Test
    fun `a public claim's sticker is its url, loaded only over the web`() {
        val public = claim.copy(visibility = WireVisibility.PUBLIC, contentKeyHex = null)
        assertEquals(FeedThumb.Picture("https://blossom.example/sticker"), FeedThumbnail.of(public, null))
        assertEquals(FeedThumb.None, FeedThumbnail.of(public.copy(imageUrl = "file:///data/x"), null))
        assertEquals(FeedThumb.None, FeedThumbnail.of(public.copy(imageUrl = null), null))
    }

    @Test
    fun `a friend's train with its key shows its sticker`() {
        val train = claim.copy(address = "train:x", isTrain = true)
        assertEquals(FeedThumb.Picture(opened), FeedThumbnail.of(train, opened))
    }
}
