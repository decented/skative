package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip71VideoTest {

    private val clipHash = "a".repeat(64)
    private val thumbHash = "b".repeat(64)
    private val author = "1".repeat(64)
    private val claimAddress = "30580:$author:8b1f0f1e-0000-4000-8000-000000000001"

    private val video = Nip71Video(
        kind = Nip71Video.KIND_SHORT,
        title = "Switch fakie kickflip on flat",
        variants = listOf(
            Nip71Video.Imeta(
                url = "https://blossom.primal.net/$clipHash.mp4",
                mimeType = "video/mp4",
                sha256 = clipHash,
                image = "https://blossom.primal.net/$thumbHash.jpg",
                dim = "1080x1920",
                durationSeconds = 12.0,
            ),
        ),
        publishedAt = 1_757_030_400,
        hashtags = listOf("skative", "skateboarding"),
        claimAddress = claimAddress,
        alt = "A skateboarding clip: switch fakie kickflip on flat",
    )

    @Test
    fun `the kinds are NIP-71's 21 and 22`() {
        assertEquals(21, Nip71Video.KIND_NORMAL)
        assertEquals(22, Nip71Video.KIND_SHORT)
    }

    @Test
    fun `tags are NIP-71 with a NIP-92 imeta`() {
        assertEquals(
            listOf(
                listOf("title", "Switch fakie kickflip on flat"),
                listOf("published_at", "1757030400"),
                listOf(
                    "imeta",
                    "url https://blossom.primal.net/$clipHash.mp4",
                    "m video/mp4",
                    "x $clipHash",
                    "image https://blossom.primal.net/$thumbHash.jpg",
                    "dim 1080x1920",
                    "duration 12",
                ),
                listOf("t", "skative"),
                listOf("t", "skateboarding"),
                listOf("a", claimAddress),
                listOf("alt", "A skateboarding clip: switch fakie kickflip on flat"),
                listOf("client", "skative"),
            ),
            video.toTags(),
        )
    }

    @Test
    fun `an imeta omits the keys it has no value for`() {
        val bare = video.copy(
            variants = listOf(Nip71Video.Imeta(url = "https://example.com/clip.mp4")),
        )
        assertEquals(
            listOf("imeta", "url https://example.com/clip.mp4"),
            bare.toTags().first { it[0] == "imeta" },
        )
    }

    @Test
    fun `a fractional duration keeps its decimals`() {
        val fractional = video.copy(
            variants = listOf(video.variants.single().copy(durationSeconds = 29.223)),
        )
        assertTrue(fractional.toTags().first { it[0] == "imeta" }.contains("duration 29.223"))
    }

    @Test
    fun `a signed video event round trips`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val event = signer.signBlocking(video.toUnsigned(createdAt = 1_757_030_400), ByteArray(32))

        assertEquals(22, event.kind)
        assertTrue(event.verify())
        assertEquals(video, Nip71Video.parse(event))
    }

    @Test
    fun `the parser refuses a kind that is not a video event`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val note = signer.signBlocking(
            UnsignedEvent(kind = 1, createdAt = 1, tags = listOf(listOf("title", "x"))),
            ByteArray(32),
        )
        assertNull(Nip71Video.parse(note))
    }

    @Test
    fun `the parser never throws on malformed tags`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        fun event(tags: List<List<String>>) =
            signer.signBlocking(UnsignedEvent(kind = 21, createdAt = 1, tags = tags), ByteArray(32))

        // No tags at all: still a video event, just an untitled one.
        assertEquals(Nip71Video(kind = 21, title = ""), Nip71Video.parse(event(emptyList())))
        // Single-element tags, a non-numeric published_at, an imeta with no url,
        // and an imeta entry with no space in it.
        val messy = Nip71Video.parse(
            event(
                listOf(
                    listOf("title"),
                    listOf("published_at", "not-a-number"),
                    listOf("imeta", "m video/mp4"),
                    listOf("imeta", "url https://example.com/a.mp4", "garbage"),
                ),
            ),
        )
        assertEquals("", messy!!.title)
        assertNull(messy.publishedAt)
        assertEquals("https://example.com/a.mp4", messy.playableUrl())
    }

    @Test
    fun `a real-world event from another client parses its first playable url`() {
        // The NIP-71 example, shaped as another client would publish it: three
        // imeta variants in descending resolution, keys in an order of their
        // own, and fields (fallback, service, bitrate) Skative does not emit.
        val json = """
            {
              "kind": 21,
              "created_at": 1740000000,
              "pubkey": "${"c".repeat(64)}",
              "id": "${"d".repeat(64)}",
              "sig": "${"e".repeat(64)}${"e".repeat(64)}",
              "content": "A day at the park",
              "tags": [
                ["title", "Sunday session"],
                ["published_at", "1739990000"],
                ["imeta",
                  "dim 1920x1080",
                  "url https://myvideo.com/1080/12345.mp4",
                  "x 3093509d1e0bc604ff60cb9286f4cd7c781553bc8991937befaacfdc28ec5cdc",
                  "m video/mp4",
                  "image https://myvideo.com/1080/12345.jpg",
                  "fallback https://myotherserver.com/1080/12345.mp4",
                  "service nip96",
                  "bitrate 3000000",
                  "duration 29.223"],
                ["imeta",
                  "dim 1280x720",
                  "url https://myvideo.com/720/12345.mp4",
                  "m video/mp4",
                  "duration 29.24"],
                ["imeta",
                  "dim 1280x720",
                  "url https://myvideo.com/720/12345.m3u8",
                  "m application/x-mpegURL",
                  "duration 29.21"],
                ["t", "skateboarding"],
                ["t", "skative"],
                ["alt", "A skateboarding video"]
              ]
            }
        """.trimIndent()
        val event = NostrEvent.fromJson(Json.parseToJsonElement(json).jsonObject)

        val parsed = Nip71Video.parse(event)!!
        assertEquals("Sunday session", parsed.title)
        assertEquals(1_739_990_000, parsed.publishedAt)
        assertEquals(3, parsed.variants.size)
        assertEquals("https://myvideo.com/1080/12345.mp4", parsed.playableUrl())
        assertEquals("1920x1080", parsed.variants.first().dim)
        assertEquals(29.223, parsed.variants.first().durationSeconds)
        assertEquals("https://myvideo.com/1080/12345.jpg", parsed.variants.first().image)
        assertEquals(listOf("skateboarding", "skative"), parsed.hashtags)
        assertEquals("A skateboarding video", parsed.alt)
        assertEquals("A day at the park", parsed.description)
        assertNull(parsed.claimAddress)
    }

    @Test
    fun `an imeta with no url at all is not playable`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val event = signer.signBlocking(
            UnsignedEvent(kind = 21, createdAt = 1, tags = listOf(listOf("imeta", "m video/mp4"))),
            ByteArray(32),
        )
        assertNull(Nip71Video.parse(event)!!.playableUrl())
    }

    @Test
    fun `a vertical clip under a minute is a short video`() {
        val short = Nip71Video.fromClaim(
            sport = "skate",
            label = "Kickflip on flat",
            videoUrl = "https://blossom.primal.net/$clipHash.mp4",
            sha256 = clipHash,
            imageUrl = "https://blossom.primal.net/$thumbHash.jpg",
            width = 1080,
            height = 1920,
            durationSeconds = 12.0,
            claimAddress = claimAddress,
            createdAt = 1_757_030_400,
        )
        assertEquals(Nip71Video.KIND_SHORT, short.kind)
        assertEquals("Kickflip on flat", short.title)
        assertEquals(1_757_030_400, short.publishedAt)
        assertEquals(listOf("skative", "skateboarding"), short.hashtags)
        assertEquals(claimAddress, short.claimAddress)
        assertEquals(
            Nip71Video.Imeta(
                url = "https://blossom.primal.net/$clipHash.mp4",
                mimeType = "video/mp4",
                sha256 = clipHash,
                image = "https://blossom.primal.net/$thumbHash.jpg",
                dim = "1080x1920",
                durationSeconds = 12.0,
            ),
            short.variants.single(),
        )
    }

    @Test
    fun `a landscape clip is a normal video`() {
        val landscape = Nip71Video.fromClaim(
            sport = "skate",
            label = "Kickflip",
            videoUrl = "https://example.com/a.mp4",
            width = 1920,
            height = 1080,
            durationSeconds = 12.0,
        )
        assertEquals(Nip71Video.KIND_NORMAL, landscape.kind)
    }

    @Test
    fun `a vertical clip over a minute is a normal video`() {
        val long = Nip71Video.fromClaim(
            sport = "skate",
            label = "Line",
            videoUrl = "https://example.com/a.mp4",
            width = 1080,
            height = 1920,
            durationSeconds = 61.0,
        )
        assertEquals(Nip71Video.KIND_NORMAL, long.kind)
    }

    @Test
    fun `unknown dimensions or duration fall back to a normal video`() {
        assertEquals(
            Nip71Video.KIND_NORMAL,
            Nip71Video.fromClaim(sport = "skate", label = "L", videoUrl = "https://example.com/a.mp4").kind,
        )
        assertEquals(
            Nip71Video.KIND_NORMAL,
            Nip71Video.fromClaim(
                sport = "skate",
                label = "L",
                videoUrl = "https://example.com/a.mp4",
                width = 1080,
                height = 1920,
            ).kind,
        )
    }

    @Test
    fun `each sport gets its own hashtag`() {
        fun tags(sport: String) =
            Nip71Video.fromClaim(sport = sport, label = "L", videoUrl = "https://example.com/a.mp4").hashtags
        assertEquals(listOf("skative", "skateboarding"), tags("skate"))
        assertEquals(listOf("skative", "scooter"), tags("scooter"))
        assertEquals(listOf("skative", "bmx"), tags("bmx"))
        // A sport id this build does not know still gets the umbrella hashtag.
        assertEquals(listOf("skative"), tags("unicycle"))
    }

    @Test
    fun `a bail is hashtagged as one`() {
        val bail = Nip71Video.fromClaim(
            sport = "scooter",
            label = "Slam",
            videoUrl = "https://example.com/a.mp4",
            outcome = ClaimOutcome.BAIL,
        )
        assertEquals(listOf("skative", "scooter", "bail"), bail.hashtags)
    }

    @Test
    fun `a fail is hashtagged as one`() {
        // §20a: its own tag, not `bail` widened to mean both -- a rider
        // searching #bail on another client asked for bails.
        val fail = Nip71Video.fromClaim(
            sport = "scooter",
            label = "Slam",
            videoUrl = "https://example.com/a.mp4",
            outcome = ClaimOutcome.FAIL,
        )
        assertEquals(listOf("skative", "scooter", "fail"), fail.hashtags)
    }

    @Test
    fun `the mime type follows the url's extension`() {
        fun mime(url: String) =
            Nip71Video.fromClaim(sport = "skate", label = "L", videoUrl = url).variants.single().mimeType
        assertEquals("video/mp4", mime("https://example.com/a.mp4"))
        assertEquals("video/quicktime", mime("https://example.com/a.MOV"))
        assertEquals("video/webm", mime("https://example.com/a.webm"))
        assertEquals("application/x-mpegURL", mime("https://example.com/a.m3u8"))
        // Blossom serves extensionless blobs; mp4 is what Skative uploads.
        assertEquals("video/mp4", mime("https://blossom.primal.net/$clipHash"))
    }

    @Test
    fun `a claim-built video round trips through a signed event`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val built = Nip71Video.fromClaim(
            sport = "bmx",
            label = "Bunnyhop barspin",
            videoUrl = "https://blossom.primal.net/$clipHash.mp4",
            sha256 = clipHash,
            imageUrl = "https://blossom.primal.net/$thumbHash.jpg",
            width = 1080,
            height = 1920,
            durationSeconds = 8.5,
            outcome = ClaimOutcome.BAIL,
            claimAddress = claimAddress,
            createdAt = 1_757_030_400,
        )
        val event = signer.signBlocking(built.toUnsigned(createdAt = 1_757_030_400), ByteArray(32))
        assertEquals(built, Nip71Video.parse(event))
    }

    // ---- trains (decisions v0.2 section 15) --------------------------------

    @Test
    fun `a published train names the riders whose segments were accepted`() {
        val ada = "a".repeat(64)
        val bo = "b".repeat(64)
        val video = Nip71Video(
            kind = Nip71Video.KIND_SHORT,
            title = "Ollie, Kickflip",
            hashtags = listOf("skative", "skateboarding", "train"),
            participants = listOf(ada, bo.uppercase()),
        )
        val p = video.toTags().filter { it.firstOrNull() == "p" }
        assertEquals(listOf(listOf("p", ada), listOf("p", bo)), p)
    }

    @Test
    fun `the p tags come back off the wire`() {
        val ada = "a".repeat(64)
        val video = Nip71Video(kind = Nip71Video.KIND_NORMAL, title = "A train", participants = listOf(ada))
        val parsed = Nip71Video.parseTags(video.kind, video.toTags(), "")
        assertEquals(listOf(ada), parsed?.participants)
    }

    @Test
    fun `a video with nobody named carries no p tags at all`() {
        val video = Nip71Video(kind = Nip71Video.KIND_NORMAL, title = "One rider")
        assertTrue(video.toTags().none { it.firstOrNull() == "p" })
    }

    @Test
    fun `something that is not a pubkey is not a rider`() {
        val video = Nip71Video(
            kind = Nip71Video.KIND_NORMAL,
            title = "A train",
            participants = listOf("not-a-pubkey", "a".repeat(64)),
        )
        assertEquals(listOf(listOf("p", "a".repeat(64))), video.toTags().filter { it.firstOrNull() == "p" })
    }
}
