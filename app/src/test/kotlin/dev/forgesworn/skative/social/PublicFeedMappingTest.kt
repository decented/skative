package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.outcome
import dev.forgesworn.skative.data.db.isNotLanded
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.data.EveryoneFeedSync
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a stranger's event becomes on the way into the Everyone feed (§14).
 *
 * Every case here is an event somebody else signed, so the test is not "does
 * the happy path map" -- it is "what does this do with an event that is wrong,
 * hostile, or merely unlike ours". Those are the ones that reach a real phone.
 */
class PublicFeedMappingTest {

    private val author: LocalSigner = KeyGen.randomSigner()

    private suspend fun event(
        kind: Int,
        tags: List<List<String>>,
        content: String = "",
        createdAt: Long = 1_700_000_000,
    ): NostrEvent = author.sign(UnsignedEvent(kind = kind, createdAt = createdAt, tags = tags, content = content))

    private suspend fun video(
        kind: Int = Nip71Video.KIND_SHORT,
        hashtags: List<String> = listOf("skative", "skateboarding"),
        imeta: List<String> = listOf("imeta", "url https://blossom.example/a.mp4", "m video/mp4"),
        title: String = "Kickflip",
        extra: List<List<String>> = emptyList(),
    ): NostrEvent = event(
        kind = kind,
        tags = buildList {
            add(listOf("title", title))
            add(imeta)
            hashtags.forEach { add(listOf("t", it)) }
            addAll(extra)
        },
    )

    @Test
    fun `a video url that is not http is not a video`() = runTest {
        for (url in listOf("file:///data/data/dev.forgesworn.skative/x.mp4", "content://media/1", "javascript:1")) {
            assertNull(
                PublicFeedMapping.toRow(video(imeta = listOf("imeta", "url $url", "m video/mp4"))),
                "$url should not become a playable row",
            )
        }
    }

    @Test
    fun `an image url that is not http is dropped, but the row survives`() = runTest {
        // The video is fine; only the poster frame is somebody's idea of a
        // joke, and losing a thumbnail is not worth losing the clip.
        val row = assertNotNull(
            PublicFeedMapping.toRow(
                video(
                    imeta = listOf(
                        "imeta",
                        "url https://blossom.example/a.mp4",
                        "m video/mp4",
                        "image file:///etc/hosts",
                    ),
                ),
            ),
        )
        assertNull(row.imageUrl)
        assertEquals("https://blossom.example/a.mp4", row.videoUrl)
    }

    @Test
    fun `a claim whose url is not http is not a row either`() = runTest {
        val row = PublicFeedMapping.toRow(
            event(
                kind = SkativeKinds.CLAIM,
                tags = listOf(
                    listOf("d", "claim-1"),
                    listOf("sport", "skate"),
                    listOf("trick", "kickflip"),
                    listOf("x", "a".repeat(64)),
                    listOf("url", "file:///etc/passwd"),
                ),
            ),
        )
        assertNull(row)
    }

    @Test
    fun `the author's own content warning u18 is kept on the row, and absent means false`() = runTest {
        val tagged = assertNotNull(PublicFeedMapping.toRow(video(extra = listOf(listOf("content-warning", "u18")))))
        assertTrue(tagged.contentWarningU18)
        val plain = assertNotNull(PublicFeedMapping.toRow(video()))
        assertFalse(plain.contentWarningU18)
        // Some other warning is not ours.
        val other = assertNotNull(PublicFeedMapping.toRow(video(extra = listOf(listOf("content-warning", "violence")))))
        assertFalse(other.contentWarningU18)
    }

    @Test
    fun `a tagged video becomes a row`() = runTest {
        val row = assertNotNull(PublicFeedMapping.toRow(video(), receivedAt = 42))
        assertEquals("Kickflip", row.title)
        assertEquals("https://blossom.example/a.mp4", row.videoUrl)
        assertEquals("skate", row.sports)
        assertEquals(author.pubkeyHex.lowercase(), row.authorPubkey)
        assertEquals(42, row.receivedAt)
        assertFalse(row.isNotLanded())
    }

    @Test
    fun `an untagged video is not ours, however good it looks`() = runTest {
        assertNull(PublicFeedMapping.toRow(video(hashtags = listOf("surfing"))))
    }

    @Test
    fun `a video with nothing playable is not a video`() = runTest {
        // No `url` entry at all: the card would do nothing when tapped.
        assertNull(PublicFeedMapping.toRow(video(imeta = listOf("imeta", "m video/mp4"))))
    }

    @Test
    fun `a variant this client cannot open is skipped rather than handed to the player`() = runTest {
        val row = PublicFeedMapping.toRow(
            video(imeta = listOf("imeta", "url https://example.com/a.pdf", "m application/pdf")),
        )
        assertNull(row)
    }

    @Test
    fun `the bail tag lands on the row`() = runTest {
        val row = assertNotNull(
            PublicFeedMapping.toRow(video(hashtags = listOf("skative", "bmx", "bail"))),
        )
        assertEquals(ClaimOutcome.BAIL, row.outcome())
        assertTrue(row.isNotLanded())
        assertEquals("bmx", row.sports)
    }

    @Test
    fun `the fail tag lands on the row as its own outcome`() = runTest {
        // §20a: the Fails & Bails chip keeps it, and it is not called a bail.
        val row = assertNotNull(
            PublicFeedMapping.toRow(video(hashtags = listOf("skative", "bmx", "fail"))),
        )
        assertEquals(ClaimOutcome.FAIL, row.outcome())
        assertTrue(row.isNotLanded())
    }

    @Test
    fun `the sketchy tag lands on the row as its own outcome, not Fails and Bails`() = runTest {
        // §30: sketchy gets its own filter row on the feed, beside "Fails &
        // Bails" rather than inside it.
        val row = assertNotNull(
            PublicFeedMapping.toRow(video(hashtags = listOf("skative", "bmx", "sketchy"))),
        )
        assertEquals(ClaimOutcome.SKETCHY, row.outcome())
        assertFalse(row.isNotLanded())
    }

    @Test
    fun `the world's hashtags map back to Skative's sport ids`() {
        assertEquals("skate", PublicFeedMapping.sportsOf(listOf("skateboarding")))
        assertEquals("scooter", PublicFeedMapping.sportsOf(listOf("Scooter")))
        assertEquals("bmx", PublicFeedMapping.sportsOf(listOf("bmx")))
        assertEquals("", PublicFeedMapping.sportsOf(listOf("skative", "bail")))
        assertEquals("skate,bmx", PublicFeedMapping.sportsOf(listOf("skateboarding", "skate", "bmx")))
    }

    @Test
    fun `a title cannot reorder the text around it`() {
        // U+202E is right-to-left override: pasted into a card it rewrites the
        // line it sits on, which is a rendering primitive a stranger does not
        // get to reach for.
        val cleaned = PublicFeedMapping.clean("Kick‮flip")
        assertEquals("Kickflip", cleaned)
    }

    @Test
    fun `a title is capped rather than rendered whole`() {
        val long = "x".repeat(5_000)
        assertEquals(PublicFeedMapping.MAX_TITLE, PublicFeedMapping.clean(long).length)
    }

    @Test
    fun `an a tag that is not a claim coordinate is dropped, not carried`() = runTest {
        val row = assertNotNull(
            PublicFeedMapping.toRow(video(extra = listOf(listOf("a", "not:a:coordinate")))),
        )
        assertNull(row.claimAddress)
    }

    @Test
    fun `a claim coordinate naming another author is dropped, so a stranger's video stands in for nobody`() = runTest {
        val other = KeyGen.randomSigner()
        val foreign = "${SkativeKinds.CLAIM}:${other.pubkeyHex}:claim-1"
        val row = assertNotNull(PublicFeedMapping.toRow(video(extra = listOf(listOf("a", foreign)))))
        assertNull(row.claimAddress)
        // The author's own, in any case, is kept.
        val own = "${SkativeKinds.CLAIM}:${author.pubkeyHex.uppercase()}:claim-1"
        assertNotNull(assertNotNull(PublicFeedMapping.toRow(video(extra = listOf(listOf("a", own))))).claimAddress)
    }

    @Test
    fun `a real claim coordinate is kept, because View claim needs it`() = runTest {
        val address = "${SkativeKinds.CLAIM}:${author.pubkeyHex}:claim-1"
        val row = assertNotNull(PublicFeedMapping.toRow(video(extra = listOf(listOf("a", address)))))
        assertEquals(address, row.claimAddress)
    }

    @Test
    fun `a claim with a d tag that is not an identifier is refused`() = runTest {
        val hostile = event(
            kind = SkativeKinds.CLAIM,
            tags = listOf(
                listOf("d", "../../etc/passwd"),
                listOf("sport", "skate"),
                listOf("trick", "ollie"),
                listOf("url", "https://blossom.example/a.mp4"),
            ),
        )
        assertNull(PublicFeedMapping.toRow(hostile))
    }

    @Test
    fun `a claim with no url is not a feed row`() = runTest {
        val noMedia = event(
            kind = SkativeKinds.CLAIM,
            tags = listOf(
                listOf("d", "claim-1"),
                listOf("sport", "skate"),
                listOf("trick", "ollie"),
            ),
        )
        assertNull(PublicFeedMapping.toRow(noMedia))
    }

    @Test
    fun `a claim carries its own coordinate so the row can open it`() = runTest {
        val claim = event(
            kind = SkativeKinds.CLAIM,
            tags = listOf(
                listOf("d", "claim-1"),
                listOf("sport", "scooter"),
                listOf("trick", "bunnyhop"),
                listOf("label", "Bunnyhop on Flat"),
                listOf("url", "https://blossom.example/a.mp4"),
            ),
        )
        val row = assertNotNull(PublicFeedMapping.toRow(claim))
        assertEquals("Bunnyhop on Flat", row.title)
        assertEquals("scooter", row.sports)
        assertEquals("${SkativeKinds.CLAIM}:${author.pubkeyHex.lowercase()}:claim-1", row.claimAddress)
    }

    @Test
    fun `something else entirely is not a feed row`() = runTest {
        val note = event(kind = 1, tags = listOf(listOf("t", "skative")), content = "hello")
        assertNull(PublicFeedMapping.toRow(note))
    }

    @Test
    fun `a portrait dim is what makes the player portrait`() = runTest {
        val portrait = assertNotNull(
            PublicFeedMapping.toRow(
                video(imeta = listOf("imeta", "url https://e.example/a.mp4", "dim 1080x1920")),
            ),
        )
        assertTrue(portrait.isPortrait())

        val landscape = assertNotNull(
            PublicFeedMapping.toRow(
                video(imeta = listOf("imeta", "url https://e.example/a.mp4", "dim 1920x1080")),
            ),
        )
        assertFalse(landscape.isPortrait())

        val unstated = assertNotNull(PublicFeedMapping.toRow(video()))
        assertFalse(unstated.isPortrait(), "no dim is no assertion, so the safe box is landscape")
    }
}

/** The two rules that stand between a relay's answer and a row in the database. */
class FeedIngestTest {

    private val author: LocalSigner = KeyGen.randomSigner()

    private val now = 1_700_000_000L

    private suspend fun clip(
        hashtags: List<String> = listOf("skative", "skateboarding"),
        createdAt: Long = now - 60,
    ): NostrEvent =
        author.sign(
            UnsignedEvent(
                kind = Nip71Video.KIND_SHORT,
                createdAt = createdAt,
                tags = buildList {
                    add(listOf("title", "Kickflip"))
                    add(listOf("imeta", "url https://blossom.example/a.mp4"))
                    hashtags.forEach { add(listOf("t", it)) }
                },
                content = "",
            ),
        )

    @Test
    fun `a relay that ignores the hashtag filter does not get to fill the feed`() = runTest {
        assertFalse(FeedIngest.accepts(clip(hashtags = listOf("cooking")), muted = emptySet(), nowSeconds = now))
        assertTrue(FeedIngest.accepts(clip(), muted = emptySet(), nowSeconds = now))
    }

    @Test
    fun `a muted author is dropped before the row is written`() = runTest {
        val event = clip()
        assertFalse(FeedIngest.accepts(event, muted = setOf(author.pubkeyHex.lowercase()), nowSeconds = now))
    }

    @Test
    fun `a mute is not case sensitive, because hex is not`() = runTest {
        val event = clip()
        assertFalse(FeedIngest.accepts(event, muted = setOf(author.pubkeyHex.uppercase()), nowSeconds = now))
    }

    @Test
    fun `three relays sending the same clip is one card`() = runTest {
        val event = clip()
        assertEquals(1, FeedIngest.dedupe(listOf(event, event, event)).size)
    }

    @Test
    fun `a bail-tagged event from anywhere on Nostr is still checked for being ours`() = runTest {
        // FeedFilters.bails cannot say "tagged bail AND skative" in one filter,
        // so the intersection has to happen here or a mountain-biking slam
        // lands in a skate feed.
        assertFalse(FeedIngest.accepts(clip(hashtags = listOf("bail")), muted = emptySet(), nowSeconds = now))
        assertTrue(FeedIngest.accepts(clip(hashtags = listOf("skative", "bail")), muted = emptySet(), nowSeconds = now))
    }

    /**
     * An event's `created_at` is whatever its author typed, and the feed is
     * ordered by it. A clip dated next year sits above everything real for a
     * year -- and retention only expires rows that are too *old*, so nothing
     * else in the app would ever take it down.
     */
    @Test
    fun `a clip dated in the future is refused rather than pinned to the top of the feed`() = runTest {
        val nextYear = clip(createdAt = now + 365L * 24 * 60 * 60)

        assertFalse(FeedIngest.accepts(nextYear, muted = emptySet(), nowSeconds = now))
    }

    @Test
    fun `a phone whose clock is a minute fast is not an attack`() = runTest {
        val justPast = clip(createdAt = now + FeedIngest.SKEW_SECONDS + 1)

        assertTrue(FeedIngest.accepts(clip(createdAt = now + 60), muted = emptySet(), nowSeconds = now))
        assertFalse(FeedIngest.accepts(justPast, muted = emptySet(), nowSeconds = now))
    }
}

/** The thin slice of a stranger's kind 0 the feed is willing to render. */
class FeedProfileTest {

    private val author: LocalSigner = KeyGen.randomSigner()

    private suspend fun profile(content: String): NostrEvent =
        author.sign(UnsignedEvent(kind = 0, createdAt = 1_700_000_000, tags = emptyList(), content = content))

    @Test
    fun `a name and a picture are read`() = runTest {
        val row = EveryoneFeedSync.parseProfile(
            profile("""{"name":"rider","display_name":"Rider One","picture":"https://e.example/a.jpg","nip05":"a@b.c"}"""),
            fetchedAt = 7,
        )
        assertEquals("Rider One", row.displayName)
        assertEquals("https://e.example/a.jpg", row.pictureUrl)
        assertEquals("a@b.c", row.nip05)
        assertEquals(7, row.fetchedAt)
    }

    @Test
    fun `a picture that is not a web url is not a picture`() = runTest {
        val row = EveryoneFeedSync.parseProfile(
            profile("""{"name":"rider","picture":"file:///data/data/dev.forgesworn.skative/databases/skative.db"}"""),
            fetchedAt = 0,
        )
        assertNull(row.pictureUrl)
    }

    @Test
    fun `a profile that will not parse is still a pubkey we asked about`() = runTest {
        val row = EveryoneFeedSync.parseProfile(profile("not json"), fetchedAt = 9)
        assertEquals(author.pubkeyHex.lowercase(), row.pubkey)
        assertNull(row.displayName)
        assertEquals(9, row.fetchedAt, "the row is what stops us asking forty more times")
    }

    @Test
    fun `a name is capped and stripped like a title`() = runTest {
        val row = EveryoneFeedSync.parseProfile(
            profile("""{"display_name":"${"n".repeat(500)}"}"""),
            fetchedAt = 0,
        )
        assertEquals(EveryoneFeedSync.MAX_NAME, row.displayName?.length)
    }
}

/**
 * How much of the open feed this device keeps (review round 2).
 *
 * §14's feed is what is happening, not an archive, and the table is a cache of
 * strangers' clips -- which for a child's phone is the one table on it whose
 * contents nobody chose. It is bounded on both axes, and the rule is pure so
 * it can be read without a database.
 */
class FeedRetentionTest {

    private val now = 1_800_000_000L

    private fun stamp(id: String, ageDays: Long) =
        FeedRetention.Stamp(id = id, createdAt = now - ageDays * 24 * 60 * 60)

    @Test
    fun `nothing is dropped from a small, recent feed`() {
        val rows = (1..10).map { stamp("row-$it", it.toLong()) }
        assertTrue(FeedRetention.expired(rows, now).isEmpty())
    }

    @Test
    fun `anything older than the window goes, however few rows there are`() {
        val rows = listOf(stamp("fresh", 1), stamp("stale", 15), stamp("ancient", 400))
        assertEquals(setOf("stale", "ancient"), FeedRetention.expired(rows, now).toSet())
    }

    @Test
    fun `beyond the row cap the oldest go first`() {
        val rows = (1..FeedRetention.MAX_ROWS + 20).map { stamp("row-$it", 0).copy(createdAt = now - it) }
        val dropped = FeedRetention.expired(rows, now)
        assertEquals(20, dropped.size)
        // Highest index is oldest, since createdAt = now - it.
        assertTrue(dropped.containsAll((FeedRetention.MAX_ROWS + 1..FeedRetention.MAX_ROWS + 20).map { "row-$it" }))
    }

    @Test
    fun `the two rules do not double-count a row`() {
        val old = (1..FeedRetention.MAX_ROWS + 5).map {
            FeedRetention.Stamp("row-$it", now - FeedRetention.MAX_AGE_SECONDS - it)
        }
        assertEquals(old.size, FeedRetention.expired(old, now).distinct().size)
    }

    @Test
    fun `the window is fourteen days and the cap five hundred`() {
        assertEquals(14L * 24 * 60 * 60, FeedRetention.MAX_AGE_SECONDS)
        assertEquals(500, FeedRetention.MAX_ROWS)
    }
}
