package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A friend's or a stranger's clip on a neighbouring row draws its feed card's
 * picture rather than black (navigation overhaul §4), by the card's own rules.
 */
class RemotePostersTest {

    private val friendsClaim = RemoteClaim(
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

    private fun row(image: String?) = PublicFeedEntity(
        id = "e1",
        kind = 34235,
        authorPubkey = "b".repeat(64),
        createdAt = 1,
        title = "",
        videoUrl = "https://video.example/e1.mp4",
        imageUrl = image,
        dim = null,
        durationSeconds = null,
    )

    @Test
    fun `a friend's sticker this phone has opened is the poster, as a file path`() {
        val opened = File("/cache/feed/sticker.jpg")
        assertEquals(opened.absolutePath, RemotePosters.friend(friendsClaim, opened))
        assertFalse(RemotePosters.isUrl(RemotePosters.friend(friendsClaim, opened)!!))
    }

    @Test
    fun `an encrypted sticker not opened yet is no poster, because the url is ciphertext`() {
        assertNull(RemotePosters.friend(friendsClaim, decrypted = null))
        assertNull(RemotePosters.friend(friendsClaim.copy(contentKeyHex = null), decrypted = null), "key missing: the padlock's case")
    }

    @Test
    fun `a public claim's clear sticker is the poster, from a web url only`() {
        val public = friendsClaim.copy(visibility = WireVisibility.PUBLIC, contentKeyHex = null)
        assertEquals("https://blossom.example/sticker", RemotePosters.friend(public, null))
        assertTrue(RemotePosters.isUrl(RemotePosters.friend(public, null)!!))
        assertNull(RemotePosters.friend(public.copy(imageUrl = "file:///data/data/x/secret.jpg"), null))
        assertNull(RemotePosters.friend(public.copy(imageUrl = null), null))
    }

    @Test
    fun `an Everyone clip's poster is its event's image, from a web url only`() {
        assertEquals("https://img.example/e1.jpg", RemotePosters.everyone(row("https://img.example/e1.jpg")))
        assertNull(RemotePosters.everyone(row("file:///sdcard/e1.jpg")), "a stranger's event never points the app at a file")
        assertNull(RemotePosters.everyone(row(null)))
    }
}
