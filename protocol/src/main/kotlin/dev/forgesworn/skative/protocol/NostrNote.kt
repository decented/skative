package dev.forgesworn.skative.protocol

/** A Public clip as one opt-in NIP-01 note (§56), with the video's NIP-92 metadata. */
object NostrNote {
    /** The video mapping supplies no location, and only these tags may leave in the note. */
    fun fromClaim(video: Nip71Video, outcome: ClaimOutcome, createdAt: Long): UnsignedEvent {
        val url = video.variants.first().url
        val hashtags = video.hashtags.joinToString(" ") { "#$it" }
        return UnsignedEvent(
            kind = SkativeKinds.TEXT_NOTE,
            createdAt = createdAt,
            content = "${video.title}, ${outcome.tagValue}\n\n$url\n\n$hashtags",
            tags = video.toTags().filter { it.firstOrNull() in setOf("imeta", "t", "a", "content-warning", "client") },
        )
    }
}
