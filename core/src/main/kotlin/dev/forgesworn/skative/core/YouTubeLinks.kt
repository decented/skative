package dev.forgesworn.skative.core

import java.net.URLDecoder

/** What a saved tutorial link points at. Stored as its name. */
enum class LinkKind {
    VIDEO,
    PLAYLIST,
    ;

    companion object {
        fun fromStored(value: String): LinkKind = entries.firstOrNull { it.name == value } ?: VIDEO
    }
}

/** What [YouTubeLinks.clean] made of a pasted or received link. */
sealed class CleanResult {

    /** A link that is fit to keep: it is in canonical form and names a YouTube video or playlist. */
    sealed class Ok : CleanResult() {
        /** The one canonical form, `https://www.youtube.com/...`. */
        abstract val url: String
        abstract val kind: LinkKind
    }

    /**
     * A video: `watch?v=<id>`, with the playlist it was in when the link said so, and a start time in seconds.
     */
    data class Video(
        val videoId: String,
        val listId: String? = null,
        val startSeconds: Int? = null,
    ) : Ok() {
        override val kind: LinkKind get() = LinkKind.VIDEO
        override val url: String
            get() = buildString {
                append("https://www.youtube.com/watch?v=").append(videoId)
                listId?.let { append("&list=").append(it) }
                startSeconds?.let { append("&t=").append(it) }
            }
    }

    /** A playlist on its own: `playlist?list=<id>`. */
    data class Playlist(val listId: String) : Ok() {
        override val kind: LinkKind get() = LinkKind.PLAYLIST
        override val url: String get() = "https://www.youtube.com/playlist?list=$listId"
    }

    /** Anything else. [reason] is the line a rider is shown. */
    data class Refused(val reason: String = YouTubeLinks.REFUSAL) : CleanResult()
}

/**
 * The link cleaner (§32b, §35 session 11): an allow-list, not a strip-list.
 *
 * It accepts a YouTube video or playlist on one of six hosts and writes every
 * one of them as the same canonical URL. Every parameter but the video, the
 * playlist and a start time is dropped, which is why it is an allow-list: a
 * list of trackers goes stale the next time YouTube invents one.
 *
 * Pure, and run again on every link that arrives from another rider before it
 * is shown or opened: a sender's app is never trusted to have done it.
 *
 * Decisions where the plan was silent:
 * - A link pasted without its scheme (`youtu.be/<id>`, as chat apps copy it)
 *   is read as https. Any *other* scheme is refused.
 * - A start time of zero, or one that does not parse, or one past a day, is
 *   dropped and the link kept. A bad video id refuses the link.
 * - A bad playlist id beside a good video is dropped (the video is what was
 *   saved); on its own it refuses.
 * - `watch?list=<id>` with no video is the playlist.
 * - A port, a userinfo part, a trailing dot, a backslash or any whitespace
 *   refuses: each is a way to dress one host as another.
 */
object YouTubeLinks {

    const val REFUSAL = "YouTube links only"

    private const val MAX_INPUT = 2048
    private const val MAX_START_SECONDS = 24 * 60 * 60

    private val REFUSED = CleanResult.Refused()

    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val LIST_ID = Regex("^[A-Za-z0-9_-]{2,64}$")
    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*:")
    private val PLAIN_SECONDS = Regex("^[0-9]{1,6}$")
    private val HMS = Regex("^(?:([0-9]{1,5})h)?(?:([0-9]{1,5})m)?(?:([0-9]{1,5})s)?$")

    private val YOUTUBE_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com")
    private val SHORT_HOST = "youtu.be"
    private val NOCOOKIE_HOSTS = setOf("youtube-nocookie.com", "www.youtube-nocookie.com")

    /** Whether [id] is shaped like a video id. For callers that build an embed from a stored id. */
    fun isVideoId(id: String): Boolean = VIDEO_ID.matches(id)

    /** Whether [id] is shaped like a playlist id. */
    fun isListId(id: String): Boolean = LIST_ID.matches(id)

    fun clean(input: String): CleanResult {
        val raw = input.trim()
        if (raw.isEmpty() || raw.length > MAX_INPUT) return REFUSED
        if (raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return REFUSED

        val rest = when {
            raw.startsWith("https://", ignoreCase = true) -> raw.substring(8)
            raw.startsWith("http://", ignoreCase = true) -> raw.substring(7)
            raw.startsWith("//") -> return REFUSED
            SCHEME.containsMatchIn(raw) -> return REFUSED
            else -> raw
        }

        val withoutFragment = rest.substringBefore('#')
        val query = if ('?' in withoutFragment) withoutFragment.substringAfter('?') else ""
        val beforeQuery = withoutFragment.substringBefore('?')
        val authority = beforeQuery.substringBefore('/')
        val path = if ('/' in beforeQuery) beforeQuery.substring(beforeQuery.indexOf('/')) else ""

        // No userinfo, port, escape or trailing dot: what is left must be one of the six hosts to the letter.
        if (authority.any { it == '@' || it == ':' || it == '%' }) return REFUSED
        val host = authority.lowercase()
        val segments = segments(path) ?: return REFUSED
        val params = parseQuery(query)

        return when (host) {
            SHORT_HOST -> if (segments.size == 1) video(segments[0], params) else REFUSED
            in NOCOOKIE_HOSTS ->
                if (segments.size == 2 && segments[0] == "embed") embed(segments[1], params) else REFUSED
            in YOUTUBE_HOSTS -> when {
                segments == listOf("watch") -> watch(params)
                segments == listOf("playlist") -> playlist(params)
                segments.size == 2 && (segments[0] == "shorts" || segments[0] == "live") -> video(segments[1], params)
                segments.size == 2 && segments[0] == "embed" -> embed(segments[1], params)
                else -> REFUSED
            }
            else -> REFUSED
        }
    }

    // ---- the shapes ---------------------------------------------------------------

    private fun watch(params: Map<String, String?>): CleanResult {
        if ("v" in params) {
            val id = params["v"]
            return if (id != null) video(id, params) else REFUSED
        }
        return playlist(params)
    }

    private fun embed(id: String, params: Map<String, String?>): CleanResult =
        // "videoseries" is eleven characters, so it would pass for a video id.
        if (id == "videoseries") playlist(params) else video(id, params)

    private fun video(id: String, params: Map<String, String?>): CleanResult {
        if (!VIDEO_ID.matches(id)) return REFUSED
        val list = params["list"]?.takeIf { LIST_ID.matches(it) }
        return CleanResult.Video(id, list, startSeconds(params))
    }

    private fun playlist(params: Map<String, String?>): CleanResult {
        val list = params["list"]?.takeIf { LIST_ID.matches(it) } ?: return REFUSED
        return CleanResult.Playlist(list)
    }

    // ---- the pieces ---------------------------------------------------------------

    /** The path's segments, or null for one that is not plain: an empty middle segment, an escape. */
    private fun segments(path: String): List<String>? {
        if (path.isEmpty() || path == "/") return emptyList()
        if (!path.startsWith("/") || '%' in path) return null
        val parts = path.substring(1).split('/')
        val trimmed = if (parts.last().isEmpty()) parts.dropLast(1) else parts
        return trimmed.takeIf { list -> list.none { it.isEmpty() } }
    }

    /** `key=value` pairs; the first of a repeated key wins. A value that does not decode is null. */
    private fun parseQuery(query: String): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        if (query.isEmpty()) return out
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = decode(pair.substringBefore('=')) ?: continue
            val value = if ('=' in pair) decode(pair.substringAfter('=')) else ""
            if (key !in out) out[key] = value
        }
        return out
    }

    private fun decode(value: String): String? =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }

    /** `t`, else `start`: the first of them that reads as a start time. */
    private fun startSeconds(params: Map<String, String?>): Int? =
        listOf("t", "start").firstNotNullOfOrNull { key -> params[key]?.let(::seconds) }

    /** `90`, `90s`, `1m30s`, `2m`, `1h2m3s`: 1 second to a day, or null. */
    internal fun seconds(value: String): Int? {
        val total = when {
            PLAIN_SECONDS.matches(value) -> value.toInt()
            else -> {
                val m = HMS.matchEntire(value) ?: return null
                if (m.groupValues.drop(1).all { it.isEmpty() }) return null
                val (h, mi, s) = m.groupValues.drop(1).map { it.toIntOrNull() ?: 0 }
                h * 3600 + mi * 60 + s
            }
        }
        return total.takeIf { it in 1..MAX_START_SECONDS }
    }
}
