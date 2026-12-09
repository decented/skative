package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** §32b: the link cleaner is an allow-list, and every accepted form comes out as one canonical URL. */
class YouTubeLinksTest {

    private val id = "dQw4w9WgXcQ"
    private val list = "PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf"

    private fun canonical(input: String): String? =
        (YouTubeLinks.clean(input) as? CleanResult.Ok)?.url

    private fun assertRefused(input: String) {
        val result = YouTubeLinks.clean(input)
        assertIs<CleanResult.Refused>(result, "should be refused: $input but was $result")
        assertEquals("YouTube links only", result.reason)
    }

    // ---- every accepted form -------------------------------------------------

    @Test
    fun `a watch link on each host comes out canonical`() {
        val want = "https://www.youtube.com/watch?v=$id"
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id"))
        assertEquals(want, canonical("https://youtube.com/watch?v=$id"))
        assertEquals(want, canonical("https://m.youtube.com/watch?v=$id"))
        assertEquals(want, canonical("https://YouTube.com/watch?v=$id"), "the host is not case sensitive")
    }

    @Test
    fun `a short youtu be link`() {
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("https://youtu.be/$id"))
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("https://youtu.be/$id/"))
    }

    @Test
    fun `shorts, live and embed links`() {
        val want = "https://www.youtube.com/watch?v=$id"
        assertEquals(want, canonical("https://www.youtube.com/shorts/$id"))
        assertEquals(want, canonical("https://m.youtube.com/shorts/$id"))
        assertEquals(want, canonical("https://www.youtube.com/live/$id"))
        assertEquals(want, canonical("https://www.youtube.com/embed/$id"))
        assertEquals(want, canonical("https://www.youtube-nocookie.com/embed/$id"))
        assertEquals(want, canonical("https://youtube-nocookie.com/embed/$id"))
    }

    @Test
    fun `a shorts link with a query keeps only what is allowed`() {
        assertEquals(
            "https://www.youtube.com/watch?v=$id",
            canonical("https://www.youtube.com/shorts/$id?feature=share&si=abc123"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=$id&t=15",
            canonical("https://www.youtube.com/shorts/$id?t=15&utm_source=x"),
        )
    }

    @Test
    fun `a playlist`() {
        assertEquals(
            "https://www.youtube.com/playlist?list=$list",
            canonical("https://www.youtube.com/playlist?list=$list"),
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=$list",
            canonical("https://m.youtube.com/playlist?list=$list&si=zzz"),
        )
        val result = YouTubeLinks.clean("https://www.youtube.com/playlist?list=$list")
        assertIs<CleanResult.Playlist>(result)
        assertEquals(list, result.listId)
    }

    @Test
    fun `a playlist inside a video keeps both`() {
        assertEquals(
            "https://www.youtube.com/watch?v=$id&list=$list",
            canonical("https://www.youtube.com/watch?v=$id&list=$list&index=3&pp=ygU"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=$id&list=$list",
            canonical("https://youtu.be/$id?list=$list"),
        )
        val result = YouTubeLinks.clean("https://www.youtube.com/watch?v=$id&list=$list")
        assertIs<CleanResult.Video>(result)
        assertEquals(id, result.videoId)
        assertEquals(list, result.listId)
    }

    @Test
    fun `a watch link with a list and no video is the playlist`() {
        assertEquals(
            "https://www.youtube.com/playlist?list=$list",
            canonical("https://www.youtube.com/watch?list=$list"),
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=$list",
            canonical("https://www.youtube-nocookie.com/embed/videoseries?list=$list"),
        )
    }

    @Test
    fun `an embed of the literal word videoseries is no video`() {
        // "videoseries" is eleven characters, so it passes the id pattern and must be caught by name.
        assertRefused("https://www.youtube.com/embed/videoseries")
    }

    // ---- what is dropped ------------------------------------------------------

    @Test
    fun `trackers are dropped`() {
        val want = "https://www.youtube.com/watch?v=$id"
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&si=AbCdEf"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&pp=ygUGb2xsaWU%3D"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&feature=youtu.be"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&utm_source=a&utm_medium=b&utm_campaign=c"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&fbclid=IwAR0"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&ab_channel=Someone"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id&brandNewTracker=1"))
        assertEquals(want, canonical("https://www.youtube.com/watch?v=$id#fragment"))
    }

    @Test
    fun `the input need not be tidy`() {
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("  https://youtu.be/$id\n"))
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("youtu.be/$id"), "pasted without a scheme")
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("www.youtube.com/watch?v=$id"))
    }

    @Test
    fun `http becomes https`() {
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("http://www.youtube.com/watch?v=$id"))
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("http://youtu.be/$id"))
    }

    // ---- start times ----------------------------------------------------------

    @Test
    fun `a start time in every format becomes seconds`() {
        fun at(query: String) = canonical("https://www.youtube.com/watch?v=$id&$query")
        val base = "https://www.youtube.com/watch?v=$id"
        assertEquals("$base&t=90", at("t=90"))
        assertEquals("$base&t=90", at("t=90s"))
        assertEquals("$base&t=90", at("t=1m30s"))
        assertEquals("$base&t=120", at("t=2m"))
        assertEquals("$base&t=3723", at("t=1h2m3s"))
        assertEquals("$base&t=90", at("start=90"))
        assertEquals("$base&t=45", at("t=45&start=90"), "t wins over start")
        assertEquals("$base&t=90", canonical("https://youtu.be/$id?t=90"))
        assertEquals("$base&t=90", canonical("https://www.youtube.com/embed/$id?start=90"))
    }

    @Test
    fun `a bad or zero start time is dropped, and the link is kept`() {
        val base = "https://www.youtube.com/watch?v=$id"
        assertEquals(base, canonical("$base&t=0"))
        assertEquals(base, canonical("$base&t=abc"))
        assertEquals(base, canonical("$base&t=-5"))
        assertEquals(base, canonical("$base&t=1m30"))
        assertEquals(base, canonical("$base&t="))
        assertEquals(base, canonical("$base&t=99999999"), "a start time past a day is not a start time")
    }

    @Test
    fun `a time goes with its video, not its playlist`() {
        assertEquals(
            "https://www.youtube.com/watch?v=$id&list=$list&t=30",
            canonical("https://www.youtube.com/watch?v=$id&list=$list&t=30"),
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=$list",
            canonical("https://www.youtube.com/playlist?list=$list&t=30"),
        )
    }

    // ---- bad ids --------------------------------------------------------------

    @Test
    fun `a video id has to be exactly eleven characters of the id alphabet`() {
        assertRefused("https://www.youtube.com/watch?v=short")
        assertRefused("https://www.youtube.com/watch?v=${id}X")
        assertRefused("https://www.youtube.com/watch?v=dQw4w9WgXc!")
        assertRefused("https://www.youtube.com/watch?v=dQw4w9WgXc%20")
        assertRefused("https://www.youtube.com/watch?v=")
        assertRefused("https://www.youtube.com/watch")
        assertRefused("https://youtu.be/")
        assertRefused("https://youtu.be/short")
        assertRefused("https://www.youtube.com/shorts/short")
        assertRefused("https://www.youtube.com/embed/")
        assertRefused("https://www.youtube.com/watch?v=<script>x</script>")
    }

    @Test
    fun `a bad id is refused even when the playlist beside it is fine`() {
        assertRefused("https://www.youtube.com/watch?v=bad&list=$list")
    }

    @Test
    fun `a bad playlist id is refused`() {
        assertRefused("https://www.youtube.com/playlist?list=")
        assertRefused("https://www.youtube.com/playlist?list=a")
        assertRefused("https://www.youtube.com/playlist")
        assertRefused("https://www.youtube.com/playlist?list=${"x".repeat(65)}")
        assertRefused("https://www.youtube.com/playlist?list=PL%2Fevil")
        assertRefused("https://www.youtube.com/playlist?list=PL abc")
    }

    @Test
    fun `a bad playlist riding on a good video is dropped, not refused`() {
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("https://www.youtube.com/watch?v=$id&list=a"))
    }

    // ---- lookalike hosts and other shapes ---------------------------------------

    @Test
    fun `lookalike hosts are refused`() {
        assertRefused("https://youtube.com.evil.example/watch?v=$id")
        assertRefused("https://www.youtube.com.evil.example/watch?v=$id")
        assertRefused("https://notyoutube.com/watch?v=$id")
        assertRefused("https://evilyoutube.com/watch?v=$id")
        assertRefused("https://youtube.com@evil.example/watch?v=$id")
        assertRefused("https://www.youtube.com:evil@evil.example/watch?v=$id")
        assertRefused("https://evil.example/https://www.youtube.com/watch?v=$id")
        assertRefused("https://evil.example/watch?v=$id&u=youtube.com")
        assertRefused("https://youtu.be.evil.example/$id")
        assertRefused("https://you-tube.com/watch?v=$id")
        assertRefused("https://youtube.co/watch?v=$id")
        assertRefused("https://xn--youtube-9ua.com/watch?v=$id")
        assertRefused("https://sub.youtube.com/watch?v=$id")
        assertRefused("https://music.youtube.com/watch?v=$id")
        assertRefused("https://youtube.com./watch?v=$id")
        assertRefused("https://youtube.com:8080/watch?v=$id")
    }

    @Test
    fun `other schemes are refused`() {
        assertRefused("javascript:alert(1)//youtube.com/watch?v=$id")
        assertRefused("ftp://www.youtube.com/watch?v=$id")
        assertRefused("file:///etc/passwd")
        assertRefused("intent://www.youtube.com/watch?v=$id#Intent;scheme=https;end")
        assertRefused("vnd.youtube:$id")
        assertRefused("data:text/html,<script>1</script>")
    }

    @Test
    fun `paths that are not a video or a playlist are refused`() {
        assertRefused("https://www.youtube.com/")
        assertRefused("https://www.youtube.com/@someone")
        assertRefused("https://www.youtube.com/channel/UC1234567890123456789012")
        assertRefused("https://www.youtube.com/results?search_query=ollie")
        assertRefused("https://www.youtube.com/user/someone")
        assertRefused("https://www.youtube.com/feed/subscriptions")
        assertRefused("https://www.youtube.com/watch/$id")
        assertRefused("https://www.youtube.com/shorts/$id/extra")
        assertRefused("https://youtu.be/$id/extra")
        assertRefused("https://www.youtube.com/redirect?q=https://evil.example")
        assertRefused("https://www.youtube-nocookie.com/watch?v=$id")
    }

    @Test
    fun `instagram, tiktok and everything else is refused`() {
        assertRefused("https://www.instagram.com/reel/Cabc123DEFg/")
        assertRefused("https://instagram.com/p/Cabc123DEFg/")
        assertRefused("https://www.tiktok.com/@someone/video/7234567890123456789")
        assertRefused("https://vm.tiktok.com/ZMabc123/")
        assertRefused("https://vimeo.com/123456789")
        assertRefused("https://example.com/")
        assertRefused("https://facebook.com/watch/?v=123")
    }

    @Test
    fun `nothing and nonsense are refused`() {
        assertRefused("")
        assertRefused("   ")
        assertRefused("youtube")
        assertRefused("not a link at all")
        assertRefused("https://")
        assertRefused("https:///watch?v=$id")
        assertRefused("https://www.youtube.com/watch?v=$id\u0000")
        assertRefused("https://www.youtube.com/watch?v=$id and more words")
        assertRefused("https://www.youtube.com/watch?v=$id " + "x".repeat(5_000))
    }

    @Test
    fun `a repeated parameter takes the first, as the player does`() {
        assertEquals(
            "https://www.youtube.com/watch?v=$id",
            canonical("https://www.youtube.com/watch?v=$id&v=AAAAAAAAAAA"),
        )
        assertRefused("https://www.youtube.com/watch?v=short&v=$id")
    }

    // ---- the result ---------------------------------------------------------------

    @Test
    fun `a video says what it is`() {
        val result = YouTubeLinks.clean("https://youtu.be/$id?t=1m30s&list=$list")
        assertIs<CleanResult.Video>(result)
        assertEquals(id, result.videoId)
        assertEquals(list, result.listId)
        assertEquals(90, result.startSeconds)
        assertEquals(LinkKind.VIDEO, result.kind)
        val playlist = YouTubeLinks.clean("https://www.youtube.com/playlist?list=$list")
        assertIs<CleanResult.Playlist>(playlist)
        assertEquals(LinkKind.PLAYLIST, playlist.kind)
    }

    @Test
    fun `cleaning a canonical url changes nothing`() {
        listOf(
            "https://www.youtube.com/watch?v=$id",
            "https://www.youtube.com/watch?v=$id&t=90",
            "https://www.youtube.com/watch?v=$id&list=$list",
            "https://www.youtube.com/watch?v=$id&list=$list&t=90",
            "https://www.youtube.com/playlist?list=$list",
        ).forEach { assertEquals(it, canonical(it), it) }
    }

    @Test
    fun `an id may carry the dash and the underscore`() {
        assertEquals("https://www.youtube.com/watch?v=a-b_c-d_e-f", canonical("https://youtu.be/a-b_c-d_e-f"))
        assertTrue(YouTubeLinks.clean("https://youtu.be/-----------") is CleanResult.Video)
    }

    // ---- the attacks a refactor must not let back in -----------------------------

    /** Whatever it is given, the cleaner says nothing but one of the two canonical shapes, or refuses. */
    private val canonicalShape = Regex(
        "https://www\\.youtube\\.com/(watch\\?v=[A-Za-z0-9_-]{11}(&list=[A-Za-z0-9_-]{2,64})?(&t=[0-9]{1,5})?" +
            "|playlist\\?list=[A-Za-z0-9_-]{2,64})",
    )

    private fun assertSafe(input: String) {
        val url = (YouTubeLinks.clean(input) as? CleanResult.Ok)?.url ?: return
        assertTrue(canonicalShape.matches(url), "an unsafe shape came out of `$input`: $url")
    }

    @Test
    fun `a backslash in the authority is refused`() {
        assertRefused("https://www.youtube.com\\@evil.example/watch?v=$id")
        assertRefused("https://evil.example\\.youtube.com/watch?v=$id")
        assertRefused("https://evil.example\\www.youtube.com/watch?v=$id")
        assertRefused("https:\\\\www.youtube.com\\watch?v=$id")
    }

    @Test
    fun `a percent-encoded host is refused`() {
        assertRefused("https://www%2Eyoutube.com/watch?v=$id")
        assertRefused("https://www.youtube%2Ecom/watch?v=$id")
        assertRefused("https://%77ww.youtube.com@evil.example/watch?v=$id")
        assertRefused("https://www.youtube.com%2F@evil.example/watch?v=$id")
        assertRefused("https://www.youtube.com%40evil.example/watch?v=$id")
    }

    @Test
    fun `homoglyph, fullwidth and Kelvin hosts are refused`() {
        assertRefused("https://www.\u0443outube.com/watch?v=$id") // Cyrillic u
        assertRefused("https://www.yo\u0443tube.com/watch?v=$id")
        assertRefused("https://www.\uFF59\uFF4F\uFF55\uFF54\uFF55\uFF42\uFF45.com/watch?v=$id") // fullwidth
        assertRefused("https://www.\u212Aoutube.com/watch?v=$id") // Kelvin sign
        assertRefused("https://www.youtube.com/watch?v=$id".replace("o", "\u03BF")) // Greek omicron everywhere
        assertRefused("https://\u0131outube.com/watch?v=$id") // dotless i
    }

    @Test
    fun `a protocol-relative link is not a way past the scheme check`() {
        assertSafe("//www.youtube.com/watch?v=$id")
        assertRefused("//evil.example/watch?v=$id")
        assertRefused("//evil.example/www.youtube.com/watch?v=$id")
        assertRefused("///evil.example/watch?v=$id")
    }

    @Test
    fun `an upper-case scheme is no different`() {
        assertEquals("https://www.youtube.com/watch?v=$id", canonical("HTTPS://www.youtube.com/watch?v=$id"))
        assertRefused("JAVASCRIPT:alert(1)//youtube.com/watch?v=$id")
        assertRefused("HTTPS://evil.example/watch?v=$id")
        assertRefused("Data:text/html,<script>1</script>")
    }

    @Test
    fun `a tab, newline or control character inside the link is refused or neutralised`() {
        for (c in listOf("\t", "\n", "\r", "\u0000", "\u001B", "\u0085", "\u2028", "\u00A0")) {
            assertSafe("https://www.youtube.com/watch?v=$id$c")
            assertSafe("https://www.you${c}tube.com/watch?v=$id")
            assertSafe("https://www.youtube.com/wat${c}ch?v=$id")
            assertSafe("htt${c}ps://www.youtube.com/watch?v=$id")
            assertSafe("https://evil.example$c@www.youtube.com/watch?v=$id")
            assertSafe("https://www.youtube.com/watch?v=${id.take(5)}$c${id.drop(5)}")
        }
        assertRefused("https://www.you\ttube.com/watch?v=$id")
        assertRefused("https://www.youtube.com/watch?v=${id.take(5)}\n${id.drop(5)}")
        assertRefused("java\nscript:alert(1)")
    }

    @Test
    fun `an encoded newline, ampersand, quote or equals sign in v is decoded and then refused`() {
        assertRefused("https://www.youtube.com/watch?v=%0A$id")
        assertRefused("https://www.youtube.com/watch?v=$id%0A")
        assertRefused("https://www.youtube.com/watch?v=$id%26list%3Devil")
        assertRefused("https://www.youtube.com/watch?v=$id%27")
        assertRefused("https://www.youtube.com/watch?v=$id%22")
        assertRefused("https://www.youtube.com/watch?v=${id.take(10)}%27")
        assertRefused("https://www.youtube.com/watch?v=%3Cscript%3E1")
        assertRefused("https://youtu.be/$id%26list%3Devil")
        assertRefused("https://youtu.be/%0A$id")
    }

    @Test
    fun `an encoded newline, ampersand or quote in list is dropped from a video, refused from a playlist`() {
        val bare = "https://www.youtube.com/watch?v=$id"
        assertEquals(bare, canonical("$bare&list=PLabcdefghij%0A"))
        assertEquals(bare, canonical("$bare&list=PLabcdefghij%27"))
        assertEquals(bare, canonical("$bare&list=PLabcdefghij%22"))
        assertEquals(bare, canonical("$bare&list=PLabc%26t%3D1"))
        assertRefused("https://www.youtube.com/playlist?list=PLabcdefghij%0A")
        assertRefused("https://www.youtube.com/playlist?list=PLabcdefghij%27")
        assertRefused("https://www.youtube.com/playlist?list=PLabcdefghij%22")
        assertRefused("https://www.youtube.com/playlist?list=PLabc%26list%3Devil")
    }

    @Test
    fun `an encoded newline, ampersand or quote in t is dropped and cannot carry a second parameter`() {
        val bare = "https://www.youtube.com/watch?v=$id"
        assertEquals(bare, canonical("$bare&t=90%26list%3Devil"))
        assertEquals(bare, canonical("$bare&t=90%0A"))
        assertEquals(bare, canonical("$bare&t=90%27"))
        assertEquals(bare, canonical("$bare&t=90%22"))
        assertEquals(bare, canonical("$bare&t=%2790"))
        assertEquals("$bare&t=90", canonical("$bare&t=%39%30"), "an honest encoding still counts")
    }

    @Test
    fun `whatever goes in, only a canonical shape or a refusal comes out`() {
        val hostile = listOf(
            "https://www.youtube.com/watch?v=$id&t=90'\"><script>1</script>",
            "https://www.youtube.com/watch?v=$id&list=PLabc'});alert(1);//",
            "https://www.youtube.com/playlist?list=PLabc</script><script>1",
            "https://www.youtube.com/watch?v=$id#'\"",
            "https://www.youtube.com/watch?v=$id&t=1h2m3s&t=9&t=<",
            "https://www.youtube.com/watch?v=$id&v=other&list=PLabcdefghij&list=%27",
            "https://youtu.be/$id?t=%3C%2Fscript%3E",
            "https://www.youtube.com/embed/$id?list=PLabcdefghij&start=%22",
            "  https://www.youtube.com/watch?v=$id  ",
            "www.youtube.com/watch?v=$id",
            "youtu.be/$id",
        )
        hostile.forEach(::assertSafe)
    }
}

