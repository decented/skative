package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §32a's order and grouping for the trick page's Tutorials section, and §32c's opening rules. */
class TutorialLinksTest {

    private val a = "https://www.youtube.com/watch?v=aaaaaaaaaaa"
    private val b = "https://www.youtube.com/watch?v=bbbbbbbbbbb"
    private val c = "https://www.youtube.com/watch?v=ccccccccccc"
    private val list = "https://www.youtube.com/playlist?list=PLabcdefghij"

    private fun saved(
        id: String,
        url: String,
        from: String?,
        at: Long,
        title: String = "t-$id",
        kind: LinkKind = LinkKind.VIDEO,
    ) = SavedTutorial(
        id = id, url = url, kind = kind, title = title, contextId = "flat", modifierIds = emptyList(),
        fromPubkey = from, savedAt = at,
    )

    // ---- order -------------------------------------------------------------------

    @Test
    fun `your own saves come first, newest first`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("f1", a, "sam", 500),
                saved("o1", b, null, 100),
                saved("o2", c, null, 300),
            ),
        )

        assertEquals(listOf("o2", "o1"), sections.own.map { it.id })
        assertEquals(listOf(a), sections.friends.map { it.url })
    }

    @Test
    fun `friends' saves are one row per video, most saved first`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", a, "sam", 100),
                saved("2", b, "sam", 400),
                saved("3", b, "alex", 300),
                saved("4", b, "robin", 200),
                saved("5", c, "alex", 900),
                saved("6", c, "sam", 800),
            ),
        )

        assertEquals(listOf(b, c, a), sections.friends.map { it.url })
        assertEquals(listOf("sam", "alex", "robin"), sections.friends[0].savers, "newest saver first")
        assertEquals(listOf("alex", "sam"), sections.friends[1].savers)
    }

    @Test
    fun `a tie on the count goes to the newest save`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", a, "sam", 100),
                saved("2", b, "alex", 200),
            ),
        )

        assertEquals(listOf(b, a), sections.friends.map { it.url })
    }

    @Test
    fun `one friend saving a video twice counts once`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", a, "sam", 100),
                saved("2", a, "sam", 200),
                saved("3", b, "alex", 150),
                saved("4", b, "robin", 160),
            ),
        )

        assertEquals(listOf("sam"), sections.friends.single { it.url == a }.savers)
        assertEquals(b, sections.friends.first().url, "two friends beat one friend twice")
    }

    @Test
    fun `a group is titled by its newest save and keeps its kind`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", list, "sam", 100, title = "old name", kind = LinkKind.PLAYLIST),
                saved("2", list, "alex", 200, title = "new name", kind = LinkKind.PLAYLIST),
            ),
        )

        val group = sections.friends.single()
        assertEquals("new name", group.title)
        assertEquals(LinkKind.PLAYLIST, group.kind)
    }

    @Test
    fun `the same video saved by me and a friend shows in both tiers`() {
        val sections = TutorialOrder.sections(listOf(saved("o", a, null, 10), saved("f", a, "sam", 20)))

        assertEquals(1, sections.own.size)
        assertEquals(1, sections.friends.size)
    }

    @Test
    fun `the first tutorial is mine, else the most saved of my friends'`() {
        assertNull(TutorialOrder.sections(emptyList()).first)
        assertEquals(a, TutorialOrder.sections(listOf(saved("f", a, "sam", 1))).first)
        assertEquals(
            c,
            TutorialOrder.sections(listOf(saved("f", a, "sam", 9), saved("o", c, null, 1))).first,
            "my own save leads even when older",
        )
    }

    // ---- uploaded tutorials (§29a) -------------------------------------------------

    private fun upload(id: String, from: String?, at: Long) = UploadedTutorial(
        address = "30596:${from ?: "me"}:$id", title = "u-$id", fromPubkey = from, createdAt = at, durationMs = 60_000,
        sport = "skate", trickId = "ollie", contextId = "flat",
    )

    @Test
    fun `the sections run own uploads, own saves, friends' uploads, friends' saves`() {
        val sections = TutorialOrder.sections(
            listOf(saved("f1", a, "sam", 900), saved("o1", b, null, 800)),
            listOf(upload("fu1", "sam", 700), upload("ou1", null, 100), upload("ou2", null, 300), upload("fu2", "alex", 750)),
        )

        assertEquals(listOf("u-ou2", "u-ou1"), sections.ownUploads.map { it.title }, "own uploads, newest first")
        assertEquals(listOf("o1"), sections.own.map { it.id })
        assertEquals(listOf("u-fu2", "u-fu1"), sections.friendUploads.map { it.title }, "friends' uploads, newest first")
        assertEquals(listOf(a), sections.friends.map { it.url })
        assertFalse(sections.isEmpty)
    }

    @Test
    fun `uploads that tie on time keep a fixed order`() {
        val one = TutorialOrder.sections(emptyList(), listOf(upload("b", "sam", 5), upload("a", "sam", 5)))
        val two = TutorialOrder.sections(emptyList(), listOf(upload("a", "sam", 5), upload("b", "sam", 5)))

        assertEquals(one.friendUploads, two.friendUploads)
        assertEquals(listOf("u-a", "u-b"), one.friendUploads.map { it.title })
    }

    @Test
    fun `uploads alone are not empty, and no uploads leaves the old sections as they were`() {
        assertFalse(TutorialOrder.sections(emptyList(), listOf(upload("x", "sam", 1))).isEmpty)
        val plain = TutorialOrder.sections(listOf(saved("o", a, null, 1)))
        assertTrue(plain.ownUploads.isEmpty() && plain.friendUploads.isEmpty())
        assertEquals(TutorialSections(plain.own, plain.friends), plain)
    }

    @Test
    fun `the first tutorial follows the section order`() {
        assertNull(TutorialOrder.sections(emptyList(), emptyList()).firstTutorial)

        val friendsLink = saved("f", a, "sam", 9)
        val ownLink = saved("o", c, null, 1)
        val ownUp = upload("ou", null, 1)
        val friendUp = upload("fu", "sam", 99)

        assertEquals(FirstTutorial.Link(a), TutorialOrder.sections(listOf(friendsLink)).firstTutorial)
        assertEquals(FirstTutorial.Upload(friendUp), TutorialOrder.sections(listOf(friendsLink), listOf(friendUp)).firstTutorial, "a friend's upload beats a friend's link")
        assertEquals(FirstTutorial.Link(c), TutorialOrder.sections(listOf(friendsLink, ownLink), listOf(friendUp)).firstTutorial, "my own save beats a friend's upload")
        assertEquals(FirstTutorial.Upload(ownUp), TutorialOrder.sections(listOf(friendsLink, ownLink), listOf(friendUp, ownUp)).firstTutorial, "my own upload leads, even when older")
    }

    @Test
    fun `first stays the link the chip would open`() {
        assertEquals(c, TutorialOrder.sections(listOf(saved("o", c, null, 1)), listOf(upload("ou", null, 5))).first)
        assertNull(TutorialOrder.sections(emptyList(), listOf(upload("ou", null, 5))).first, "an upload is not a link")
    }

    @Test
    fun `it worked for me needs a landed clip of the trick, and never your own tutorial`() {
        assertTrue(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = setOf("ollie", "kickflip"), trickId = "ollie"))
        assertFalse(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = setOf("kickflip"), trickId = "ollie"), "not landed")
        assertFalse(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = emptySet(), trickId = "ollie"))
        assertFalse(TutorialWorkedGate.canMark(isOwn = true, landedTrickIds = setOf("ollie"), trickId = "ollie"), "your own")
        assertFalse(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = setOf(""), trickId = ""), "no trick")
    }

    @Test
    fun `an empty list is empty`() {
        val sections = TutorialOrder.sections(emptyList())

        assertTrue(sections.own.isEmpty() && sections.friends.isEmpty())
        assertTrue(sections.isEmpty)
    }

    @Test
    fun `saved by names two friends and counts from three`() {
        assertEquals("Saved by Sam", TutorialOrder.savedBy(listOf("Sam")))
        assertEquals("Saved by Sam, Alex", TutorialOrder.savedBy(listOf("Sam", "Alex")))
        assertEquals("Saved by 3 friends", TutorialOrder.savedBy(listOf("Sam", "Alex", "Robin")))
        assertEquals("Saved by 5 friends", TutorialOrder.savedBy(List(5) { "n$it" }))
    }

    // ---- the sheet's starting variant ---------------------------------------------

    @Test
    fun `the sheet starts on the context the rider uses most for the trick`() {
        val contexts = listOf("flat", "ledge", "stairs")

        assertEquals("ledge", TutorialVariantDefault.context(contexts, listOf("ledge", "stairs", "ledge", "flat")))
        assertEquals("flat", TutorialVariantDefault.context(contexts, listOf("flat", "ledge")), "a tie goes to the trick's first")
        assertEquals("stairs", TutorialVariantDefault.context(contexts, listOf("stairs")))
    }

    @Test
    fun `with no claims the sheet starts flat, else on the trick's first context`() {
        assertEquals("flat", TutorialVariantDefault.context(listOf("ledge", "flat"), emptyList()))
        assertEquals("ledge", TutorialVariantDefault.context(listOf("ledge", "stairs"), emptyList()))
        assertNull(TutorialVariantDefault.context(emptyList(), emptyList()))
        assertEquals("flat", TutorialVariantDefault.context(listOf("flat", "ledge"), listOf("bowl")), "a context the trick does not list is ignored")
    }

    // ---- opening -------------------------------------------------------------------

    @Test
    fun `tutorials open out unless the rider chose the in-app player`() {
        assertFalse(opensInApp(TutorialSettings()))
        assertFalse(TutorialSettings().playInApp, "off by default")
        assertTrue(opensInApp(TutorialSettings(playInApp = true)))
    }

    @Test
    fun `the U18 build opens out whatever the setting says`() {
        assertFalse(opensInApp(TutorialSettings(playInApp = true), isU18 = true))
        assertFalse(opensInApp(TutorialSettings(playInApp = false), isU18 = true))
    }

    // ---- the player ---------------------------------------------------------------

    private fun ok(url: String) = assertIs<CleanResult.Ok>(YouTubeLinks.clean(url))

    @Test
    fun `the player page carries the ids and nothing else the link said`() {
        val page = TutorialPlayback.playerPage(ok("$a&list=PLabcdefghij&t=30&si=tracker"))

        assertTrue("videoId:'aaaaaaaaaaa'" in page)
        assertTrue("list:'PLabcdefghij'" in page)
        assertTrue("start:30" in page)
        assertTrue("host:'https://www.youtube-nocookie.com'" in page)
        assertFalse("tracker" in page)
        assertTrue("onError" in page)

        val playlistPage = TutorialPlayback.playerPage(ok(list))
        assertTrue("listType:'playlist'" in playlistPage)
        assertFalse("videoId" in playlistPage)
    }

    @Test
    fun `a player error in the page title falls back to opening out, with its reason`() {
        val embeddingOff = assertNotNull(TutorialPlayback.errorFromTitle("skative-error:101"))
        assertEquals("101", embeddingOff.code)
        assertTrue("outside YouTube" in embeddingOff.reason)
        assertEquals(embeddingOff.reason, TutorialPlayback.errorFromTitle("skative-error:150")?.reason)
        assertNotNull(TutorialPlayback.errorFromTitle("skative-error:load"))
        assertNotNull(TutorialPlayback.errorFromTitle("skative-error:5"))
        assertNotNull(TutorialPlayback.errorFromTitle("skative-error:whatever"), "any error falls back")
    }

    @Test
    fun `a page title that is not an error is not one`() {
        assertNull(TutorialPlayback.errorFromTitle(null))
        assertNull(TutorialPlayback.errorFromTitle(""))
        assertNull(TutorialPlayback.errorFromTitle("skative-ready"))
        assertNull(TutorialPlayback.errorFromTitle("Rick Astley - skative-error:101"))
    }

    @Test
    fun `the player stays on its page, and sends a YouTube link out`() {
        assertEquals(PlayerNavigation.Allow, TutorialPlayback.navigation("about:blank"))
        assertEquals(PlayerNavigation.Allow, TutorialPlayback.navigation("https://www.youtube-nocookie.com/embed/aaaaaaaaaaa"))
        assertEquals(PlayerNavigation.OpenOut(a), TutorialPlayback.navigation("https://www.youtube.com/watch?v=aaaaaaaaaaa&si=x"))
        assertEquals(PlayerNavigation.Block, TutorialPlayback.navigation("https://evil.example/"))
        assertEquals(PlayerNavigation.Block, TutorialPlayback.navigation("intent://x#Intent;end"))
        assertEquals(PlayerNavigation.Block, TutorialPlayback.navigation("https://www.youtube.com/@someone"))
        assertEquals(PlayerNavigation.Block, TutorialPlayback.navigation("https://youtube-nocookie.com.evil.example/"))
    }

    @Test
    fun `no link that cleans can put a quote, an angle bracket or a backtick in the player page`() {
        val inputs = listOf(
            "$a&t=90'\"><script>1</script>",
            "$a&list=PLabc'});alert(1);//",
            "$a&list=PLabcdefghij%27%22%3C&t=%3C",
            "https://youtu.be/aaaaaaaaaaa?t=%3C%2Fscript%3E&list=%22",
            "https://www.youtube.com/playlist?list=PLabc%27%3Cscript%3E",
            "https://www.youtube.com/embed/aaaaaaaaaaa?start=90&list=PLabcdefghij",
            list, a, "$a&t=1h2m3s&list=PLabcdefghij",
        )
        for (input in inputs) {
            val link = YouTubeLinks.clean(input) as? CleanResult.Ok ?: continue
            val page = TutorialPlayback.playerPage(link)
            val interpolated = page.substringAfter("new YT.Player(").substringBefore(",events:")
            assertFalse(interpolated.any { it == '<' || it == '`' || it == '"' || it == '\\' }, "unsafe character in $interpolated")
            // The only single quotes are the ones our own template puts round ids and the host.
            assertTrue(interpolated.count { it == '\'' } % 2 == 0, "unbalanced quotes in $interpolated")
            assertTrue(Regex("[A-Za-z0-9_'{}:,.\\-/]*").matches(interpolated.replace("width:'100%',height:'100%',", "")), "unexpected characters in $interpolated")
        }
    }

    @Test
    fun `the player page is served under an origin of ours, never the embed's own`() {
        assertTrue(TutorialPlayback.PAGE_ORIGIN.startsWith("https://"))
        assertFalse("youtube" in TutorialPlayback.PAGE_ORIGIN)
        assertEquals(PlayerNavigation.Allow, TutorialPlayback.navigation(TutorialPlayback.PAGE_ORIGIN + "/"))
        assertEquals(PlayerNavigation.Block, TutorialPlayback.navigation(TutorialPlayback.PAGE_ORIGIN + ".evil.example/"))
    }

    @Test
    fun `a renderer that dies falls back to opening out`() {
        val gone = assertNotNull(TutorialPlayback.errorFromTitle("skative-error:render"))
        assertTrue("Opening it in YouTube instead" in gone.reason)
        assertFalse("could not play" in gone.reason, "it says what happened, not the generic line")
    }

    // ---- the friends' row's title -------------------------------------------------

    @Test
    fun `a group is titled by what most of its savers called it, not whoever shared last`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", a, "sam", 100, title = "Ollie basics"),
                saved("2", a, "alex", 200, title = "Ollie basics"),
                saved("3", a, "mallory", 900, title = "Click here for free robux"),
            ),
        )

        assertEquals("Ollie basics", sections.friends.single().title)
    }

    @Test
    fun `with no majority the newest title stands`() {
        val sections = TutorialOrder.sections(
            listOf(
                saved("1", a, "sam", 100, title = "one"),
                saved("2", a, "alex", 200, title = "two"),
            ),
        )

        assertEquals("two", sections.friends.single().title)
    }
}

