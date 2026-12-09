package dev.forgesworn.skative.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One trick in the rendered part. A missing address means its original clip was not shared at this tier. */
@Serializable
data class PartChapter(
    val startMs: Long,
    val endMs: Long,
    val label: String,
    val sport: String,
    val trickId: String,
    val claimAddress: String? = null,
    val claimPublic: Boolean = false,
)

/** The separately signed (or gift-wrapped) list behind a rendered part, §37a.4. */
data class SkativePart(
    val id: String,
    val title: String,
    val sport: String,
    val visibility: Visibility,
    val video: Nip71Video.Imeta,
    val chapters: List<PartChapter>,
    val hasMusic: Boolean = false,
    val notForU18: Boolean = false,
    val key: ClipCrypto.ClipKey? = null,
) {
    fun toUnsigned(at: Long): UnsignedEvent = UnsignedEvent(
        kind = KIND, createdAt = at,
        tags = listOf(listOf("d", id), listOf("title", title), listOf("sport", sport),
            listOf("visibility", visibility.tagValue), video.toTag(), listOf("client", SkativeClaim.CLIENT)) +
            if (notForU18) listOf(listOf("content-warning", "u18")) else emptyList(),
        content = json.encodeToString(Payload(chapters = chapters, hasMusic = hasMusic, key = key?.toJson()?.toString())),
    )

    fun publicVideo(author: String, at: Long): UnsignedEvent {
        require(visibility == Visibility.PUBLIC && key == null)
        val videoEvent = Nip71Video.fromClaim(
            sport = sport, label = title, videoUrl = video.url, sha256 = video.sha256, imageUrl = video.image,
            width = video.dim?.substringBefore('x')?.toIntOrNull(), height = video.dim?.substringAfter('x')?.toIntOrNull(),
            durationSeconds = video.durationSeconds, claimAddress = address(author, id), createdAt = at,
            contentWarningU18 = notForU18,
        ).toUnsigned(at)
        return videoEvent.copy(tags = videoEvent.tags + listOf(listOf("part", id), listOf(CHAPTER_TAG, encodeChapters(chapters))))
    }

    @Serializable
    private data class Payload(val version: Int = 1, val chapters: List<PartChapter>, val hasMusic: Boolean = false, val key: String? = null)

    companion object {
        const val KIND = SkativeKinds.PART
        const val CHAPTER_TAG = "skative:part-chapters"
        const val MAX_CHAPTERS = 60
        const val MAX_CHAPTER_BYTES = 48_000
        private val ID = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val PUBKEY = Regex("^[0-9a-fA-F]{64}$")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun address(author: String, id: String): String = "$KIND:${author.lowercase()}:$id"
        fun parseAddress(address: String): Pair<String, String>? {
            val pieces = address.split(':', limit = 3)
            return if (pieces.size == 3 && pieces[0] == KIND.toString() && PUBKEY.matches(pieces[1]) && ID.matches(pieces[2]))
                pieces[1].lowercase() to pieces[2] else null
        }
        fun encodeChapters(chapters: List<PartChapter>): String = json.encodeToString(chapters)
        fun decodeChapters(text: String?, author: String? = null): List<PartChapter> = runCatching {
            if (text == null || text.toByteArray(Charsets.UTF_8).size > MAX_CHAPTER_BYTES) return emptyList()
            val chapters = json.decodeFromString<List<PartChapter>>(text)
            if (!validChapters(chapters, author)) return emptyList()
            chapters
        }.getOrDefault(emptyList())
        private fun validChapters(chapters: List<PartChapter>, author: String?): Boolean =
            chapters.isNotEmpty() && chapters.size <= MAX_CHAPTERS && chapters.zipWithNext().all { (a, b) -> a.startMs <= b.startMs } &&
                chapters.all { c -> c.startMs >= 0 && c.endMs > c.startMs && c.endMs <= 24 * 60 * 60 * 1000L &&
                    c.label.isNotBlank() && c.label.length <= 200 && c.sport in Nip71Video.SPORT_HASHTAGS && ID.matches(c.trickId) &&
                    (c.claimAddress == null || SkativeClaim.parseAddress(c.claimAddress)?.let { (kind, owner, id) ->
                        kind == SkativeKinds.CLAIM && ID.matches(id) && (author == null || owner.equals(author, ignoreCase = true))
                    } == true) }

        fun chaptersOfVideo(event: NostrEvent): List<PartChapter> {
            val part = event.tagValue("part") ?: return emptyList()
            if (parseAddress(event.tagValue("a").orEmpty()) != (event.pubkey.lowercase() to part)) return emptyList()
            val chapters = decodeChapters(event.tagValue(CHAPTER_TAG), event.pubkey)
            val duration = Nip71Video.parse(event)?.variants?.firstOrNull()?.durationSeconds ?: return emptyList()
            return chapters.takeIf { duration.isFinite() && duration > 0 && it.all { c ->
                c.endMs <= duration * 1000 + 1000 && (c.claimAddress == null || c.claimPublic)
            } }.orEmpty()
        }

        fun withdrawal(id: String, at: Long) = UnsignedEvent(KIND, at, listOf(listOf("d", id), listOf("deleted", "1")), "")
        fun parseWithdrawal(event: UnsignedEvent): String? =
            event.tagValue("d")?.takeIf { event.kind == KIND && ID.matches(it) && event.tags.any { t -> t == listOf("deleted", "1") } }

        fun parse(event: NostrEvent): SkativePart? = if (event.verify()) parse(UnsignedEvent(event.kind, event.createdAt, event.tags, event.content), event.pubkey)
            ?.takeIf { it.visibility == Visibility.PUBLIC } else null
        fun parse(event: UnsignedEvent, author: String): SkativePart? = runCatching {
            if (event.kind != KIND || !PUBKEY.matches(author) || event.content.toByteArray(Charsets.UTF_8).size > MAX_CHAPTER_BYTES) return null
            val id = event.tagValue("d")?.takeIf { ID.matches(it) } ?: return null
            val title = event.tagValue("title")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: return null
            val sport = event.tagValue("sport")?.takeIf { it in Nip71Video.SPORT_HASHTAGS } ?: return null
            val tier = Visibility.fromTag(event.tagValue("visibility")) ?: return null
            if (tier == Visibility.PRIVATE) return null
            val payload = json.decodeFromString<Payload>(event.content)
            if (payload.version != 1 || !validChapters(payload.chapters, author)) return null
            val video = Nip71Video.parseTags(Nip71Video.KIND_NORMAL, event.tags, "")?.variants?.singleOrNull() ?: return null
            if (!video.url.startsWith("https://") || video.sha256?.let { !PUBKEY.matches(it) } != false ||
                video.image?.startsWith("https://") == false || video.durationSeconds?.let { !it.isFinite() || it <= 0 } != false) return null
            val key = payload.key?.let(ClipCrypto.ClipKey::parse)
            if (tier == Visibility.PUBLIC && payload.key != null) return null
            if (tier == Visibility.PUBLIC && payload.chapters.any { it.claimAddress != null && !it.claimPublic }) return null
            if (tier == Visibility.FRIENDS && (key == null || key.blobHash != video.sha256)) return null
            if (payload.chapters.any { it.endMs > video.durationSeconds!! * 1000 + 1000 }) return null
            SkativePart(id, title, sport, tier, video, payload.chapters, payload.hasMusic, SkativeClaim.hasU18Warning(event.tags), key)
        }.getOrNull()
    }
}
