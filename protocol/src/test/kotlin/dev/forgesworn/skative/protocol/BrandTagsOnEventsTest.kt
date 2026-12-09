package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * §17's `brand` tags where they actually travel: on a claim, and on the
 * NIP-71 video beside it.
 *
 * Two properties matter and both are stated here rather than left to
 * [BrandTagsTest], which is about the tag shape alone. First, the tags are
 * **outside the content hash**: tagging a deck company on a clip a witness
 * has already vouched for must not invalidate what they said about the
 * kickflip. Second, they are on the *video* as well, because the open feed is
 * where a brand's clips are watched by clients that have never heard of kind
 * 30580.
 */
class BrandTagsOnEventsTest {

    private val claim = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "kickflip",
        context = "flat",
        performed = "2026-09-07",
        clipHash = "a".repeat(64),
        brandIds = listOf("brand:lovenskate", "brand:isle"),
        brandNames = mapOf("brand:lovenskate" to "Lovenskate", "brand:isle" to "Isle"),
    )

    @Test
    fun `a claim carries one tag per brand, with the name keyed to the id`() {
        val tags = claim.toTags()
        assertEquals(
            listOf(listOf("brand", "brand:lovenskate"), listOf("brand", "brand:isle")),
            tags.filter { it.firstOrNull() == "brand" },
        )
        assertEquals(
            listOf(
                listOf("brandname", "brand:lovenskate", "Lovenskate"),
                listOf("brandname", "brand:isle", "Isle"),
            ),
            tags.filter { it.firstOrNull() == "brandname" },
        )
    }

    @Test
    fun `and they come back off it`() {
        val parsed = SkativeClaim.parse(claim.toUnsigned(1))!!
        assertEquals(listOf("brand:lovenskate", "brand:isle"), parsed.brandIds)
        assertEquals("Isle", parsed.brandNames["brand:isle"])
    }

    @Test
    fun `tagging a brand does not change what a vouch bound itself to`() {
        val untagged = claim.copy(brandIds = emptyList(), brandNames = emptyMap())
        assertEquals(untagged.contentHash(), claim.contentHash())
        assertEquals(untagged.canonicalContent(), claim.canonicalContent())
    }

    @Test
    fun `the video beside a public claim carries the same brands`() {
        val video = Nip71Video.fromClaim(
            sport = "skate",
            label = "Kickflip",
            videoUrl = "https://example.test/clip.mp4",
            brandIds = claim.brandIds,
            brandNames = claim.brandNames,
        )
        val tags = video.toTags()
        assertEquals(2, tags.count { it.firstOrNull() == "brand" })
        val back = Nip71Video.parseTags(video.kind, tags, "")!!
        assertEquals(listOf("brand:lovenskate", "brand:isle"), back.brandIds)
        assertEquals("Lovenskate", back.brandNames["brand:lovenskate"])
    }

    @Test
    fun `a clip with no brands emits no brand tags at all`() {
        val bare = claim.copy(brandIds = emptyList(), brandNames = emptyMap())
        assertTrue(bare.toTags().none { it.firstOrNull() == "brand" || it.firstOrNull() == "brandname" })
    }

    @Test
    fun `a bare brandname from another client is read when there is one brand to attach it to`() {
        val parsed = SkativeClaim.parse(
            UnsignedEvent(
                kind = SkativeClaim.KIND,
                createdAt = 1,
                tags = listOf(
                    listOf("d", "claim-1"),
                    listOf("sport", "skate"),
                    listOf("trick", "kickflip"),
                    listOf("brand", "brand:isle"),
                    listOf("brandname", "Isle"),
                ),
                content = "",
            ),
        )!!
        assertEquals("Isle", parsed.brandNames["brand:isle"])
    }
}
