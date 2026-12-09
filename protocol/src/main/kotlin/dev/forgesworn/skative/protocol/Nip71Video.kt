package dev.forgesworn.skative.protocol

/**
 * A NIP-71 video event: kind 21 for a normal video, kind 22 for a short one.
 *
 * This is Skative's half of the open feed (decisions v0.2 §14). A Public claim
 * is published twice -- the structured kind 30580 for other Skative clients,
 * and one of these so that Amethyst, Primal, Olas and any other video client
 * shows the clip as an ordinary Nostr video. The `a` tag points back at the
 * 30580, so a client that does understand Skative can pick up the trick, the
 * spot and the vouches from there.
 *
 * The media lives in `imeta` tags (NIP-92): one variadic tag per variant,
 * whose entries are space-delimited `key value` pairs. Skative emits a single
 * variant -- it uploads one file -- but other clients emit several at
 * descending resolutions, so [parse] keeps them all in order and
 * [playableUrl] picks the first one this client can actually open.
 *
 * [parse] never throws: these events come from strangers.
 */
data class Nip71Video(
    /** [KIND_NORMAL] or [KIND_SHORT]. */
    val kind: Int,
    /** `title`: for a Skative clip, the claim's human-readable label. */
    val title: String,
    /** The `imeta` variants, in the order the event lists them. */
    val variants: List<Imeta> = emptyList(),
    /** `published_at`: unix seconds of the first publication. */
    val publishedAt: Long? = null,
    /** `t`: `skative`, the sport, and `bail` when the clip is one. */
    val hashtags: List<String> = emptyList(),
    /** `a`: the `30580:<pubkey>:<d>` claim this clip is the evidence for. */
    val claimAddress: String? = null,
    /**
     * `p`: the pubkeys of the people in the video.
     *
     * Used by a published train (decisions v0.2 section 15), where it names
     * **only** the riders whose segments were accepted. That restriction is
     * not a detail: a `p` tag is a public statement that somebody is in a
     * video, and a rider who has not answered -- or has quietly declined,
     * which sends nothing -- has said no such thing. Anything that is not a
     * 64-hex pubkey is dropped rather than published as one.
     */
    val participants: List<String> = emptyList(),
    /** `alt`: an accessibility description. */
    val alt: String? = null,
    /**
     * The brands the rider tagged, as §17's repeatable `brand` tags with
     * `brandname` beside them.
     *
     * On the video as well as on the claim, because the open feed is where a
     * brand's clips are actually watched -- a client that has never heard of
     * kind 30580 still reads a `brand` tag, and a brand page built from the
     * public feed needs it.
     */
    val brandIds: List<String> = emptyList(),
    /** The names for [brandIds]. */
    val brandNames: Map<String, String> = emptyMap(),
    /** The event content: a summary, which Skative leaves to the caption. */
    val description: String = "",
    /** `["content-warning", "u18"]`, as on the claim beside it (report abuse v1a, decision 9). False writes nothing. */
    val contentWarningU18: Boolean = false,
) {
    /**
     * One `imeta` variant. [url] is required by NIP-92 and is what makes a
     * variant worth carrying at all, so it is not nullable and a url-less
     * `imeta` is dropped on the way in.
     */
    data class Imeta(
        val url: String,
        /** `m`: the media type, e.g. `video/mp4`. */
        val mimeType: String? = null,
        /** `x`: sha256 of the file, lower-case hex. */
        val sha256: String? = null,
        /** `image`: a preview frame at this resolution. */
        val image: String? = null,
        /** `dim`: `<width>x<height>` in pixels. */
        val dim: String? = null,
        /** `duration`: seconds, fractional per NIP-71. */
        val durationSeconds: Double? = null,
    ) {
        /** The space-delimited key/value entries, in NIP-92 order, minus absent keys. */
        fun toTag(): List<String> = buildList {
            add("imeta")
            add("url $url")
            mimeType?.let { add("m $it") }
            sha256?.let { add("x ${it.normaliseHex()}") }
            image?.let { add("image $it") }
            dim?.let { add("dim $it") }
            durationSeconds?.let { add("duration ${formatSeconds(it)}") }
        }

        /** Whether this client can open [url] directly. */
        fun isPlayable(): Boolean =
            url.isNotBlank() && (mimeType == null || PLAYABLE_TYPES.any { mimeType.equals(it, ignoreCase = true) } || mimeType.startsWith("video/", ignoreCase = true))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = kind, createdAt = createdAt, tags = toTags(), content = description)

    fun toTags(): List<List<String>> = buildList {
        add(listOf("title", title))
        publishedAt?.let { add(listOf("published_at", it.toString())) }
        variants.forEach { add(it.toTag()) }
        hashtags.forEach { add(listOf("t", it)) }
        claimAddress?.let { add(listOf("a", it)) }
        participants.filter { PUBKEY.matches(it) }.forEach { add(listOf("p", it.normaliseHex())) }
        alt?.let { add(listOf("alt", it)) }
        addAll(BrandTags.tagsFor(brandIds, brandNames))
        if (contentWarningU18) add(listOf(SkativeClaim.CONTENT_WARNING_TAG, SkativeClaim.CONTENT_WARNING_U18))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /**
     * The url the player should try first: the first variant that has a url
     * and either says nothing about its media type or names one this client
     * can open. A variant whose `m` is, say, `application/pdf` is skipped
     * rather than handed to the player.
     */
    fun playableUrl(): String? = variants.firstOrNull { it.isPlayable() }?.url

    companion object {
        /**
         * NIP-71's kinds. Deliberately not added to [SkativeKinds]: these are
         * not Skative's own kinds, they are the open video kinds Skative reads
         * and writes alongside everyone else.
         */
        const val KIND_NORMAL: Int = 21

        /** A short, mostly vertical video: "stories", "reels", "shorts". */
        const val KIND_SHORT: Int = 22

        /** The umbrella hashtag every Skative clip carries (decisions v0.2 §14). */
        const val FEED_HASHTAG: String = "skative"

        /** The hashtag a bail carries, so the Bails filter can find it. */
        const val BAIL_HASHTAG: String = "bail"

        /**
         * The same for a fail: committed to and not landed (§20a).
         *
         * A second tag rather than widening `bail` to mean both, because the
         * open feed is other people's clients as well as ours -- a rider on
         * Amethyst searching #bail asked for bails -- and because §14's filter
         * can ask for the two values under one `#t` key in a single filter.
         */
        const val FAIL_HASHTAG: String = "fail"

        /**
         * The same for a sketchy (§30): committed to and rode away, but not
         * the full trick -- the owner's own "almost". A third tag rather than
         * folding into [FAIL_HASHTAG] or [BAIL_HASHTAG], for the same reason
         * those two are separate: a rider on another client searching one
         * word did not ask for the other two.
         */
        const val SKETCHY_HASHTAG: String = "sketchy"

        /** Above this many seconds a clip is a normal video, however it is shaped. */
        const val SHORT_MAX_SECONDS: Double = 60.0

        /**
         * Catalogue sport id to the public hashtag riders outside Skative
         * already search for. `skate` is Skative's internal id; the world's
         * hashtag is `skateboarding`.
         */
        val SPORT_HASHTAGS: Map<String, String> = mapOf(
            "skate" to "skateboarding",
            "skateboard" to "skateboarding",
            "skateboarding" to "skateboarding",
            "scooter" to "scooter",
            "bmx" to "bmx",
        )

        private val PUBKEY = Regex("^[0-9a-fA-F]{64}$")

        private val PLAYABLE_TYPES = listOf("application/x-mpegURL", "application/vnd.apple.mpegurl")

        private fun formatSeconds(seconds: Double): String =
            if (seconds.isFinite() && seconds == Math.floor(seconds)) seconds.toLong().toString() else seconds.toString()

        /** Returns null for anything that is not a NIP-71 video event. Never throws. */
        fun parse(event: NostrEvent): Nip71Video? =
            if (event.kind != KIND_NORMAL && event.kind != KIND_SHORT) {
                null
            } else {
                parseTags(event.kind, event.tags, event.content)
            }

        /**
         * The same, for a video as it arrives inside a NIP-59 wrap: a Friends
         * train (decisions v0.2 §15) is one of these as a rumor, never signed.
         */
        fun parse(rumor: UnsignedEvent): Nip71Video? =
            if (rumor.kind != KIND_NORMAL && rumor.kind != KIND_SHORT) {
                null
            } else {
                parseTags(rumor.kind, rumor.tags, rumor.content)
            }

        internal fun parseTags(kind: Int, tags: List<List<String>>, content: String): Nip71Video? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            Nip71Video(
                kind = kind,
                // An untitled video is still a video; a feed row can fall back
                // to the poster's name rather than dropping the clip.
                title = first("title").orEmpty(),
                variants = tags.filter { it.isNotEmpty() && it[0] == "imeta" }.mapNotNull { parseImeta(it) },
                publishedAt = first("published_at")?.toLongOrNull(),
                hashtags = tags.filter { it.size >= 2 && it[0] == "t" }.map { it[1] }.filter { it.isNotEmpty() },
                claimAddress = first("a"),
                participants = tags.filter { it.size >= 2 && it[0] == "p" }
                    .map { it[1] }
                    .filter { PUBKEY.matches(it) }
                    .map { it.normaliseHex() },
                alt = first("alt"),
                brandIds = BrandTags.parse(tags).brandIds,
                brandNames = BrandTags.parse(tags).names,
                description = content,
                contentWarningU18 = SkativeClaim.hasU18Warning(tags),
            )
        } catch (_: Exception) {
            null
        }

        /**
         * One `imeta` tag. Entries are `key value` with the value running to
         * the end of the entry, so a url containing spaces (they exist) is not
         * cut in half. Repeated keys keep the first, which is NIP-92's primary;
         * `fallback`, `service` and `bitrate` are read by other clients and
         * ignored here. No url means nothing to play, so no variant.
         */
        private fun parseImeta(tag: List<String>): Imeta? {
            val fields = mutableMapOf<String, String>()
            for (entry in tag.drop(1)) {
                val space = entry.indexOf(' ')
                if (space <= 0) continue
                val key = entry.substring(0, space)
                val value = entry.substring(space + 1).trim()
                if (value.isNotEmpty()) fields.putIfAbsent(key, value)
            }
            val url = fields["url"]?.takeIf { it.isNotBlank() } ?: return null
            return Imeta(
                url = url,
                mimeType = fields["m"],
                sha256 = fields["x"]?.normaliseHex(),
                image = fields["image"],
                dim = fields["dim"],
                durationSeconds = fields["duration"]?.toDoubleOrNull(),
            )
        }

        /**
         * The video event for a Public claim (decisions v0.2 §14).
         *
         * Kind 22 is claimed only when the clip is *known* to be a short
         * vertical one: portrait dimensions and a duration under
         * [SHORT_MAX_SECONDS]. Missing dimensions or a missing duration fall
         * back to kind 21, because 22 is an assertion about the shape of the
         * video and a client that guesses it wrong puts a landscape clip into
         * a full-screen portrait player.
         */
        fun fromClaim(
            sport: String,
            label: String,
            videoUrl: String,
            sha256: String? = null,
            imageUrl: String? = null,
            width: Int? = null,
            height: Int? = null,
            durationSeconds: Double? = null,
            outcome: ClaimOutcome = ClaimOutcome.LANDED,
            claimAddress: String? = null,
            brandIds: List<String> = emptyList(),
            brandNames: Map<String, String> = emptyMap(),
            createdAt: Long = System.currentTimeMillis() / 1000,
            contentWarningU18: Boolean = false,
        ): Nip71Video {
            val vertical = width != null && height != null && height > width
            val short = durationSeconds != null && durationSeconds < SHORT_MAX_SECONDS
            val sportHashtag = SPORT_HASHTAGS[sport.lowercase()]
            return Nip71Video(
                kind = if (vertical && short) KIND_SHORT else KIND_NORMAL,
                title = label,
                variants = listOf(
                    Imeta(
                        url = videoUrl,
                        mimeType = mimeTypeFor(videoUrl),
                        sha256 = sha256,
                        image = imageUrl,
                        dim = if (width != null && height != null) "${width}x$height" else null,
                        durationSeconds = durationSeconds,
                    ),
                ),
                publishedAt = createdAt,
                hashtags = buildList {
                    add(FEED_HASHTAG)
                    sportHashtag?.let { add(it) }
                    outcome.hashtag?.let { add(it) }
                },
                claimAddress = claimAddress,
                alt = label,
                brandIds = brandIds,
                brandNames = brandNames,
                contentWarningU18 = contentWarningU18,
            )
        }

        /**
         * The media type for an upload url. Blossom serves blobs named by
         * their hash with no extension at all, and everything Skative uploads
         * is mp4, so that is the fallback rather than `application/octet-stream`
         * -- which some players refuse outright.
         */
        internal fun mimeTypeFor(url: String): String =
            when (url.substringBefore('?').substringAfterLast('.', "").lowercase()) {
                "mov" -> "video/quicktime"
                "webm" -> "video/webm"
                "m3u8" -> "application/x-mpegURL"
                else -> "video/mp4"
            }
    }
}
