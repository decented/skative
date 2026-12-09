package dev.forgesworn.skative.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room rows mirroring the domain model. Enums and modifier lists are stored as
 * strings so the schema stays legible in a sqlite browser and in the export.
 */

@Entity(tableName = "source_videos", indices = [Index("sha256")])
data class SourceVideoEntity(
    @PrimaryKey val id: String,
    val sha256: String,
    val capturedAt: Long?,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val deviceMake: String?,
    val deviceModel: String?,
    val contentUri: String?,
    /** [dev.forgesworn.skative.core.SourceOrigin]; defaulted for rows written before §16. */
    val origin: String = dev.forgesworn.skative.core.SourceOrigin.IMPORT,
    /**
     * The roll a **Keep & roll on** kept this take in (decisions-v0.2 §38),
     * or null for every other source video.
     *
     * Not in the domain [dev.forgesworn.skative.core.SourceVideo]: it is
     * about this phone's unsorted takes, which are not in a backup and mean
     * nothing on another phone. A quick keep is *to sort* while nothing has
     * been cut from it and no train is built from it; see
     * [SourceVideoDao.observeToSort].
     */
    val quickKeepRoll: String? = null,
)

@Entity(
    tableName = "clips",
    indices = [Index("sourceVideoId")],
    foreignKeys = [
        ForeignKey(
            entity = SourceVideoEntity::class,
            parentColumns = ["id"],
            childColumns = ["sourceVideoId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ClipEntity(
    @PrimaryKey val id: String,
    val sourceVideoId: String,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val filePath: String,
    val thumbnailPath: String,
    val stickerFrameMs: Long,
    val stickerCropX: Float,
    val stickerCropY: Float,
    val stickerCropSize: Float,
    val sha256: String,
    val createdAt: Long,
    /**
     * The trimmed clip's own pixel size, once something has measured it.
     *
     * Nullable rather than copied from the source video: a clip is a re-encode
     * and may not have the source's dimensions, and "nobody has measured this
     * one" is a different fact from "it is 1080 wide". A NIP-71 `dim` guessed
     * from the wrong number puts black bars down both sides of the clip in
     * every other client.
     */
    val width: Int? = null,
    val height: Int? = null,
    /**
     * The quarter turn the rider asked for on the trim step, clockwise.
     *
     * The frames in the file are already turned, so nothing reads this to
     * display the clip; it is here so a re-cut from the same source and a
     * sticker re-extracted from the written file agree with each other. Null
     * is a clip from before the button existed, which is upright by
     * definition.
     */
    val rotation: Int? = null,
    /** [dev.forgesworn.skative.core.Clip.fileStartMs] (§42). */
    val fileStartMs: Long? = null,
    /** [dev.forgesworn.skative.core.Clip.chapters] (§42). */
    val chapters: String? = null,
    /** [dev.forgesworn.skative.core.Clip.sourceBlobSha256] (§42). */
    val sourceBlobSha256: String? = null,
)

@Entity(tableName = "sessions", indices = [Index("date")])
data class SessionEntity(
    @PrimaryKey val id: String,
    val date: String,
    val spotId: String?,
    val spotName: String?,
    val createdAt: Long,
)

/**
 * A place to skate (decisions-v0.2 §12).
 *
 * Three kinds of row share this table and they are told apart by [source] and
 * [seedVersion]: a seeded park loaded from the APK's asset files, a spot that
 * arrived from the network as somebody's kind 30581, and the rider's own
 * ("the bank behind Tesco"). [editedLocally] is what keeps a newer seed from
 * walking over an edit the rider made -- a seed upgrade rewrites untouched
 * rows and leaves edited ones alone.
 *
 * The lists are comma-joined for the same reason claims' modifiers are: the
 * schema stays legible in a sqlite browser and in the export.
 */
@Entity(tableName = "spots", indices = [Index("name"), Index("geohash"), Index("kind")])
data class SpotEntity(
    @PrimaryKey val id: String,
    val name: String,
    val geohash: String?,
    val precision: Int,
    val kind: String = "park",
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Comma-joined sport ids. */
    val sports: String = "",
    /** Comma-joined feature ids. */
    val features: String = "",
    val surface: String? = null,
    val areaM2: Int? = null,
    val indoor: Boolean? = null,
    val lit: Boolean? = null,
    val access: String? = null,
    val hours: String? = null,
    /** The IANA zone the spot's own clock runs on; null falls back to the seed's. */
    val tz: String? = null,
    val website: String? = null,
    val description: String? = null,
    val status: String = "unknown",
    val source: String = "user",
    val sourceRef: String? = null,
    /**
     * The prices and the weekly timetable, as JSON.
     *
     * Two lists of small records, read and written whole and never queried
     * by a field of their own, so a JSON column costs one `Json.encodeToString`
     * and saves two tables and their joins. "Has prices" and "sessions today"
     * are decided in memory over a couple of thousand rows, the way every
     * other spot filter is.
     */
    val prices: String? = null,
    val sessions: String? = null,
    val calendarUrl: String? = null,
    val phone: String? = null,
    val brands: String? = null,
    /**
     * Comma-joined brand ids this shop stocks (§17's repeatable `carries`).
     *
     * Stored on the shop and nowhere else, exactly as [builtBy] is stored on
     * the park: [dev.forgesworn.skative.core.SpotBrands] derives the brand's
     * "Stocked by" from it, so the two sides cannot disagree.
     */
    val carries: String = "",
    val onlineOnly: Boolean? = null,
    /**
     * Comma-joined spot ids of the businesses that built this park (§13).
     *
     * Stored on the park and nowhere else. "Which parks did this firm build"
     * is derived by [dev.forgesworn.skative.core.SpotBuilders] over the
     * directory rather than kept as a second list on the builder's row, so
     * there is only one place the two sides could disagree and there is not
     * one.
     */
    val builtBy: String = "",
    val builtYear: Int? = null,
    /**
     * A coach's listing (§21a), all four columns empty or null on everything
     * else.
     *
     * Comma-joined for the same reason [carries] and [builtBy] are: they are
     * short lists read whole, never queried by element, and
     * [dev.forgesworn.skative.core.SpotCoaches] does the deriving in memory
     * over a directory of a couple of thousand rows.
     */
    val formats: String = "",
    val minRiders: Int? = null,
    val ages: String = "",
    /** Comma-joined spot ids this coach covers. */
    val covers: String = "",
    /** Seconds since the epoch, as the winning kind 30581 was created. */
    val updatedAt: Long = 0,
    val updatedBy: String? = null,
    /** The seed file version this row came from, or null for a row nobody seeded. */
    val seedVersion: Int? = null,
    /** True once the rider has saved an edit. A newer seed then leaves this row alone. */
    val editedLocally: Boolean = false,
)

/**
 * One kind 30581 as somebody published it: the wire form, kept whole.
 *
 * Anyone may publish a record for any spot id, so the table is keyed on the
 * pair and the merge (`SpotMerge`) decides which one the `spots` row shows.
 * The event JSON is stored verbatim rather than as parsed columns because the
 * history is the point -- a later version of the app must be able to re-read
 * a record it did not fully understand when it arrived.
 */
@Entity(tableName = "spot_records", primaryKeys = ["spotId", "authorPubkey"], indices = [Index("spotId"), Index("createdAt")])
data class SpotRecordEntity(
    val spotId: String,
    val authorPubkey: String,
    val eventId: String?,
    val eventJson: String,
    /** Seconds since the epoch. */
    val createdAt: Long,
    val receivedAt: Long,
)

/**
 * A NIP-32 flag on a spot: closed, outdated, wrong location, needs photos,
 * duplicate.
 *
 * Keyed on the event id where there is one and on a local UUID before the
 * flag has been published, so the row the rider sees the instant they tap is
 * the same row the relay's copy replaces.
 */
@Entity(tableName = "spot_flags", indices = [Index("spotId"), Index("createdAt")])
data class SpotFlagEntity(
    @PrimaryKey val id: String,
    val spotId: String,
    val spotAddress: String,
    val authorPubkey: String,
    /** [dev.forgesworn.skative.protocol.SpotFlagReason.tagValue]. */
    val reason: String,
    val note: String,
    val createdAt: Long,
    val eventId: String? = null,
    val eventJson: String? = null,
)

/**
 * A report (NIP-56, kind 1984) the rider has made, kept so they can see it and
 * withdraw it (§35 session 7).
 *
 * Written when the report is queued, before anything is sent, so the list shows
 * it at once as "not sent yet"; [eventId] is filled in once the kind 1984 has
 * gone out, and is what a NIP-09 withdrawal has to name. [authorPubkey] is the
 * rider who reported, so a second login on the phone does not see another
 * rider's reports. Not in the backup, like the spot flags.
 */
@Entity(tableName = "my_reports", indices = [Index("authorPubkey")])
data class MyReportEntity(
    /** A local UUID: the report has no event id until it has been sent. */
    @PrimaryKey val id: String,
    val authorPubkey: String,
    val targetPubkey: String,
    val targetEventId: String? = null,
    /** [dev.forgesworn.skative.protocol.ReportType.tagValue]. */
    val type: String,
    val note: String,
    /** Milliseconds. */
    val createdAt: Long,
    val eventId: String? = null,
    /**
     * The claim address (`30580:pk:d`) the report names, when the item has one
     * (report abuse v1a, decision 4). [targetEventId] is the event id otherwise.
     */
    val targetAddress: String? = null,
    /** [dev.forgesworn.skative.protocol.ReportType.label]: `harassment` or `violence`, null for a NIP-56 type. */
    val skativeType: String? = null,
    /** Went (or goes) as a gift-wrapped private report to the author, not a public kind 1984. */
    val isPrivate: Boolean = false,
    /** Milliseconds: when the reported rider asked this reporter for a second look, if they have. */
    val secondLookAt: Long? = null,
)

/**
 * A trick a friend suggested, or one the rider suggested to a friend: both
 * directions of §36b in one table (§35 session 10).
 *
 * [direction] is `IN` (a friend suggested it to [ownerPubkey]) or `OUT`
 * ([ownerPubkey] suggested it to [otherPubkey]). [ownerPubkey] is the logged-in
 * rider the row belongs to, so a second login on the phone sees none of it.
 * [state] is NEW, TAKEN, DISMISSED or LANDED for `IN`, and SENT, LANDED or
 * FAILED for `OUT` ([dev.forgesworn.skative.social.SuggestionState]).
 *
 * The variant is stored as a claim stores it: [contextId] is blank for none,
 * and [modifierIds] is sorted, comma-joined. Not in the backup, like the
 * reports: a suggestion is a passing nudge, not part of the rider's record.
 */
@Entity(
    tableName = "trick_suggestions",
    primaryKeys = ["ownerPubkey", "direction", "id"],
    indices = [Index("ownerPubkey", "direction", "state")],
)
data class TrickSuggestionEntity(
    /**
     * The suggestion's id, a UUID chosen by the suggester: the wire `d` tag.
     * Unique only with [ownerPubkey] and [direction]: two riders on one phone,
     * or the two ends of one suggestion, hold rows with the same id.
     */
    val id: String,
    val direction: String,
    val ownerPubkey: String,
    val otherPubkey: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val note: String,
    /** Seconds, from the rumor (or the clock, for an outgoing one). */
    val createdAt: Long,
    /** Milliseconds: when this device stored it. */
    val receivedAt: Long,
    val state: String,
    /** Milliseconds, once the rider landed it (`IN`) or heard that they did (`OUT`). */
    val landedAt: Long? = null,
)

/**
 * A YouTube link saved against a trick variant (§32, §35 session 11): the
 * rider's own save, or one a friend shared.
 *
 * One row is one (link, variant): the same URL saved for two tricks is two
 * rows. The variant is stored as a claim stores it: [contextId] is blank for
 * none, [modifierIds] sorted and comma-joined.
 *
 * Own saves have [fromPubkey] `''` and are the only rows in the backup. A
 * received row has the sender's pubkey and an [id] that is the sender's `d`
 * tag; the key is (owner, from, id), so a sender can only ever replace what
 * they themselves sent, never one of the rider's own rows. [url] is always the
 * canonical form: a received URL is cleaned again before it is stored.
 */
@Entity(
    tableName = "tutorial_links",
    primaryKeys = ["ownerPubkey", "fromPubkey", "id"],
    indices = [Index("ownerPubkey", "sport", "trickId")],
)
data class TutorialLinkEntity(
    /** A UUID chosen by the saver: the wire `d` tag. */
    val id: String,
    val ownerPubkey: String,
    /** The friend who shared it, or `''` for the rider's own save. */
    val fromPubkey: String = "",
    val url: String,
    /** [dev.forgesworn.skative.core.LinkKind]. */
    val kind: String,
    val title: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    /** Own saves: shared with Kin and Kith. Always false for a received row. */
    val shared: Boolean,
    /** Seconds. */
    val createdAt: Long,
    /**
     * Seconds: the last edit, which is the time the share carries. A received
     * row holds the rumor's time (never later than when it arrived), so a
     * re-share updates it and an older copy does not.
     */
    val updatedAt: Long,
)

/**
 * That a friend withdrew a saved link, kept so an older share of it that turns
 * up afterwards is not taken for news (§32, §35 session 11).
 *
 * A wrap is backdated by up to two days, so a share and its later withdrawal
 * reach a friend who syncs after both in any order. The rumor's own time
 * decides: a share is applied only if newer than [withdrawnAt], and a
 * withdrawal only if newer than the copy held. Same key as the row it
 * shadows, so a sender can only ever shadow their own `d`. Bounded: pruned
 * after 30 days from [recordedAt] and capped per sender (see
 * `TutorialsRepository`). Never exported, never shown.
 */
@Entity(
    tableName = "tutorial_link_tombstones",
    primaryKeys = ["ownerPubkey", "fromPubkey", "id"],
)
data class TutorialLinkTombstoneEntity(
    val id: String,
    val ownerPubkey: String,
    val fromPubkey: String,
    /** Seconds: the withdrawal rumor's time, held to the clock like a share's. */
    val withdrawnAt: Long,
    /** Seconds: when this phone recorded it, which is what the pruning goes by. */
    val recordedAt: Long,
)

/**
 * A tutorial video: one the rider uploaded, or one a friend shared (§29a,
 * §35 session 14). One row is one tutorial, which is one variant: a sport, a
 * trick, an optional context and the modifiers ([modifierIds] sorted and
 * comma-joined, like [TutorialLinkEntity]'s).
 *
 * Own uploads have [fromPubkey] `''`, a [filePath] under `filesDir/tutorials/`
 * and, once shared, the blob fields; they are the only rows in the backup. A
 * received row has the sender's pubkey, an [id] that is the sender's `d` tag,
 * and no [filePath]: nothing is downloaded until the rider taps it, and the
 * decrypted copy lives in the cache, named by the tutorial's address. The key
 * is (owner, from, id), so a sender can only ever replace what they themselves
 * sent. [contentKey] is the `ClipKey` JSON the video opens with.
 */
@Entity(
    tableName = "tutorial_videos",
    primaryKeys = ["ownerPubkey", "fromPubkey", "id"],
    indices = [Index("ownerPubkey", "sport", "trickId")],
)
data class TutorialVideoEntity(
    /** A UUID chosen by the uploader: the wire `d` tag. */
    val id: String,
    val ownerPubkey: String,
    /** The friend who shared it, or `''` for the rider's own upload. */
    val fromPubkey: String = "",
    val title: String,
    val sport: String,
    val trickId: String,
    val contextId: String? = null,
    val modifierIds: String = "",
    /** Own uploads only: the trimmed video, under `filesDir/tutorials/`. */
    val filePath: String? = null,
    val durationMs: Long,
    val width: Int? = null,
    val height: Int? = null,
    /** The encrypted blob on Blossom: its sha256, its url, and the `ClipKey` JSON that opens it. */
    val blobHash: String? = null,
    val blobUrl: String? = null,
    val contentKey: String? = null,
    /**
     * Own uploads: the Blossom server the blob was uploaded to, which is where
     * it is asked about and deleted. Not the url's host: a server may answer
     * with a url on a CDN host of its own.
     */
    val blobServer: String? = null,
    /** Own uploads: shared with Kin and Kith. Always false for a received row. */
    val shared: Boolean = false,
    /** The uploader's own "Not for under-18s". */
    val notForU18: Boolean = false,
    /** Seconds. */
    val createdAt: Long,
    /**
     * Seconds: the last edit, which is the time the share carries. A received
     * row holds the rumor's time (never later than when it arrived), so a
     * re-share updates it and an older copy does not.
     */
    val updatedAt: Long,
    /** Received rows: when this rider said it worked for them (seconds); null is not marked. */
    val workedAt: Long? = null,
)

/**
 * That a friend withdrew a tutorial video, kept so an older share of it that
 * turns up afterwards is not taken for news (§35 session 14). The same shape
 * and limits as [TutorialLinkTombstoneEntity]: 30 days, 200 per sender. Never
 * exported, never shown.
 */
@Entity(
    tableName = "tutorial_video_tombstones",
    primaryKeys = ["ownerPubkey", "fromPubkey", "id"],
)
data class TutorialVideoTombstoneEntity(
    val id: String,
    val ownerPubkey: String,
    val fromPubkey: String,
    /** Seconds: the withdrawal rumor's time, held to the clock like a share's. */
    val withdrawnAt: Long,
    /** Seconds: when this phone recorded it, which is what the pruning goes by. */
    val recordedAt: Long,
)

/**
 * A friend's "it worked for me" on one of the rider's own tutorials (kind
 * 30597, §29b). Other riders' statements, held by the author's phone only, so
 * never exported. One per rider per tutorial; [at] is the mark's rumor time,
 * and the newer one wins, a mark or a taking back alike.
 *
 * A taking back is kept as a row with [withdrawn] set rather than deleted:
 * wraps come back in any order, and an un-mark opened before the mark it
 * takes back would otherwise leave nothing for that older mark to lose to.
 * Only rows with [withdrawn] unset are shown.
 */
@Entity(
    tableName = "tutorial_marks",
    primaryKeys = ["ownerPubkey", "tutorialId", "fromPubkey"],
)
data class TutorialMarkEntity(
    val ownerPubkey: String,
    /** The rider's own tutorial's `d`. */
    val tutorialId: String,
    /** The friend who marked it. */
    val fromPubkey: String,
    /** Seconds. */
    val at: Long,
    /** The friend took it back at [at]: remembered, never shown. */
    val withdrawn: Boolean = false,
)

/**
 * A photo of a spot, on Blossom in the clear: a park is a public place and
 * nothing about a picture of it needs a key (§12).
 */
@Entity(tableName = "spot_photos", primaryKeys = ["spotId", "url"], indices = [Index("spotId")])
data class SpotPhotoEntity(
    val spotId: String,
    val url: String,
    val sha256: String?,
    val authorPubkey: String?,
    val addedAt: Long,
)

/**
 * An answer to a flag (decisions-v0.2 §12).
 *
 * Keyed on the event id where there is one and on a local UUID before it has
 * been published, exactly like the flag it answers, so the copy that comes
 * back off the relay lands on the row that is already on the screen.
 */
@Entity(tableName = "spot_flag_replies", indices = [Index("spotId"), Index("flagEventId")])
data class SpotFlagReplyEntity(
    @PrimaryKey val id: String,
    val spotId: String,
    /** The flag's event id: a reply to an unpublished flag has nothing to point at. */
    val flagEventId: String,
    val authorPubkey: String,
    val note: String,
    /** Seconds since the epoch. */
    val createdAt: Long,
    val eventId: String? = null,
)

/**
 * Who has proved they own a spot (decisions-v0.2 §12).
 *
 * One row per spot per pubkey, because two people can both claim a spot and
 * the app has verified each of them separately -- a shop and its landlord, a
 * council and the trust that runs the park. [SpotMerge] takes the newest of
 * them, the way it does inside every other tier.
 *
 * [verifiedAt] is when *this device* checked, not when the claim was
 * published: the claim is a statement, and the verification is this app's own
 * finding about it.
 */
@Entity(tableName = "spot_owners", primaryKeys = ["spotId", "pubkey"], indices = [Index("spotId")])
data class SpotOwnerEntity(
    val spotId: String,
    val pubkey: String,
    /** `domain` or `verifier`: how it was proved (§12). */
    val method: String,
    /** The domain checked, for a `domain` claim, so the screen can name it. */
    val domain: String? = null,
    /** Milliseconds, as this device verified it. */
    val verifiedAt: Long,
    /**
     * The `created_at` of the claim that put them here, in seconds.
     *
     * Unlike [verifiedAt] this is the *author's* clock, and it is here for
     * exactly one thing: an ownership revocation is a replaceable event, and a
     * relay replaying an old one must not unseat an owner who re-verified
     * since. An owner who gave a park up in January and took it back in March
     * lost it again the next time any relay re-delivered the January event --
     * a subscription re-open or a pull-to-refresh would do it -- and with it
     * their record's place in the merge, the trust their venue lends coach
     * attestations, and their §18i cancellations.
     *
     * Zero on every row written before this column existed, which reads as
     * "we do not know when they claimed it" and lets any revocation through,
     * exactly as the code did then.
     */
    val claimedAt: Long = 0,
)

/**
 * One NIP-52 calendar event: a jam, a comp, a lesson (decisions-v0.2 §13).
 *
 * Keyed on the addressable coordinate `31922:<pubkey>:<d>`, because that is
 * exactly what "one event per author per id" means on the wire: a host who
 * corrects the start time republishes and this row is replaced, and two hosts
 * announcing the same jam are two events, which is the truth.
 *
 * [startsAt] is a **sort key**, not an instant. A date-based event has no
 * instant -- "Saturday the 12th" is Saturday the 12th wherever the reader is --
 * so its key is midnight UTC on that date. Which day it is *listed* under, and
 * whether it has passed, are `EventTimes`' answers in the reader's own zone;
 * this column exists so SQLite can put the list in order.
 *
 * The event JSON is kept whole for the same reason a spot record's is: a later
 * version of the app must be able to re-read what this one did not understand.
 */
@Entity(
    tableName = "events",
    indices = [Index("startsAt"), Index("spotId"), Index("geohash"), Index("authorPubkey")],
)
data class EventEntity(
    @PrimaryKey val address: String,
    val eventId: String?,
    val eventJson: String,
    val authorPubkey: String,
    /** The `d` tag. */
    val identifier: String,
    /** 31922 (date-based) or 31923 (time-based). */
    val kind: Int,
    val title: String,
    val summary: String? = null,
    val description: String = "",
    val image: String? = null,
    val location: String? = null,
    /** The `start` tag verbatim: `YYYY-MM-DD`, or unix seconds as text. */
    val startText: String,
    val endText: String? = null,
    val startTzid: String? = null,
    val endTzid: String? = null,
    /** Unix seconds. A sort key -- see the class comment. */
    val startsAt: Long,
    val endsAt: Long? = null,
    val type: String? = null,
    /** Comma-joined sport ids. */
    val sports: String = "",
    val spotId: String? = null,
    val spotAddress: String? = null,
    val geohash: String? = null,
    /**
     * The `r` tags, newline-joined.
     *
     * Newlines rather than the commas every other list column uses, because a
     * URL may contain a comma and may not contain a newline.
     */
    val urls: String = "",
    /** The prices, as JSON, exactly as a spot's are. */
    val prices: String? = null,
    /** Comma-joined `audience` values (§18a), in the order they arrived. */
    val audiences: String = "",
    /** The public page an aggregated listing was read off (§18a). */
    val source: String? = null,
    /** The recurring session this is one occurrence of (§18a). */
    val series: String? = null,
    /** §22's `topic`: what a workshop is about, or null when nobody said. */
    val topic: String? = null,
    /** §22's `funded_by`: who paid for it. Not a topic; it goes on the price line. */
    val fundedBy: String? = null,
    /**
     * §21b's `weather` = `dependent`: outdoors, and may be called off at short
     * notice.
     *
     * A column rather than a read of `eventJson`, because the card shows it
     * for a screenful of events at a time and the JSON is only parsed for the
     * one on screen.
     */
    val weatherDependent: Boolean = false,
    /**
     * The `status` tag: `cancelled`, or null (§18i.2).
     *
     * On the event rather than in `event_cancellations` because only the
     * author can write it -- an addressable event is replaced by its own
     * author and by nobody else, which is what makes this one trustworthy with
     * no derivation at all. A verified owner's word about *somebody else's*
     * listing is the other table.
     */
    val status: String? = null,
    /** The `reason` tag that came with [status]. */
    val cancelReason: String? = null,
    /** Seconds since the epoch, as the event was published. */
    val createdAt: Long,
    val receivedAt: Long,
    /** Queued but not on a relay yet. */
    val pending: Boolean = false,
)

/**
 * An answer to an event: NIP-52 kind 31925 (decisions-v0.2 §13).
 *
 * One row per rider per event, keyed on the pair, because that is what the
 * addressable `d` tag gives on the wire -- a rider who accepts and later
 * declines replaces their answer rather than adding a second one, which is
 * what a head count needs.
 */
@Entity(tableName = "rsvps", primaryKeys = ["eventAddress", "authorPubkey"], indices = [Index("eventAddress")])
data class RsvpEntity(
    val eventAddress: String,
    val authorPubkey: String,
    /** The `d` tag, which is the event's coordinate unless another client chose otherwise. */
    val identifier: String,
    /** accepted | declined | tentative. */
    val status: String,
    val note: String = "",
    /** Seconds since the epoch. */
    val createdAt: Long,
    val eventId: String? = null,
    val pending: Boolean = false,
)

/**
 * What this device knows about one pubkey's support of the project
 * (decisions-v0.2 §13, §13a).
 *
 * A cache of a computation, not a source of truth: the truth is the zap
 * receipts and the project's attestations on the relays, and
 * [dev.forgesworn.skative.protocol.Supporters] is what turns them into this.
 * The row exists so a badge renders on a list of forty shops without
 * re-verifying forty signatures on every recomposition.
 *
 * [receiptIds] is the one field that has to be a list rather than a count: the
 * same receipt arrives from every relay it was published to, and a cumulative
 * total that could not tell a re-delivery from a second payment would be
 * fiction. It is comma-joined like every other list column here.
 */
@Entity(tableName = "supporters")
data class SupporterEntity(
    @PrimaryKey val pubkey: String,
    /** Comma-joined ids of the kind 9735s already counted. */
    val receiptIds: String = "",
    /** What those receipts add up to, in whole sats. */
    val receiptSats: Long = 0,
    /** The project key has published a live attestation for this pubkey. */
    val attested: Boolean = false,
    /** It has published one and revoked it, or let it expire. */
    val revoked: Boolean = false,
    /** The `amount` on that attestation: the project's own record of the total. */
    val attestedSats: Long? = null,
    /** Seconds since the epoch, as that attestation was created. */
    val attestationAt: Long? = null,
    /** Seconds since the epoch: the newest receipt this device holds. */
    val lastSupportedAt: Long? = null,
    val updatedAt: Long = 0,
)

@Entity(
    tableName = "claims",
    indices = [Index("sport"), Index("variantKey"), Index("clipId"), Index("sessionId")],
)
data class ClaimEntity(
    @PrimaryKey val id: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    /** Canonical (deduplicated, sorted) modifier ids joined with commas. */
    val modifierIds: String,
    /** `sport|trick|context|mods` — denormalised so "claims of this variant" is one indexed query. */
    val variantKey: String,
    val label: String,
    val clipId: String,
    val sessionId: String,
    val performedAt: Long,
    val claimedAt: Long,
    val publishedAt: Long?,
    val visibility: String,
    val spotId: String?,
    val filmedByPubkey: String?,
    val caption: String?,
    val outcome: String,
    /**
     * [dev.forgesworn.skative.core.Claim.performedDate]: the local date the
     * trick was performed, fixed when the row was first written. Null on a
     * row restored from an older backup, which falls back to the phone's zone.
     */
    val performedDate: String? = null,
    /** The signed kind 30580 as published, kept verbatim for re-verification and export. */
    val nostrEventJson: String? = null,
    val nostrEventId: String? = null,
    /** sha256 of the blob that was uploaded -- the *encrypted* one for a Friends claim. */
    val blobSha256: String? = null,
    val blobUrl: String? = null,
    val stickerUrl: String? = null,
    /**
     * The AES key a Friends clip's blob was encrypted with, kept so a
     * re-publish can reuse the blob rather than mint a new one.
     *
     * Friends' keys already live in Room -- they are in `remote_claims` for
     * every clip a friend has shared -- so this is the same class of secret in
     * the same place, not a new exposure.
     */
    val contentKeyHex: String? = null,
    /** The clip file's sha256 at the moment it was uploaded, so a re-trim is detectable. */
    val publishedClipSha256: String? = null,
    /**
     * The rider's per-claim opt-in to publish the exact spot on a *Public*
     * claim. A Friends claim carries the spot regardless of this column --
     * the tier itself is the opt-in there.
     */
    val showSpotPublicly: Boolean = false,
    /** The sharer's own "Not for under-18s" (report abuse v1a): `content-warning` = `u18` on the wire. */
    val notForU18: Boolean = false,
    @androidx.room.ColumnInfo(defaultValue = "0")
    val postToNostrFeed: Boolean = false,
    /**
     * Comma-joined brand ids the rider tagged on the tag step (§17).
     *
     * "Whose board is in this clip", which is the rider's own word and needs
     * nobody's corroboration -- and is deliberately a different statement from
     * "rides for", which is [SponsorshipEntity] and needs a brand's. The two
     * are drawn differently on the clip screen for that reason.
     */
    val brandIds: String = "",
    /**
     * The id of the NIP-71 video event published alongside a Public claim
     * (decisions-v0.2 §14).
     *
     * A Public claim goes out twice -- the structured 30580 for Skative, and a
     * kind 21 or 22 so every other video client shows the clip. Two events
     * mean two things to withdraw, and a rider who unpublishes must not be
     * left with the copy the rest of Nostr can actually see.
     */
    val videoEventId: String? = null,
    /** Accepted opt-in kind 1 note; carried until its deletion is accepted. */
    val noteEventId: String? = null,
    /**
     * Which video kind that was: 21 or 22, decided per clip by
     * [dev.forgesworn.skative.protocol.Nip71Video.fromClaim].
     *
     * Stored rather than recomputed because the deletion request names it in a
     * `k` tag, and a `k` guessed from a clip that has since been re-trimmed
     * would name the wrong kind.
     */
    val videoKind: Int? = null,
    /**
     * The Blossom servers [blobUrl] and [stickerUrl] were uploaded to (review
     * 0.5.2, M8): where a withdrawal's delete goes, whatever host the server
     * answered the url with. Null on rows written before, which fall back to
     * the url's host.
     */
    val blobServer: String? = null,
    val stickerServer: String? = null,
    /**
     * The signed NIP-71 video and opt-in kind 1 note, kept from the moment
     * they are signed until a relay acknowledges them (review 0.5.2, M7): a
     * retry after a lost OK sends the same event again rather than signing a
     * second one. Only ever the event [videoEventId] / [noteEventId] names.
     */
    val videoEventJson: String? = null,
    val noteEventJson: String? = null,
    /**
     * Comma-joined pubkeys this claim's Friends share was sent to (review
     * 0.5.2, M9), recorded before the wraps go out. A withdrawal goes to all
     * of them -- whoever has since left Kin already holds the clip -- and
     * needs no fresh contact list. Null on rows shared before, which fall
     * back to the Kin of the day.
     */
    val sharedWith: String? = null,
    /**
     * The train this claim was cut from (decisions-v0.2 §15), or null.
     *
     * Nullable rather than a foreign key: deleting a train must not take the
     * rider's claims with it. A train is the filmer's record of an afternoon;
     * the claims are what they landed, and those outlive it.
     */
    val trainId: String? = null,
    /** The clip offer this claim was made by accepting, for a rider's side of a train. */
    val offerId: String? = null,
    /**
     * The line this claim is one trick of (decisions-v0.2 §25o), or null.
     *
     * Nullable rather than a foreign key, like [trainId]: deleting a line
     * must not take the rider's claims with it unless they ask it to.
     */
    val lineId: String? = null,
)

/**
 * One train: a source video several riders appear in (decisions-v0.2 §15).
 *
 * The sport, spot and context sit here rather than on each segment because a
 * train is one run at one obstacle -- the filmer is asked for them once.
 */
@Entity(tableName = "trains", indices = [Index("sourceVideoId"), Index("createdAt"), Index("sessionId")])
data class TrainEntity(
    @PrimaryKey val id: String,
    val sourceVideoId: String,
    val sport: String,
    val spotId: String?,
    val contextId: String,
    val sessionId: String,
    val createdAt: Long,
    /** The whole-train clip, `min(start)..max(end)`, written at save time. */
    val clipId: String? = null,
    /** The tier the whole train was shared at, if it was (§15's "Publish train"). */
    val visibility: String = "PRIVATE",
    val publishedAt: Long? = null,
    /** The NIP-71 video a Public train went out as, and its kind: 21 or 22. */
    val videoEventId: String? = null,
    val videoKind: Int? = null,
    /** Comma-joined brand ids tagged on the whole run (§17). */
    val brandIds: String = "",
    /**
     * The blob a published train already went out as, and the key that opens
     * it.
     *
     * The same reuse [ClaimEntity] gets, for the same reason: re-publishing a
     * train whose clip has not changed must reuse the blob rather than
     * uploading a second encrypted copy of a run several people are in, with a
     * fresh nonce, over the same signal that just failed.
     * [publishedClipSha256] is what makes "has not changed" a question this
     * device can answer.
     */
    val blobUrl: String? = null,
    val blobHash: String? = null,
    val contentKeyHex: String? = null,
    val stickerUrl: String? = null,
    val stickerHash: String? = null,
    val publishedClipSha256: String? = null,
    /** The filmer's quarter turn, so a retry before any cut keeps it; null on rows from before. */
    val rotation: Int? = null,
    /** The Blossom servers [blobUrl] and [stickerUrl] went to; [ClaimEntity.blobServer]'s reason. */
    val blobServer: String? = null,
    val stickerServer: String? = null,
    /** The signed Public video, kept until a relay acknowledges it; [ClaimEntity.videoEventJson]'s reason. */
    val videoEventJson: String? = null,
    /** Who the Friends share went to; [ClaimEntity.sharedWith]'s reason. */
    val sharedWith: String? = null,
)

/**
 * One rider's part of a train.
 *
 * [riderPubkey] is null for the filmer themselves rather than their own
 * pubkey, so a segment stays theirs across a change of signer. The state is
 * stored as a string like every other enum here, so the schema stays legible
 * in a sqlite browser and in the export.
 */
@Entity(
    tableName = "train_segments",
    indices = [Index("trainId"), Index("offerId"), Index("claimId"), Index("startMs")],
    foreignKeys = [
        ForeignKey(
            entity = TrainEntity::class,
            parentColumns = ["id"],
            childColumns = ["trainId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class TrainSegmentEntity(
    @PrimaryKey val id: String,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    val riderPubkey: String?,
    val trickId: String,
    val contextId: String,
    /** Canonical (deduplicated, sorted) modifier ids joined with commas. */
    val modifierIds: String,
    val outcome: String,
    /** [dev.forgesworn.skative.core.TrainSegmentState]. */
    val state: String,
    val claimId: String? = null,
    val offerId: String? = null,
    /** The claim content hash the offer predicted, recorded when it went out. */
    val offerContentHash: String? = null,
    /** The hash the rider's acceptance reported, once one has come back. */
    val acceptedContentHash: String? = null,
    /** The offer's uploaded blob and the key that opens it, so a retry reuses them. */
    val offerBlobUrl: String? = null,
    val offerBlobHash: String? = null,
    val offerStickerUrl: String? = null,
    val offerStickerHash: String? = null,
    val offerContentKeyHex: String? = null,
    /** The clip file's sha256 when that upload happened, so a re-trim is detectable. */
    val offerClipSha256: String? = null,
    val clipId: String? = null,
    /** The `30580:<rider>:<d>` the rider's acceptance named, once they accepted. */
    val claimAddress: String? = null,
    /** Why the last save attempt failed, so the train view can offer a Retry. */
    val lastError: String? = null,
)

/**
 * One line: the same rider doing several tricks in a single take (decisions-v0.2
 * §25o, §35 session 12). Each trick is its own claim; this row and its segments
 * are the rider's record of which tricks came out of the one take.
 *
 * Like a train it has no foreign key on the source video: the source row is
 * shared and is tidied by the claims' own deletes.
 */
@Entity(tableName = "lines", indices = [Index("sourceVideoId"), Index("createdAt"), Index("sessionId")])
data class LineEntity(
    @PrimaryKey val id: String,
    val sport: String,
    val sourceVideoId: String,
    val spotId: String?,
    val sessionId: String,
    val createdAt: Long,
    /** The filmer's quarter turn, so a retry before any cut keeps it; null on rows from before. */
    val rotation: Int? = null,
)

/**
 * One trick of a line. [idx] is its place in the line; the column is not called
 * `index` because that is an SQL keyword.
 */
@Entity(
    tableName = "line_segments",
    indices = [Index("lineId"), Index("claimId")],
    foreignKeys = [
        ForeignKey(
            entity = LineEntity::class,
            parentColumns = ["id"],
            childColumns = ["lineId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class LineSegmentEntity(
    @PrimaryKey val id: String,
    val lineId: String,
    val idx: Int,
    val startMs: Long,
    val endMs: Long,
    val trickId: String,
    val contextId: String,
    /** Canonical (deduplicated, sorted) modifier ids joined with commas. */
    val modifierIds: String,
    val outcome: String,
    val claimId: String? = null,
    val clipId: String? = null,
    /** Why the last save attempt failed, so the line screen can offer a Retry. */
    val lastError: String? = null,
)

/**
 * A clip offer somebody has sent this rider: kind 30583, as it arrived
 * (decisions-v0.2 §15).
 *
 * Its own table rather than a row in `remote_claims`, because an offer is not
 * a claim: nobody has claimed anything until the rider accepts. Until then it
 * is the filmer's account of what they filmed, and it must not appear in a
 * feed, a bag or a progression count.
 *
 * [contentKeyHex] is the same class of secret `remote_claims.contentKeyHex`
 * already holds, in the same place. It is dropped on Decline: a rider who said
 * no should not be holding the key to a clip of themselves.
 */
@Entity(tableName = "clip_offers", indices = [Index("filmerPubkey"), Index("createdAt"), Index("state")])
data class ClipOfferEntity(
    /** The offer's `d` tag, chosen by the filmer. */
    @PrimaryKey val id: String,
    val filmerPubkey: String,
    val sport: String,
    val trickId: String,
    val contextId: String?,
    /** Comma-joined modifier ids. */
    val modifierIds: String,
    val label: String?,
    /** `YYYY-MM-DD`, never a time (§4). */
    val performed: String?,
    val spotId: String?,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    /** sha256 of the *encrypted* blob, which is how Blossom addresses it. */
    val blobHash: String,
    val blobUrl: String?,
    /** The encrypted sticker frame's url. */
    val imageUrl: String?,
    /**
     * sha256 of the encrypted sticker blob, when the filmer's build sent one
     * (`imagex`). Null for every offer made before it existed.
     */
    val imageHash: String? = null,
    val contentKeyHex: String?,
    val chunkSize: Int?,
    val caption: String,
    /**
     * How the filmer tagged the segment: `landed`, `bail` or `fail` (§20a).
     *
     * The wire's own word rather than :core's enum name, as everywhere else a
     * remote outcome is cached, so an offer from a build that knows an outcome
     * this one does not reads as landed rather than crashing the inbox.
     * `landed` for every offer that arrived before the tag existed, which is
     * what a claim has always meant by saying nothing.
     */
    val outcome: String = "landed",
    /** [dev.forgesworn.skative.social.ClipOfferState]. */
    val state: String,
    /** The rumor's own `created_at`, in seconds: NIP-59 backdates the wrap, never the rumor. */
    val createdAt: Long,
    val receivedAt: Long,
    /** The claim the rider made by accepting, once they have. */
    val claimId: String? = null,
    /** A cached, decrypted copy of the sticker, so the inbox shows a face. */
    val stickerPath: String? = null,
    /**
     * The offer's `chapter` tags (§42), as `TrainChapters.encode` writes them.
     *
     * Non-null means the blob is the whole train and [startMs]..[endMs] is the
     * rider's part of it, in the blob's own time. Null is a pre-§42 offer
     * whose blob is the segment alone.
     */
    val chapters: String? = null,
)


/**
 * One event in the Everyone feed (decisions-v0.2 §14): a NIP-71 video, or a
 * Skative claim from a stranger.
 *
 * A table of its own rather than more rows in `remote_claims`, and the
 * distinction is the whole of §14's caution: `remote_claims` holds things the
 * rider has a relationship with -- their friends' claims, and clips shared
 * with them -- while this holds whatever the open relays happened to send. It
 * is a cache, dropped and refilled freely, and nothing in the Bag, the
 * Timeline or the progression rules ever reads it.
 */
@Entity(
    tableName = "public_feed",
    indices = [Index("createdAt"), Index("authorPubkey"), Index("outcome")],
)
data class PublicFeedEntity(
    /** The event id: 64 hex, and the only thing every feed event certainly has. */
    @PrimaryKey val id: String,
    val kind: Int,
    val authorPubkey: String,
    /** Seconds since the epoch, as the author stamped it. The feed's sort key. */
    val createdAt: Long,
    val title: String,
    /** The `imeta` url this client would play, or a claim's first url. */
    val videoUrl: String?,
    /** A poster frame: `imeta image`, or a claim's sticker. */
    val imageUrl: String?,
    /** `<width>x<height>`, verbatim from `imeta dim`, when the author gave one. */
    val dim: String?,
    /** Seconds, fractional per NIP-71. */
    val durationSeconds: Double?,
    /** Comma-joined sport ids this event was tagged with, in Skative's vocabulary. */
    val sports: String = "",
    /**
     * How the clip went, as the wire's word for it: `landed`, `bail` or
     * `fail` (§20a).
     *
     * A string rather than the boolean this was, because there are three
     * outcomes now and a boolean can only carry two -- and the wire's
     * vocabulary rather than an ordinal, so a row read back on a build that
     * has never heard of some later outcome falls back to landed instead of
     * pointing at whatever is third in the enum.
     */
    val outcome: String = "landed",
    /** The `a` tag back to a Skative claim, when the event carries one. */
    val claimAddress: String? = null,
    /** Comma-joined brand ids the event's `brand` tags named (§17). */
    val brandIds: String = "",
    /** When this device saw it, so a cache sweep has something to work from. */
    val receivedAt: Long = 0,
    /** The author's own `content-warning` = `u18`: tier B for dependants (report abuse v1a). */
    val contentWarningU18: Boolean = false,
    /** Ordered part chapters, only from a NIP-71 naming its author's own part. */
    val partChapters: String? = null,
) {
    /**
     * Whether to give the player a portrait box.
     *
     * Read off [dim] rather than guessed from [kind]: kind 22 is a claim about
     * a short vertical video, but plenty of clients emit it for anything short,
     * and a landscape clip in a 9:16 box is a letterbox with two black bars.
     * No `dim` means no assertion, so the default is the safe landscape one.
     */
    fun isPortrait(): Boolean {
        val parts = dim?.split('x') ?: return false
        if (parts.size != 2) return false
        val width = parts[0].toIntOrNull() ?: return false
        val height = parts[1].toIntOrNull() ?: return false
        return height > width
    }
}

/**
 * A cached kind 0, so a feed row can show a name instead of an npub.
 *
 * Deliberately thin: a name, a picture and a NIP-05, and nothing else off a
 * stranger's profile. [fetchedAt] drives the 24-hour re-fetch; a row whose
 * kind 0 could not be parsed is still written, with empty fields, so the feed
 * does not ask forty relays for it again on every scroll.
 */
@Entity(tableName = "profiles")
data class ProfileEntity(
    @PrimaryKey val pubkey: String,
    val displayName: String? = null,
    val pictureUrl: String? = null,
    val nip05: String? = null,
    /** The kind 0's own `created_at`, so an older copy cannot overwrite a newer one. */
    val createdAt: Long = 0,
    /** Milliseconds: when this device last asked. The TTL is measured from here. */
    val fetchedAt: Long = 0,
)

/**
 * A "working on it" marker for a base trick, independent of any clip
 * (decisions-v0.2 §3 attempting state). [Claim] requires a clip, which a bare
 * goal does not have yet, so this is its own small table rather than a claim
 * with a synthetic outcome.
 */
@Entity(tableName = "trick_goals", indices = [Index("sport"), Index("trickId")])
data class TrickGoalEntity(
    @PrimaryKey val id: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val createdAt: Long,
)

// ---- Phase 3: identity, friends and the social tables -----------------------

/**
 * Someone whose claims this rider wants to see, and who may vouch for theirs.
 *
 * [sharedSecret] is the Signet connections secret derived from the in-person
 * QR (decisions-v0.2 §5). It is not used for the Friends tier -- that is
 * NIP-44 to the friend's pubkey -- but it is what proves the two of you met
 * in person, and it is what a future Signet contacts mirror will key on.
 */
@Entity(tableName = "friends", indices = [Index("addedAt")])
data class FriendEntity(
    @PrimaryKey val pubkey: String,
    val name: String?,
    val nip05: String?,
    val addedAt: Long,
    /** `QR` or `NIP05`: how this friend got here, which is how much they are trusted. */
    val source: String,
    val sharedSecret: String?,
    /**
     * When the rider removed them, or null while they are a friend.
     *
     * A tombstone rather than a delete, because the row is not only the
     * friendship: it is the shared secret from the in-person scan, and the
     * `remote_claims` rows keyed on their pubkey hold the content keys for
     * every Friends clip they ever sent. Deleting all that meant re-adding
     * someone -- a mis-tap, a falling-out mended a week later -- left their
     * clips permanently undecryptable, because the keys only ever arrive once.
     */
    val removedAt: Long? = null,
    /**
     * The rider's own label for this friend (§35 session 3, schema 34).
     *
     * Never carried over the wire: [name] is what the friend said about
     * themselves (QR or NIP-05) and is what a re-scan or re-lookup updates;
     * this column is written only by [dev.forgesworn.skative.social.FriendsRepository.rename]
     * and read only for display.
     */
    val localName: String? = null,
)

/**
 * A claim published by someone else: a public kind 30580, or the rumor from a
 * gift wrap addressed to us.
 *
 * The raw event JSON is kept alongside the parsed columns so that a claim can
 * be re-verified, re-parsed by a later version, and exported verbatim.
 * [contentKeyHex] is present only for a Friends claim, and is what decrypts
 * the blob at [clipUrl].
 */
@Entity(
    tableName = "remote_claims",
    indices = [Index("authorPubkey"), Index("address"), Index("createdAt"), Index("geohash"), Index("spotId")],
)
data class RemoteClaimEntity(
    /** The addressable coordinate: one row per author per claim id. */
    @PrimaryKey val address: String,
    val authorPubkey: String,
    val claimId: String,
    val eventId: String?,
    val eventJson: String,
    val sport: String,
    val trickId: String,
    val contextId: String?,
    val modifierIds: String,
    val label: String?,
    val performed: String?,
    val caption: String,
    val visibility: String,
    val clipHash: String?,
    val clipUrl: String?,
    val imageUrl: String?,
    val contentHash: String,
    val contentKeyHex: String?,
    val chunkSize: Int?,
    /**
     * The claim's `g` tag: precision 5, about 5 km, per decisions-v0.2 §4.
     *
     * Denormalised out of [eventJson] so the spot screen can ask "whose clips
     * landed near here" as one indexed query. It is not a spot id and cannot
     * become one -- a claim deliberately does not name the spot it was at,
     * because a spot id would pin the rider far more precisely than the cap
     * §4 sets.
     */
    val geohash: String? = null,
    /**
     * The claim's `spot` tag, when it carried one.
     *
     * Only a Friends claim, or a Public claim its author opted in on, ever has
     * this -- see [dev.forgesworn.skative.social.ClaimMapping]. Kept alongside
     * [geohash] rather than instead of it: the spot screen prefers a match on
     * this and falls back to the geohash prefix when it is null.
     */
    val spotId: String? = null,
    /**
     * How the claim says the clip went: `landed`, `bail` or `fail` (§14, §20a).
     *
     * Carried on the row rather than derived from the stored event JSON so the
     * Friends feed's Fails & Bails chip is one query rather than a parse of
     * every claim on the device. A string, because a boolean cannot carry
     * three outcomes, and the wire's own word so an unrecognised one reads as
     * landed rather than as whatever is third in an enum.
     */
    val outcome: String = "landed",
    /**
     * The brand ids the claim's `brand` tags named, comma-joined (§17).
     *
     * Denormalised out of [eventJson] for the same reason [outcome] is: a brand
     * page asking "which of my friends' clips are tagged with me" is one
     * indexed scan rather than a parse of every claim on the device.
     */
    val brandIds: String = "",
    /**
     * The claim's `filmer` tag: whose camera it was (§3, §6).
     *
     * On the row rather than read back out of [eventJson] because it is asked
     * of every arriving claim, by the one person it can matter to -- the
     * vouch dialog offers "I filmed this" exactly when this is the rider's own
     * key, and a parse of the stored event per feed row to find that out would
     * be a parse per feed row.
     *
     * Nullable, and null for every claim that arrived before the tag existed:
     * a credit is the author's word and cannot be inferred afterwards.
     */
    val filmerPubkey: String? = null,
    /** The author's own "Not for under-18s" (`content-warning` = `u18`): tier B for dependants (report abuse v1a). */
    val contentWarningU18: Boolean = false,
    /**
     * The row came from a **signed public kind 30580**, not out of a gift wrap
     * (report abuse v1a, decision 3). Only such a claim may be reported with a
     * public kind 1984; anything else gets a private report to its author.
     * False is the safe default (a restored or older row reports privately).
     */
    val arrivedPublic: Boolean = false,
    val createdAt: Long,
    val receivedAt: Long,
)

/**
 * A friend's train, delivered at the Friends tier (decisions-v0.2 §15).
 *
 * Its own table rather than more rows in `remote_claims`, for the reason
 * [ClipOfferEntity] has one: a train is not a claim. It names no trick, it has
 * no addressable coordinate a vouch could bind to, and every query that reads
 * `remote_claims` -- a trick's page, a spot's friends' clips, a brand page, a
 * game move -- is asking about claims. A train in that table would be
 * answering questions it was never asked.
 *
 * What arrives is a NIP-71 video rumor inside a gift wrap, with the content key
 * as its content, exactly as a Friends claim's is. Nothing in it is
 * addressable, so the row is keyed by author and blob: a Friends publish that
 * is retried reuses the blob it already uploaded, and so lands on the same row.
 *
 * [contentKeyHex] is the same class of secret `remote_claims.contentKeyHex`
 * is, and like it arrives once.
 */
@Entity(tableName = "remote_trains", indices = [Index("authorPubkey"), Index("createdAt")])
data class RemoteTrainEntity(
    /** `<author>:<blob sha256>`, both lower-case hex. */
    @PrimaryKey val id: String,
    val authorPubkey: String,
    /** The rumor's `title`: who rode and what they did, in the filmer's words. */
    val title: String,
    /** Skative's own sport ids, comma-joined, read back off the `t` tags. */
    val sports: String,
    val clipUrl: String,
    /** The ciphertext's sha256: the `x` both the `imeta` and the key material name. */
    val clipHash: String,
    /** The sticker, encrypted with the same key as the clip. */
    val imageUrl: String?,
    val contentKeyHex: String,
    val chunkSize: Int?,
    val durationSeconds: Double?,
    val brandIds: String = "",
    /** The rumor as it arrived, with the seal's author as its pubkey. */
    val eventJson: String,
    val createdAt: Long,
    val receivedAt: Long,
    /** The rumor's `chapter` tags (§42), as `TrainChapters.encode` writes them; null for none. */
    val chapters: String? = null,
)

/**
 * A vouch, whoever it is for: ours to show under a claim, or one we issued.
 *
 * Staleness is not stored. It is [claimContentHash] against the claim's hash
 * *now*, computed at read time, because the claim can be edited after the
 * vouch row is written and a stored flag would quietly go wrong.
 */
@Entity(tableName = "vouches", indices = [Index("claimAddress"), Index("voucherPubkey")])
data class VouchEntity(
    @PrimaryKey val id: String,
    val claimAddress: String,
    val voucherPubkey: String,
    val claimantPubkey: String,
    val claimContentHash: String,
    val method: String,
    val clean: Boolean,
    val comment: String,
    val createdAt: Long,
    val eventJson: String?,
    /**
     * NIP-VA's `role` tag, when the vouch carried one: `filmer` for the
     * automatic witness a train's filmer owes the rider (decisions-v0.2 §15).
     *
     * A display distinction only -- a filmer's vouch is an ordinary
     * witnessed-in-person one and counts for exactly as much as any other --
     * but "filmed this" is worth saying, and the tag is the only place it is
     * said.
     */
    val role: String? = null,
)

/**
 * One queued network job.
 *
 * Publishing is not a request/response the UI can wait on: a clip upload is
 * tens of megabytes on a phone that may be in a car park with no signal. The
 * queue is in the database rather than in memory so that a job survives the
 * process being killed mid-upload, which on Android is the normal case.
 */
@Entity(tableName = "outbox", indices = [Index("state"), Index("claimId")])
data class OutboxEntity(
    @PrimaryKey val id: String,
    /** [dev.forgesworn.skative.social.OutboxJobType]. */
    val type: String,
    /**
     * The local row this job is about, so the screen showing that row can show
     * the job's progress and its failures.
     *
     * A claim id for everything that publishes a claim, and a **train
     * segment's** id for [dev.forgesworn.skative.social.OutboxJobType.OFFER_CLIP]
     * (decisions-v0.2 §15): the train view needs "this segment's offer failed"
     * the same way the clip screen needs "this claim's upload failed", and the
     * two id spaces are both UUIDs this device minted, so they never collide.
     */
    val claimId: String?,
    /** Job-specific JSON: the visibility to publish at, the vouch to send. */
    val payload: String,
    /** [dev.forgesworn.skative.social.OutboxState]. */
    val state: String,
    val attempts: Int,
    val lastError: String?,
    /** 0..100, for the "Uploading 43%" line on the clip screen. */
    val progress: Int,
    val createdAt: Long,
    val updatedAt: Long,
    /**
     * The pubkey logged in when the job was queued, lowercase hex; it runs
     * only while that pubkey is logged in. Null only on a finished row from
     * before schema 39, which nothing runs.
     */
    val pubkey: String? = null,
    /** [dev.forgesworn.skative.social.OutboxJob.signerTimeouts]. */
    val signerTimeouts: Int = 0,
)

/**
 * Who was at a session. One in-person QR scan adds the friend, records them
 * here, and offers a witness vouch on the spot (decisions-v0.2 §5).
 */
@Entity(tableName = "session_attendees", primaryKeys = ["sessionId", "pubkey"], indices = [Index("pubkey")])
data class SessionAttendeeEntity(
    val sessionId: String,
    val pubkey: String,
    val addedAt: Long,
)

/**
 * One sponsorship this device is willing to put on a screen (decisions-v0.2
 * §17).
 *
 * A **cache of [dev.forgesworn.skative.protocol.SponsorshipResolver]'s
 * answer**, in the same sense the `supporters` table caches the badge: the
 * evidence is the kind 31000s and the brands' own well-known files, and this
 * is what they resolved to so a feed of forty author lines does not re-run the
 * rule forty times per scroll.
 *
 * A rider's own "I ride for X" never reaches this table. It is not an input to
 * the resolver at all -- §17's "a rider's own statement is never displayed as
 * sponsorship" is enforced there, and nothing here can quietly re-admit it.
 *
 * Keyed by rider *and* brand, because a rider rides for several brands and a
 * brand has a team.
 */
@Entity(
    tableName = "sponsorships",
    primaryKeys = ["riderPubkey", "brandId"],
    indices = [Index("brandId"), Index("riderPubkey")],
)
data class SponsorshipEntity(
    val riderPubkey: String,
    val brandId: String,
    /** flow | am | pro | team, or null when nobody said. */
    val level: String? = null,
    /** `YYYY-MM`. Only an attestation carries one; a well-known file has no field for it. */
    val since: String? = null,
    /** [dev.forgesworn.skative.protocol.SponsorshipProof]'s name: ATTESTATION or WELL_KNOWN. */
    val proof: String,
    /** The kind 31000's event id, for an attestation. Null for a well-known listing. */
    val proofEventId: String? = null,
    /** Milliseconds: when this device last resolved it. */
    val verifiedAt: Long = 0,
)

/**
 * One kind 31000 sponsorship attestation, as it arrived (decisions-v0.2 §17).
 *
 * The evidence, kept rather than only its conclusion.
 *
 * `sponsorships` caches what [dev.forgesworn.skative.protocol.SponsorshipResolver]
 * made of the evidence, and for one launch that was enough. Across launches it
 * was not: the resolved rows are durable and the attestations behind them were
 * a relay subscription that had to refill, so between a cold start and the
 * relays answering, a device displayed sponsorships whose proof it no longer
 * held -- and a sponsorship that had since expired, or that a brand had
 * revoked while the phone was off, went on being displayed until something
 * else happened to touch that rider. A badge that outlives its proof is
 * exactly the thing §17 exists to prevent.
 *
 * So the tags are stored verbatim and re-parsed on load rather than the parsed
 * fields being written out as columns: the load path then runs the same
 * validation the wire path does, and a build that tightens
 * [dev.forgesworn.skative.protocol.SponsorAttestation.parseTags] tightens what
 * is believed about rows already on disk.
 *
 * Keyed by [slot] -- issuer, brand, rider -- which is the addressable identity
 * NIP-VA replaces by, and the reason one brand owner can never revoke
 * another's word.
 */
@Entity(tableName = "sponsor_attestations", indices = [Index("riderPubkey")])
data class SponsorAttestationEntity(
    /** `<issuer>|<brand>|<rider>`, from `Sponsorships.slotOf`. */
    @PrimaryKey val slot: String,
    /** The event id, which becomes the row's `proofEventId`. */
    val eventId: String? = null,
    /** Who signed it: the event's own pubkey, never a tag. */
    val issuerPubkey: String,
    val riderPubkey: String,
    val brandId: String,
    /** The event's `created_at`, in seconds: what addressable replacement compares. */
    val createdAt: Long,
    /** The event's tags, as JSON, re-parsed on load. */
    val tagsJson: String,
    val content: String = "",
)

/**
 * One thing somebody has said about a coach (decisions-v0.2 §21d).
 *
 * Four kind 31000 types in one table, because everything that reads them reads
 * them together: a coach's listing shows where they coach, how many riders say
 * so and what the verifier has seen, all at once and all keyed by the same
 * pubkey.
 *
 * The row is stored **whether or not it will ever be displayed**. Whether it
 * counts is a fact about the signer against the ownership table and the pinned
 * verifier list at read time (`CoachTrust`), and those change: a park that
 * verifies tomorrow retro-vouches for what it attested last week. A store that
 * filtered on the way in would have thrown that away, and a stranger's
 * self-issued "qualification" costs one small row and is displayed by nothing.
 *
 * [slot] is `<issuer>|<type>|<coach>|<spot>`: kind 31000 is addressable, so
 * one issuer has one live word per type, coach and place, and a re-publish
 * replaces rather than accumulates.
 */
@Entity(
    tableName = "coach_attestations",
    indices = [Index("coachPubkey"), Index("spotId"), Index("createdAt")],
)
data class CoachAttestationEntity(
    @PrimaryKey val slot: String,
    /** The event id, when it came off a relay. */
    val eventId: String? = null,
    /** Who signed it: the event's own pubkey, never a tag. */
    val issuerPubkey: String,
    /** One of the four `dev.skative:` types of §21d. */
    val type: String,
    /** Who it is about. */
    val coachPubkey: String,
    /** Where, for the two types that name a place; empty for the two that do not. */
    val spotId: String = "",
    /** The event's `created_at`, in seconds: what addressable replacement compares. */
    val createdAt: Long,
    /** The event's tags, as JSON, re-parsed on load. */
    val tagsJson: String,
    val content: String = "",
)

/**
 * A brand's `/.well-known/skative.json`, as this device last fetched it (§17).
 *
 * §17 has this re-fetched **daily** by anything that displays it, which is the
 * whole difference between the two proofs: an attestation survives the brand's
 * website going down, and a well-known listing stops being true the day the
 * brand stops saying it. Cached rather than re-fetched per screen because
 * forty brand pages must not be forty HTTPS round trips, and stale-dated
 * rather than deleted because the fetch fails in a car park.
 */
@Entity(tableName = "brand_wellknown")
data class BrandWellKnownEntity(
    @PrimaryKey val brandId: String,
    /** Milliseconds: when the document was fetched, which is what the daily TTL measures from. */
    val fetchedAt: Long,
    /** The document verbatim, so a later build can read a field this one ignores. */
    val json: String,
)

/**
 * A rider asking a brand to say they ride for it: one kind 30586 rumor,
 * unwrapped (decisions-v0.2 §17).
 *
 * Only ever written for a brand *this rider is the verified owner of* -- a
 * gift wrap can be addressed to anybody, so the ownership check is what makes
 * the list mean anything, and it happens before the row is written rather
 * than when it is drawn.
 */
@Entity(tableName = "sponsor_requests", indices = [Index("brandId"), Index("createdAt")])
data class SponsorRequestEntity(
    /** The rumor's id under the sender's pubkey: stable, so a re-delivery is one request. */
    @PrimaryKey val id: String,
    val brandId: String,
    val riderPubkey: String,
    val note: String = "",
    /** The rumor's own `created_at` in seconds: NIP-59 backdates the wrap but never the rumor. */
    val createdAt: Long,
    /** PENDING | APPROVED | IGNORED. */
    val state: String = "PENDING",
    val receivedAt: Long = 0,
)

/**
 * A gift wrap that arrived while My Signet could not open it (decisions v0.2
 * §45).
 *
 * Nothing on the phone can open a wrap any more: every one is a round trip to
 * My Signet. One that arrives while Signet is quiet is kept here, exactly as
 * it came off the relay, and opened with the rest when Signet answers --
 * rather than dropped and left to whether a relay still has it among the
 * newest two hundred next time. Nothing is shown from a held wrap until it
 * has been opened like any other.
 */
@Entity(tableName = "held_gift_wraps", indices = [Index("recipientPubkey")])
data class HeldGiftWrapEntity(
    /** The wrap's event id: a relay delivering it twice holds it once. */
    @PrimaryKey val id: String,
    /** Who it is addressed to, lowercase hex: only that login opens it. */
    val recipientPubkey: String,
    /** The kind 1059 as it arrived. */
    val eventJson: String,
    /** When it was held, or last sent to the back of the line. Oldest opens first. */
    val heldAt: Long,
    /**
     * How many times My Signet has been asked to open it and not answered.
     * One Signet cannot open goes to the back every few, and is let go in
     * the end, rather than timing out first in every batch for ever.
     */
    val decryptTimeouts: Int = 0,
)

/**
 * Every report the app has seen, public or private, including the rider's own
 * (report abuse v1a). The filter's input.
 *
 * [id] is the event id of a public kind 1984, `<sender>:<d>` of a private one,
 * and `<me>:<report id>` for the rider's own. [owner] is the rider it was seen
 * for, so a second login on the phone sees none of it. [itemKey] is the claim
 * address if the report named one, else the event id; null for an
 * account-only report. [createdAt] is unix seconds as the reporter stamped it
 * (clamped to our clock on the way in), [receivedAt] milliseconds. Not in the
 * backup.
 */
@Entity(
    tableName = "reports_seen",
    primaryKeys = ["owner", "id"],
    indices = [Index("owner", "itemKey"), Index("owner", "authorPubkey")],
)
data class ReportSeenEntity(
    val id: String,
    val owner: String,
    val reporterPubkey: String,
    val authorPubkey: String,
    val itemKey: String?,
    /** The NIP-56 type in the `report` slot: [dev.forgesworn.skative.protocol.ReportType.nipValue]. */
    val nipType: String,
    /** The `skative-type` label (`harassment`, `violence`), if there was one. */
    val skativeType: String?,
    val isPrivate: Boolean,
    val withdrawn: Boolean,
    val note: String,
    val createdAt: Long,
    val receivedAt: Long,
)

/**
 * When this app first saw a pubkey, milliseconds (report abuse v1a, decision
 * 6): a stranger's report counts only after seven days. Insert-or-ignore, so
 * the first sighting stands. Not in the backup.
 */
@Entity(tableName = "seen_pubkeys")
data class SeenPubkeyEntity(
    @PrimaryKey val pubkey: String,
    val firstSeenAt: Long,
)

/** A rider's "It's fine" on an item, milliseconds (decision 7). Not in the backup. */
@Entity(tableName = "report_overrides", primaryKeys = ["owner", "itemKey"])
data class ReportOverrideEntity(
    val owner: String,
    val itemKey: String,
    val createdAt: Long,
)

/** How many times [owner] has said "It's fine" about [reporterPubkey]'s reports (decision 7). Not in the backup. */
@Entity(tableName = "reporter_strikes", primaryKeys = ["owner", "reporterPubkey"])
data class ReporterStrikeEntity(
    val owner: String,
    val reporterPubkey: String,
    val strikes: Int,
)

/** An author's withdrawal, retained against delayed shares and wrap replay (§54). Times are seconds. */
@Entity(tableName = "remote_withdrawals", primaryKeys = ["owner", "address"])
data class RemoteWithdrawalEntity(
    val owner: String,
    val address: String,
    val withdrawnAt: Long,
    val recordedAt: Long,
)

/**
 * A revoked or withdrawn addressable slot, kept so an older copy a slow relay
 * replays later cannot put it back (NIP-01: the newest `created_at` stands,
 * ties to the lowest id).
 *
 * [slot] is namespaced by what it guards -- `coach|...`, `spot-owner|...`,
 * `event|...`, `rsvp|...`, `cancel|...`, `vouch|...` -- so one table serves
 * every stranger-fed slot that can be taken back. [createdAt] is the
 * revocation's own `created_at` (or, for the rider's own withdrawal, the
 * moment they withdrew), in seconds; [eventId] is null for a withdrawal that
 * never was an event. Not in the backup: every one of these can be learned
 * again from a relay.
 */
@Entity(tableName = "replaceable_tombstones")
data class ReplaceableTombstoneEntity(
    @PrimaryKey val slot: String,
    val createdAt: Long,
    val eventId: String? = null,
    /** Milliseconds: when this device wrote it, which is what the cap trims by. */
    val recordedAt: Long,
)
