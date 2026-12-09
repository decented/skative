package dev.forgesworn.skative.net

import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.YouTubeLinks
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §32c: the title is asked of YouTube once, at save time, and nothing else is. */
class YouTubeOEmbedTest {

    private val link = assertIs<CleanResult.Ok>(YouTubeLinks.clean("https://youtu.be/dQw4w9WgXcQ?si=tracker&t=90"))

    @Test
    fun `it asks oEmbed for the canonical url and nothing else`() = runTest {
        val asked = mutableListOf<String>()
        val oembed = YouTubeOEmbed { url -> asked += url; """{"title":"How to ollie","author_name":"x"}""" }

        assertEquals("How to ollie", oembed.title(link))
        assertEquals(1, asked.size)
        val url = asked.single()
        assertTrue(url.startsWith("https://www.youtube.com/oembed?url="))
        assertTrue(url.endsWith("&format=json"))
        assertTrue("https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3DdQw4w9WgXcQ%26t%3D90" in url)
        assertTrue("tracker" !in url, "only the cleaned link is sent")
        assertTrue("thumbnail" !in url)
    }

    @Test
    fun `a title is tidied and cut`() = runTest {
        val oembed = YouTubeOEmbed { """{"title":"  How\n to   ollie ${"x".repeat(300)}"}""" }

        val title = oembed.title(link)!!
        assertTrue(title.startsWith("How to ollie "))
        assertEquals(120, title.length)
    }

    @Test
    fun `every failure is null, so the rider types one`() = runTest {
        assertNull(YouTubeOEmbed { null }.title(link))
        assertNull(YouTubeOEmbed { throw java.io.IOException("offline") }.title(link))
        assertNull(YouTubeOEmbed { "not json" }.title(link))
        assertNull(YouTubeOEmbed { "[]" }.title(link))
        assertNull(YouTubeOEmbed { """{"author":"x"}""" }.title(link))
        assertNull(YouTubeOEmbed { """{"title":""}""" }.title(link))
        assertNull(YouTubeOEmbed { """{"title":null}""" }.title(link))
        assertNull(YouTubeOEmbed { """{"title":["a"]}""" }.title(link))
    }
}
