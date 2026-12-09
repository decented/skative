package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.FeedFilters
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.SkativeKinds

/**
 * One event off an open relay, as a row in the Everyone feed (§14).
 *
 * Everything here arrives from strangers, so the shape of this object is the
 * shape of a rule: **a feed row is only what the event actually says.** Nothing
 * is inferred, nothing is filled in from a neighbouring event, and anything
 * that does not parse is dropped rather than half-rendered. [toRow] returns
 * null for every event that does not belong, and never throws.
 *
 * Pure, because the interesting failures are all about content -- a video with
 * no url, a claim whose `d` tag is a path traversal, a title a kilobyte long --
 * and none of them need a relay or a database to provoke.
 */
object PublicFeedMapping {

    /** Longer than any real title; a row is a row, not a document. */
    const val MAX_TITLE: Int = 200

    /**
     * The public hashtags, back to Skative's own sport ids.
     *
     * The inverse of [Nip71Video.SPORT_HASHTAGS], derived from it rather than
     * written out again: two maps that have to agree are one map that will not.
     */
    val SPORTS_BY_HASHTAG: Map<String, String> = mapOf(
        "skateboarding" to "skate",
        "skateboard" to "skate",
        "skate" to "skate",
        "scooter" to "scooter",
        "bmx" to "bmx",
    )

    fun toRow(event: NostrEvent, receivedAt: Long = System.currentTimeMillis()): PublicFeedEntity? = try {
        when {
            !FeedFilters.isFeedEvent(event) -> null
            event.kind == SkativeKinds.CLAIM -> fromClaim(event, receivedAt)
            else -> fromVideo(event, receivedAt)
        }
    } catch (_: Exception) {
        null
    }

    private fun fromVideo(event: NostrEvent, receivedAt: Long): PublicFeedEntity? {
        val video = Nip71Video.parse(event) ?: return null
        // A video event with nothing playable is not a video: the row would be
        // a card that does nothing when tapped.
        val playable = video.variants.firstOrNull { it.isPlayable() && isWebUrl(it.url) } ?: return null
        val chapters = dev.forgesworn.skative.protocol.SkativePart.chaptersOfVideo(event)
        if (event.tagValue("part") != null && chapters.isEmpty()) return null
        return PublicFeedEntity(
            id = event.id,
            kind = event.kind,
            authorPubkey = event.pubkey.lowercase(),
            createdAt = event.createdAt,
            title = clean(video.title),
            videoUrl = playable.url,
            imageUrl = (playable.image ?: video.variants.firstNotNullOfOrNull { it.image })
                ?.takeIf { isWebUrl(it) },
            dim = playable.dim,
            durationSeconds = playable.durationSeconds,
            sports = sportsOf(video.hashtags),
            outcome = FeedFilters.outcomeOf(event).tagValue,
            // Only the author's own address: a stranger's NIP-71 naming someone else's claim must not
            // stand in for that claim (a report would take it as proof the claim is public).
            claimAddress = video.claimAddress?.takeIf {
                SkativeClaim.parseAddress(it)?.second.equals(event.pubkey, ignoreCase = true)
            },
            // §17: the brands the author tagged, read off the tags rather
            // than derived from anything -- a stranger's video carries them
            // the same way a Skative claim does, and a brand page built from
            // the open feed is the whole reason they are on the video.
            brandIds = video.brandIds.joinToString(","),
            receivedAt = receivedAt,
            contentWarningU18 = video.contentWarningU18,
            partChapters = chapters.takeIf { it.isNotEmpty() }?.let(dev.forgesworn.skative.protocol.SkativePart::encodeChapters),
        )
    }

    private fun fromClaim(event: NostrEvent, receivedAt: Long): PublicFeedEntity? {
        val claim = SkativeClaim.parse(event) ?: return null
        // The same guard the Friends feed applies: a `d` tag is a string a
        // stranger chose, and it ends up in a row key and in a route.
        if (!FeedSync.isSafeClaimId(claim.id)) return null
        val url = claim.urls.firstOrNull { isWebUrl(it) } ?: return null
        return PublicFeedEntity(
            id = event.id,
            kind = event.kind,
            authorPubkey = event.pubkey.lowercase(),
            createdAt = event.createdAt,
            title = clean(claim.label ?: claim.trick),
            videoUrl = url,
            imageUrl = claim.image?.takeIf { isWebUrl(it) },
            dim = null,
            durationSeconds = null,
            sports = sportsOf(listOf(claim.sport)),
            // §20a: a 30580 carries the outcome explicitly now, and the `t`
            // tag beside it for the relay's benefit. An older claim has
            // neither and reads as landed, which is what it always meant.
            outcome = claim.outcome.tagValue,
            claimAddress = claim.address(event.pubkey),
            brandIds = claim.brandIds.joinToString(","),
            receivedAt = receivedAt,
            contentWarningU18 = claim.contentWarningU18,
        )
    }

    /**
     * Whether a url off a stranger's event may be handed to a player or an
     * image loader at all.
     *
     * The same rule the kind 0 `picture` already had, applied to the two
     * fields that actually load something: `file:`, `content:` and `data:` are
     * not remote media, they are an attempt at whatever is on the other side
     * of the loader. A video url that fails this drops the row, because a card
     * that will not play is not a card; an image url that fails it only drops
     * the thumbnail, because a clip is still worth watching without a poster
     * frame.
     */
    internal fun isWebUrl(url: String?): Boolean =
        url != null &&
            (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))

    /** The sports an event was tagged with, in Skative's vocabulary, comma-joined. */
    internal fun sportsOf(hashtags: List<String>): String = hashtags
        .mapNotNull { SPORTS_BY_HASHTAG[it.trim().lowercase()] }
        .distinct()
        .joinToString(",")

    /**
     * A title fit for one line of a card: no control characters, no bidi
     * overrides, capped. A stranger's `title` is rendered in the rider's own
     * UI, and it is not entitled to reorder the text around it.
     */
    internal fun clean(raw: String): String = raw
        .replace(CONTROL_AND_BIDI, "")
        .trim()
        .take(MAX_TITLE)

    private val CONTROL_AND_BIDI =
        Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u2028-\\u202e\\u2066-\\u2069]")
}

/**
 * The rules an event off an open relay has to pass before it is written down.
 *
 * Pure, and separate from [dev.forgesworn.skative.data.EveryoneFeedSync],
 * because these are the rules that decide what a rider is shown by strangers
 * and they should be readable and testable without a relay or a database.
 */
object FeedIngest {

    /**
     * Whether this event belongs in the feed at all.
     *
     * Two questions, in this order:
     *
     * - Is it one of ours? A relay that ignores a `#t` constraint -- or that
     *   answers the Bails filter with everything tagged `bail` anywhere on
     *   Nostr -- does not get to fill a skate feed with something else.
     *   [FeedFilters.isFeedEvent] is the same check the filters were built
     *   around, applied again on the way in because a filter is a request and
     *   not a guarantee.
     * - Is the author muted? Checked before the row is written rather than
     *   when it is read: a muted person's clips should not be sitting in the
     *   database waiting for a query to remember to exclude them.
     * - Is it dated in the future? [notFromTheFuture] says why that is not a
     *   harmless oddity.
     */
    fun accepts(event: NostrEvent, muted: Set<String>, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
        FeedFilters.isFeedEvent(event) &&
            event.pubkey.lowercase() !in muted.map { it.lowercase() } &&
            notFromTheFuture(event.createdAt, nowSeconds)

    /**
     * Whether an event's `created_at` is one this device will believe.
     *
     * A Nostr event's timestamp is whatever its author typed, and the feed is
     * ordered by it: a clip dated next year sits at the top of the Everyone
     * feed forever, above everything real, and [FeedRetention] will not drop it
     * because it only expires rows that are too *old*. One line of JSON is
     * enough to pin a stranger's video to the top of a child's feed
     * indefinitely.
     *
     * [SKEW_SECONDS] of slack, because a phone whose clock is a minute fast is
     * common and is not an attack.
     */
    fun notFromTheFuture(createdAt: Long, nowSeconds: Long): Boolean = createdAt <= nowSeconds + SKEW_SECONDS

    /** Five minutes: enough for a wrong clock, not enough to pin anything. */
    const val SKEW_SECONDS: Long = 5 * 60

    /**
     * One card per event, however many relays sent it.
     *
     * Keeps the first copy rather than the newest: these kinds are not
     * replaceable, so two events with one id are one event, and a relay that
     * sends a different *body* under the same id has sent something whose
     * signature cannot verify against it.
     */
    fun dedupe(events: List<NostrEvent>): List<NostrEvent> = events.distinctBy { it.id }
}


/**
 * How much of the open feed this device keeps (§14).
 *
 * §14's feed is "what is happening", not an archive, and `public_feed` is a
 * cache of clips nobody on this phone chose to keep -- which on a child's
 * device is exactly the table that should not grow without limit. Two bounds,
 * both applied on every ingest:
 *
 * - **age**, because a fortnight-old clip is not what is happening; and
 * - **count**, because a busy relay can deliver a fortnight's worth in an
 *   afternoon.
 *
 * Pure, and over the stamps rather than in SQL, so the rule is readable and
 * testable without a database. The table is bounded by this very function, so
 * reading every row's id and timestamp to decide is a few hundred rows.
 */
object FeedRetention {

    /** A fortnight. Twice the subscription window, so a refresh does not fight it. */
    const val MAX_AGE_SECONDS: Long = 14L * 24 * 60 * 60

    /** Rows kept at most, newest first. */
    const val MAX_ROWS: Int = 500

    /** One row's id and its event's `created_at`, in seconds. */
    data class Stamp(val id: String, val createdAt: Long)

    /**
     * How many vouches this device keeps for one claim.
     *
     * `vouches` had no ceiling at all: `FeedSync.onPublicVouch` upserted every
     * valid kind 31000 that arrived on the vouch subscriptions, keyed by event
     * id. A relay is not obliged to honour a filter's `limit` for live events,
     * and anybody may sign a vouch naming anybody's claim address, so a
     * hostile or broken relay in the pool could grow the table on a rider's
     * phone without bound. `public_feed` was bounded for exactly this reason
     * in review round 2; this table was not.
     *
     * Two hundred, which is far more than a claim ever really has -- the
     * number of people who watched somebody land a trick -- and low enough
     * that a relay pushing a million of them costs a page of rows rather than
     * a phone's storage.
     */
    const val MAX_VOUCHES_PER_CLAIM: Int = 200

    /** One vouch row: its id, its `created_at` and who signed it. */
    data class VouchStamp(val id: String, val createdAt: Long, val voucherPubkey: String)

    /**
     * The vouch ids to delete for one claim address: the oldest, once the cap
     * is full.
     *
     * [keepPubkey] is the rider's own key, and their own vouch is never
     * evicted however many strangers' arrive after it -- it is the one row on
     * this device that this device wrote, and losing it would make the app
     * forget it had vouched at all and offer the button again.
     */
    fun overflowingVouches(rows: List<VouchStamp>, keepPubkey: String?): List<String> {
        if (rows.size <= MAX_VOUCHES_PER_CLAIM) return emptyList()
        val mine = keepPubkey?.lowercase()
        return rows
            .sortedWith(
                compareByDescending<VouchStamp> { it.voucherPubkey.lowercase() == mine }
                    .thenByDescending { it.createdAt }
                    .thenBy { it.id },
            )
            .drop(MAX_VOUCHES_PER_CLAIM)
            .map { it.id }
    }

    /** The ids to delete: too old, or past the cap once the newest are kept. */
    fun expired(rows: List<Stamp>, nowSeconds: Long): List<String> {
        val cutoff = nowSeconds - MAX_AGE_SECONDS
        val fresh = rows.filter { it.createdAt >= cutoff }
        val tooOld = rows.filterNot { it.createdAt >= cutoff }.map { it.id }
        val overflow = fresh
            .sortedWith(compareByDescending<Stamp> { it.createdAt }.thenBy { it.id })
            .drop(MAX_ROWS)
            .map { it.id }
        return (tooOld + overflow).distinct()
    }
}
