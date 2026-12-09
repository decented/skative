package dev.forgesworn.skative.data.export

import kotlinx.serialization.Serializable

/**
 * Bumped only if the manifest shape changes in a way [ScrapbookImporter] can't
 * read forwards.
 *
 * **2**: claims carry `trainId`, `offerId` and `showSpotPublicly`, and the
 * manifest carries `trains` and `trainSegments` (§15). Every addition is an
 * optional field with a default, so a version 1 zip still reads -- which is
 * the whole point of a backup: the rider's existing file is the thing an
 * uninstall was going to destroy.
 *
 * **3**: the friends door, and the rest of the rows a restore was silently
 * dropping. A claim now carries where it was published (`videoEventId`,
 * `videoKind`, `contentKeyHex`, `publishedClipSha256`) and its brands; a train
 * carries its brands and its reusable blob; a spot carries the whole row
 * rather than four columns of it, so a restored street spot is still at its
 * coordinates and still the rider's own edit. And the manifest gained
 * `friends`, `remoteClaims`, `vouches` and `sponsorships` -- a friend's
 * content key only ever arrives once, in the gift wrap that carried their
 * clip, so a restore without them is a restore that cannot open a single
 * thing a friend ever sent.
 *
 * Every addition is still an optional field with a default, and a v1 or v2 zip
 * still reads.
 *
 * **4**: `games`, `gameMoves` and `gameAngleRequests` (§19). `GameDao.all`'s
 * own doc comment called itself "for the export" and nothing had ever read
 * it -- a rider's game of SKATE by post backed up and restored to nothing,
 * silently, because the three tables `GameTables.kt` built for exactly this
 * were never wired into the manifest. Defaulted to empty like every other
 * addition, so a v1 through v3 zip still reads.
 *
 * **5**: `clipOffers` and `sessionAttendees`, the last two tables the app
 * writes and the manifest had never heard of. An offer (§15) carries the key
 * that opens the blob a filmer uploaded, and that key arrives exactly once --
 * so a restore without it lost a pending offer outright, and brought an
 * accepted one back as new, which let the same clip be accepted and
 * downloaded a second time. An attendee row (§5) is the "records them as
 * present at the current session" half of an in-person scan and has no relay
 * copy at all, which is the friends door's own test for being in the zip.
 * Defaulted to empty, so a v1 through v4 zip still reads.
 *
 * **6**: `remoteTrains` (§35 session 4, item 7a) -- a friend's train key
 * arrives once, in the wrap that carried it, exactly like a Friends claim's,
 * and the table had a DAO with an `all()` nothing ever called. `ManifestFriend`
 * gained [ManifestFriend.localName] (item 7b), so a rename survives a restore
 * instead of reverting to whatever the friend's own profile says. And
 * `deletedGames` (item 7c): a tombstone that stayed device-only meant a
 * restore -- a fresh install, or an older backup taken before a delete --
 * could bring a deleted game straight back the moment a relay re-delivered
 * its challenge. Every addition here is still an optional field with a
 * default, and a v1 through v5 zip still reads.
 *
 * **7**: a train offer sends the whole train (§42). [ManifestClip] gained
 * `fileStartMs` and `chapters` -- an accepted offer's file is the whole train
 * and the claim a range inside it -- plus `sourceBlobSha256`, and [ManifestClipOffer] and
 * [ManifestRemoteTrain] gained `chapters`. All optional, so a v1 through v6
 * zip still reads, as segment-only offers and ordinary clips.
 *
 * **8**: a random trick from both bags (§19a). [ManifestGame] gained `pick`,
 * [ManifestGameMove] gained `clipHash` (the seed for the next pick), and the
 * manifest gained `gameBags` -- a friend's bag snapshot arrives once, in the
 * wrap that carried it. All optional, so a v1 through v7 zip still reads, as
 * setter's-choice games.
 *
 * **9**: `tutorialLinks` (§32, §35 session 11), the YouTube links the rider saved
 * against a trick variant. Their own saves only: what a friend shared is that
 * friend's word, and comes back from them rather than from this file. Defaulted
 * to empty, so a v1 through v8 zip still reads.
 *
 * **10**: `lines` and `lineSegments` (§25o, §35 session 12), the same rider's several
 * tricks cut from one take, and [ManifestClaim.lineId] on each trick's claim. A
 * line is the rider's own scrapbook and no relay holds it. Defaulted to empty and
 * null, so a v1 through v9 zip still reads, as claims that are part of no line.
 *
 * **11**: [ManifestLine.rotation] and [ManifestTrain.rotation], the filmer's own
 * quarter turn kept on the row so a retry that has no cut sibling to read it off
 * still turns the rest. Null for a v1 through v10 zip, which reads as before.
 *
 * **12**: `tutorialVideos` (§29a, §35 session 14), the tutorial videos the rider
 * uploaded, and their files as `tutorials/<id>.mp4`. Their own uploads only: what a
 * friend shared comes back when they send it again, the tombstones are a phone's own
 * bookkeeping, and the marks friends made are their statements, held by this phone
 * alone and not part of the rider's scrapbook. Defaulted to empty, so a v1 through
 * v11 zip still reads.
 *
 * **13**: saved parts and their rendered video/poster, received part keys/chapters,
 * and part withdrawal history. File paths stay local; older versions default these lists to empty.
 */
const val MANIFEST_SCHEMA_VERSION = 13

@Serializable
data class ManifestSourceVideo(
    val id: String,
    val sha256: String,
    val capturedAt: Long? = null,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val contentUri: String? = null,
    /** [dev.forgesworn.skative.core.SourceOrigin]; absent in zips written before §16. */
    val origin: String = dev.forgesworn.skative.core.SourceOrigin.IMPORT,
    /** Present only when recovering the earlier shared archive's locally kept takes. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val quickKeepRoll: String? = null,
)

/**
 * [dev.forgesworn.skative.data.db.ClipEntity] minus its on-device file paths:
 * the zip's `clips/<id>.mp4`, `thumbs/<id>.jpg` and `stickers/<id>.jpg` are
 * the source of truth, and the importer re-derives paths for wherever it
 * lands (decisions-v0.2 §7).
 */
@Serializable
data class ManifestClip(
    val id: String,
    val sourceVideoId: String,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val stickerFrameMs: Long,
    val stickerCropX: Float,
    val stickerCropY: Float,
    val stickerCropSize: Float,
    val sha256: String,
    val createdAt: Long,
    /** Absent in zips written before anything measured a clip. */
    val width: Int? = null,
    val height: Int? = null,
    /**
     * The rider's own quarter turn, clockwise. Absent in zips written before
     * there was a rotate button, and absent reads as upright -- the frames in
     * the clip file are already turned either way, so an older zip restores to
     * a clip that looks exactly as it did on the phone that wrote it.
     */
    val rotation: Int? = null,
    /**
     * Where the claimed range starts inside the clip file, for a clip whose
     * file is a whole train (§42). Absent for every other clip, and in zips
     * written before §42.
     */
    val fileStartMs: Long? = null,
    /** The train's chapters for such a clip, in `TrainChapters.encode`'s form. */
    val chapters: String? = null,
    /** The train blob such a clip came as, which a share onwards names as its `source`. */
    val sourceBlobSha256: String? = null,
)

@Serializable
data class ManifestSession(
    val id: String,
    val date: String,
    val spotId: String? = null,
    val spotName: String? = null,
    val createdAt: Long,
)

/**
 * A spot, whole (decisions-v0.2 §12).
 *
 * Four columns were carried and the row has thirty-odd, so every restored spot
 * came back as a park at no location with no sports, no opening hours and
 * `editedLocally` false -- which is worse than losing it, because the next
 * seed upgrade would then feel free to overwrite the rider's own edit with
 * whatever the asset file says.
 *
 * `seedVersion` and `editedLocally` ride along for exactly that reason: they
 * are what tells a seed upgrade whose row this is.
 */
@Serializable
data class ManifestSpot(
    val id: String,
    val name: String,
    val geohash: String? = null,
    val precision: Int,
    val kind: String = "park",
    val latitude: Double? = null,
    val longitude: Double? = null,
    val sports: String = "",
    val features: String = "",
    val surface: String? = null,
    val areaM2: Int? = null,
    val indoor: Boolean? = null,
    val lit: Boolean? = null,
    val access: String? = null,
    val hours: String? = null,
    val tz: String? = null,
    val website: String? = null,
    val description: String? = null,
    val status: String = "unknown",
    val source: String = "user",
    val sourceRef: String? = null,
    val prices: String? = null,
    val sessions: String? = null,
    val calendarUrl: String? = null,
    val phone: String? = null,
    val brands: String? = null,
    val carries: String = "",
    val onlineOnly: Boolean? = null,
    val builtBy: String = "",
    val builtYear: Int? = null,
    /** §21a's coach fields, empty on everything that is not a coach. */
    val formats: String = "",
    val minRiders: Int? = null,
    val ages: String = "",
    val covers: String = "",
    val updatedAt: Long = 0,
    val updatedBy: String? = null,
    val seedVersion: Int? = null,
    val editedLocally: Boolean = false,
)

@Serializable
data class ManifestClaim(
    val id: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val variantKey: String,
    val label: String,
    val clipId: String,
    val sessionId: String,
    val performedAt: Long,
    val claimedAt: Long,
    val publishedAt: Long? = null,
    val visibility: String,
    val spotId: String? = null,
    val filmedByPubkey: String? = null,
    val caption: String? = null,
    val outcome: String,
    /**
     * The local date the claim was performed, fixed at creation (review
     * 0.5.2, M25). Absent from older backups, which fall back to the phone's
     * zone on restore.
     */
    val performedDate: String? = null,
    /** Whatever the claim has already published, kept verbatim (spec §28: "raw Nostr events"). */
    val nostrEventJson: String? = null,
    val nostrEventId: String? = null,
    val blobSha256: String? = null,
    val blobUrl: String? = null,
    val stickerUrl: String? = null,
    /**
     * The rider's per-claim consent to publish the exact spot (§4).
     *
     * A privacy setting, so its default on the way back in is **off**: a
     * backup written before this field existed says nothing about consent, and
     * silence is not a yes.
     */
    val showSpotPublicly: Boolean = false,
    /** The sharer's own "Not for under-18s" (report abuse v1a). Absent in older zips, which is false. */
    val notForU18: Boolean = false,
    val postToNostrFeed: Boolean = false,
    /** The train this claim was cut from, and the offer it was made by accepting (§15). */
    val trainId: String? = null,
    val offerId: String? = null,
    /** The line this claim is one trick of (§25o). Absent in zips written before lines. */
    val lineId: String? = null,
    /**
     * The rest of what a publish wrote down (§14, §7).
     *
     * The NIP-71 video is the copy the rest of Nostr can actually see, so a
     * restored phone that cannot name it is a phone whose "Unpublish" leaves
     * that video standing. The key and the clip hash are what let a re-share
     * reuse the blob already on Blossom instead of uploading the rider's clip
     * a second time.
     */
    val videoEventId: String? = null,
    val noteEventId: String? = null,
    val videoKind: Int? = null,
    val contentKeyHex: String? = null,
    val publishedClipSha256: String? = null,
    /** Comma-joined brand ids the rider tagged (§17). */
    val brandIds: String = "",
    /**
     * The servers the blob and sticker were uploaded to, where a withdrawal
     * deletes them (review 0.5.2, M8). Absent in older zips, whose rows fall
     * back to the url's host as they did before.
     */
    val blobServer: String? = null,
    val stickerServer: String? = null,
    /** A signed video and note no relay has acknowledged yet (review 0.5.2, M7). Absent in older zips. */
    val videoEventJson: String? = null,
    val noteEventJson: String? = null,
    /** Comma-joined pubkeys a Friends share went to (review 0.5.2, M9). Absent in older zips. */
    val sharedWith: String? = null,
)

/** One train (§15). The clip files themselves ride along like any other clip's. */
@Serializable
data class ManifestTrain(
    val id: String,
    val sourceVideoId: String,
    val sport: String,
    val spotId: String? = null,
    val contextId: String,
    val sessionId: String,
    val createdAt: Long,
    val clipId: String? = null,
    val visibility: String = "PRIVATE",
    val publishedAt: Long? = null,
    val videoEventId: String? = null,
    val videoKind: Int? = null,
    /** The brands the filmer tagged on the run (§17). */
    val brandIds: String = "",
    /** The blob a published train already went out as, so a re-publish reuses it. */
    val blobUrl: String? = null,
    val blobHash: String? = null,
    val contentKeyHex: String? = null,
    val stickerUrl: String? = null,
    val stickerHash: String? = null,
    val publishedClipSha256: String? = null,
    /** The filmer's quarter turn (v11); null for a backup from before it was kept. */
    val rotation: Int? = null,
    /** [ManifestClaim.blobServer] for the train's blobs. Absent in older zips. */
    val blobServer: String? = null,
    val stickerServer: String? = null,
    /** A signed Public video no relay has acknowledged yet (review 0.5.2, M7). Absent in older zips. */
    val videoEventJson: String? = null,
    /** [ManifestClaim.sharedWith] for the train. Absent in older zips. */
    val sharedWith: String? = null,
)

/** One rider's part of a train (§15). */
@Serializable
data class ManifestTrainSegment(
    val id: String,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    val riderPubkey: String? = null,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val outcome: String,
    val state: String,
    val claimId: String? = null,
    val offerId: String? = null,
    val offerContentHash: String? = null,
    val acceptedContentHash: String? = null,
    val offerBlobUrl: String? = null,
    val offerBlobHash: String? = null,
    val offerStickerUrl: String? = null,
    val offerStickerHash: String? = null,
    val offerContentKeyHex: String? = null,
    val offerClipSha256: String? = null,
    val clipId: String? = null,
    val claimAddress: String? = null,
    val lastError: String? = null,
)

/** One line (§25o): the same rider's several tricks, cut from one take. */
@Serializable
data class ManifestLine(
    val id: String,
    val sport: String,
    val sourceVideoId: String,
    val spotId: String? = null,
    val sessionId: String,
    val createdAt: Long,
    /** The filmer's quarter turn (v11); null for a backup from before it was kept. */
    val rotation: Int? = null,
)

/** One trick of a line (§25o). */
@Serializable
data class ManifestLineSegment(
    val id: String,
    val lineId: String,
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val outcome: String,
    val claimId: String? = null,
    val clipId: String? = null,
    val lastError: String? = null,
)

/**
 * A friend, with the secret the in-person scan derived (decisions-v0.2 §5).
 *
 * The whole row, tombstone included: a removed friend's row is what keeps
 * their content keys usable if the rider adds them back, and a backup that
 * dropped it would turn a restore into the falling-out being made permanent.
 *
 * This is the most sensitive thing in the zip after the identity itself, and
 * it is in the zip for the reason §7 gives for having a backup at all: the
 * shared secret exists on exactly one device, and an uninstall was going to
 * destroy it.
 */
@Serializable
data class ManifestFriend(
    val pubkey: String,
    val name: String? = null,
    val nip05: String? = null,
    val addedAt: Long,
    val source: String,
    val sharedSecret: String? = null,
    val removedAt: Long? = null,
    /**
     * The rider's own label for this friend (§35 session 3, item 7b).
     *
     * Absent in a manifest written before it, which reads as "no rename" --
     * exactly what a friend added before the rename feature existed already
     * is.
     */
    val localName: String? = null,
)

/**
 * A friend's train key, exactly once (decisions-v0.2 §15, §35 session 4 item
 * 7a). Like [ManifestRemoteClaim.contentKeyHex], [contentKeyHex] here arrives
 * inside the gift wrap that carried the train and is never sent again, so a
 * restore without this row can see that a friend rode a train and cannot open
 * a single frame of it.
 */
@Serializable
data class ManifestRemoteTrain(
    val id: String,
    val authorPubkey: String,
    val title: String,
    val sports: String,
    val clipUrl: String,
    val clipHash: String,
    val imageUrl: String? = null,
    val contentKeyHex: String,
    val chunkSize: Int? = null,
    val durationSeconds: Double? = null,
    val brandIds: String = "",
    val eventJson: String,
    val createdAt: Long,
    val receivedAt: Long,
    /** Its `chapter` tags (§42); absent before schema 7. */
    val chapters: String? = null,
)

/**
 * A tombstone for a game deleted outright (decisions-v0.2 §19, §40, §35
 * session 4 item 7c).
 *
 * Carried so a restore cannot bring a deleted game back to life: a game id
 * is a fresh UUID every time, so a row here is never mistaken for a
 * different game and is retired for good once it exists, on this device or
 * on one this backup lands on.
 */
@Serializable
data class ManifestDeletedGame(
    val gameId: String,
    val deletedAt: Long,
)

/**
 * A YouTube link the rider saved against a trick variant (§32, §35 session 11).
 *
 * The rider's own saves only: there is no `fromPubkey` because a row that came
 * from a friend is never written. [shared] says whether their friends were
 * sent it, so a restore does not forget which of these they chose to share.
 */
@Serializable
data class ManifestTutorialLink(
    val id: String,
    val ownerPubkey: String,
    val url: String,
    val kind: String,
    val title: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val shared: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * A tutorial video the rider uploaded against a trick variant (§29a, §35
 * session 14), minus its on-device path: the zip's `tutorials/<id>.mp4` is the
 * source of truth and the importer re-derives the path.
 *
 * The rider's own uploads only: there is no `fromPubkey` because a row that
 * came from a friend is never written, and no `workedAt` because that is a mark
 * on a friend's. [shared] says whether their friends were sent it. The blob
 * fields are what a shared one already went out as; [contentKey] is the
 * `ClipKey` JSON, carried the way [ManifestClaim.contentKeyHex] carries a
 * Friends clip's key, so a restored phone can still re-send it, and a friend
 * who has the wrap can still fetch it, without a second upload.
 */
@Serializable
data class ManifestTutorialVideo(
    val id: String,
    val ownerPubkey: String,
    val title: String,
    val sport: String,
    val trickId: String,
    val contextId: String? = null,
    val modifierIds: String = "",
    val durationMs: Long,
    val width: Int? = null,
    val height: Int? = null,
    val blobHash: String? = null,
    val blobUrl: String? = null,
    val contentKey: String? = null,
    /** The server the blob was uploaded to, where it is asked about and deleted; null reads as the url's host. */
    val blobServer: String? = null,
    val shared: Boolean = false,
    val notForU18: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * A claim somebody else published, as it arrived (§5, §14).
 *
 * [contentKeyHex] is why this table is in the backup at all: a Friends clip's
 * key arrives once, inside the gift wrap that carried it, and is never sent
 * again. A restored phone without these rows can see that a friend landed
 * something and cannot open a single one of their clips, ever.
 *
 * The clip itself is not in the zip -- it is on Blossom, encrypted, and this
 * row is what addresses and opens it.
 */
@Serializable
data class ManifestRemoteClaim(
    val address: String,
    val authorPubkey: String,
    val claimId: String,
    val eventId: String? = null,
    val eventJson: String,
    val sport: String,
    val trickId: String,
    val contextId: String? = null,
    val modifierIds: String,
    val label: String? = null,
    val performed: String? = null,
    val caption: String,
    val visibility: String,
    val clipHash: String? = null,
    val clipUrl: String? = null,
    val imageUrl: String? = null,
    val contentHash: String,
    val contentKeyHex: String? = null,
    val chunkSize: Int? = null,
    val geohash: String? = null,
    val spotId: String? = null,
    /**
     * Kept, and still written, for a Skative that predates §20a: it reads
     * this and would otherwise restore every bail as a landed trick. [outcome]
     * is the field that means anything here now.
     */
    val isBail: Boolean = false,
    /** `landed`, `bail` or `fail` (§20a). Absent in a manifest written before it. */
    val outcome: String? = null,
    val brandIds: String = "",
    /** Who the author said filmed it (§3). Absent in a manifest written before the tag. */
    val filmerPubkey: String? = null,
    val createdAt: Long,
    val receivedAt: Long,
)

/** A vouch: somebody's word about a claim, ours to show or ours to have given (§5). */
@Serializable
data class ManifestVouch(
    val id: String,
    val claimAddress: String,
    val voucherPubkey: String,
    val claimantPubkey: String,
    val claimContentHash: String,
    val method: String,
    val clean: Boolean,
    val comment: String,
    val createdAt: Long,
    val eventJson: String? = null,
    val role: String? = null,
)

/**
 * One resolved "rides for" (§17).
 *
 * A cache of a rule run over evidence, so it refills itself -- but it refills
 * from relays, and a rider who restores in a car park should not have their
 * team page go blank until the subscription catches up. Cheap to carry, and
 * re-resolved the moment the evidence arrives again.
 */
@Serializable
data class ManifestSponsorship(
    val riderPubkey: String,
    val brandId: String,
    val level: String? = null,
    val since: String? = null,
    val proof: String,
    val proofEventId: String? = null,
    val verifiedAt: Long = 0,
)

/**
 * One game of SKATE by post (decisions-v0.2 §19).
 *
 * `mine` and `hidden` ride along because they are this device's own reading of
 * the game -- which side opened it, and whether the rider dismissed it from
 * their list -- not something a relay would ever hand back.
 */
@Serializable
data class ManifestGame(
    val id: String,
    val challengerPubkey: String,
    val opponentPubkey: String,
    val sport: String,
    val letters: String,
    val tries: Int,
    val mode: String,
    val note: String = "",
    val createdAt: Long,
    val receivedAt: Long,
    val mine: Boolean,
    val hidden: Boolean = false,
    /**
     * The pubkey that left the game, or null (§40, §35 session 3 and 4).
     *
     * Absent in a manifest written before it, which reads as "nobody left" --
     * the only thing an older build could have meant. Without this a
     * restored game that had already been forfeited would read as still
     * live, showing a turn to take that no longer exists.
     */
    val leftByPubkey: String? = null,
    /** Who picks the sets (§19a). Absent in an older manifest: setter's choice. */
    val pick: String = "setters-choice",
)

/**
 * One rider's bag snapshot for one both-bags game (§19a), exactly as the row
 * holds it.
 */
@Serializable
data class ManifestGameBag(
    val gameId: String,
    val ownerPubkey: String,
    val variantsJson: String,
    val createdAt: Long,
    val receivedAt: Long,
    val beforeFirstMove: Boolean,
)

/**
 * One move of a game (decisions-v0.2 §19): the part of a claim the game
 * needs, copied at the moment the move was filed.
 *
 * [claimId] is null on the opponent's moves, exactly as the row itself is --
 * this device never held their claim, only what their rumor said about it.
 */
@Serializable
data class ManifestGameMove(
    val gameId: String,
    val claimAddress: String,
    val moveIndex: Int,
    val riderPubkey: String,
    val role: String,
    val mode: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: String,
    val label: String,
    val outcome: String,
    val capturedAt: Long? = null,
    val createdAt: Long,
    val claimId: String? = null,
    val contentHash: String? = null,
    val vouched: Boolean = false,
    /** The move claim's blob hash, the seed for the next pick (§19a). */
    val clipHash: String? = null,
    /**
     * The encrypted blob a move made from a Public claim uploaded for itself
     * (review 0.5.2, H2), with its key and upload servers, so the game's
     * deletion on a restored phone can still take it down. Absent in older zips.
     */
    val blobSha256: String? = null,
    val blobUrl: String? = null,
    val stickerUrl: String? = null,
    val contentKeyHex: String? = null,
    val publishedClipSha256: String? = null,
    val blobServer: String? = null,
    val stickerServer: String? = null,
)

/** One "show me another angle" ask, still outstanding (decisions-v0.2 §19). */
@Serializable
data class ManifestGameAngleRequest(
    val gameId: String,
    val moveIndex: Int,
    val askerPubkey: String,
    val note: String = "",
    val createdAt: Long,
)

/**
 * One clip offer, as the inbox holds it (decisions-v0.2 §15).
 *
 * In the zip for the friends door's reason: [contentKeyHex] came in the gift
 * wrap that carried the offer and is never sent again, so a restore without
 * this row is a restore that cannot open the clip a filmer made of the rider.
 *
 * The state rides along because it is the answer the rider already gave. An
 * accepted offer that came back as if it had never been answered would be
 * re-filed as PENDING by the next re-delivery of the wrap, and the rider could
 * accept a clip they already hold -- downloading and decrypting a second copy
 * of it into a second claim.
 *
 * `stickerPath` is deliberately absent: it names a file in this install's
 * cache, which the OS is free to reclaim and which is not in the zip.
 */
@Serializable
data class ManifestClipOffer(
    val id: String,
    val filmerPubkey: String,
    val sport: String,
    val trickId: String,
    val contextId: String? = null,
    val modifierIds: String = "",
    val label: String? = null,
    val performed: String? = null,
    val spotId: String? = null,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    val blobHash: String,
    val blobUrl: String? = null,
    val imageUrl: String? = null,
    val imageHash: String? = null,
    val contentKeyHex: String? = null,
    val chunkSize: Int? = null,
    val caption: String = "",
    /** The filmer's own tagging of the segment: `landed`, `bail` or `fail` (§20a). */
    val outcome: String = "landed",
    /** [dev.forgesworn.skative.social.ClipOfferState]. */
    val state: String,
    val createdAt: Long,
    val receivedAt: Long,
    val claimId: String? = null,
    /** Its `chapter` tags (§42): non-null is a whole-train offer. Absent before schema 7. */
    val chapters: String? = null,
)

/**
 * Somebody who was at a session (decisions-v0.2 §5).
 *
 * One of the three things an in-person QR scan does, and the only one of them
 * that exists nowhere but this device: the friend row and the vouch both have
 * a copy elsewhere, and this is a note the rider made about who they were
 * standing with.
 */
@Serializable
data class ManifestSessionAttendee(
    val sessionId: String,
    val pubkey: String,
    val addedAt: Long,
)

@Serializable
data class ManifestGoal(
    val id: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    val createdAt: Long,
)

/** The whole scrapbook, everything but the media files themselves (spec §28). */
@Serializable
data class ScrapbookManifest(
    val schemaVersion: Int = MANIFEST_SCHEMA_VERSION,
    val exportedAt: Long,
    val enabledSports: List<String> = emptyList(),
    val sourceVideos: List<ManifestSourceVideo> = emptyList(),
    val clips: List<ManifestClip> = emptyList(),
    val sessions: List<ManifestSession> = emptyList(),
    val spots: List<ManifestSpot> = emptyList(),
    val claims: List<ManifestClaim> = emptyList(),
    val goals: List<ManifestGoal> = emptyList(),
    /**
     * The filmer's runs and who was in them (§15).
     *
     * Defaulted to empty so a version 1 zip -- written before trains existed
     * -- reads without complaint rather than failing a rider's only backup.
     */
    val trains: List<ManifestTrain> = emptyList(),
    val trainSegments: List<ManifestTrainSegment> = emptyList(),
    /**
     * A game of SKATE by post, and its moves and outstanding "show me another
     * angle" asks (§19), defaulted to empty so a v1 through v3 zip still reads.
     */
    val games: List<ManifestGame> = emptyList(),
    val gameMoves: List<ManifestGameMove> = emptyList(),
    val gameAngleRequests: List<ManifestGameAngleRequest> = emptyList(),
    /** Both riders' bag snapshots for a both-bags game (§19a), defaulted to empty so a v1 through v7 zip still reads. */
    val gameBags: List<ManifestGameBag> = emptyList(),
    /**
     * The friends door (§5), defaulted to empty like the rest so a v1 or v2
     * zip still reads.
     *
     * Spot records, flags and calendar events are deliberately not here: they
     * are public events on relays and a restored phone re-fetches them. These
     * four are not -- a shared secret and a friend's content key exist nowhere
     * else, and a vouch somebody gave is somebody's word that a re-fetch may
     * or may not find again.
     */
    val friends: List<ManifestFriend> = emptyList(),
    val remoteClaims: List<ManifestRemoteClaim> = emptyList(),
    val vouches: List<ManifestVouch> = emptyList(),
    val sponsorships: List<ManifestSponsorship> = emptyList(),
    /**
     * The offers inbox (§15) and who was at a session (§5), defaulted to
     * empty so a v1 through v4 zip still reads.
     *
     * Here for the same reason `friends` is: an offer's content key arrived
     * once, in the wrap that carried it, and an attendee row has no copy on
     * any relay at all.
     */
    val clipOffers: List<ManifestClipOffer> = emptyList(),
    val sessionAttendees: List<ManifestSessionAttendee> = emptyList(),
    /**
     * A friend's trains (§35 session 4, item 7a), defaulted to empty so a v1
     * through v5 zip still reads.
     */
    val remoteTrains: List<ManifestRemoteTrain> = emptyList(),
    /**
     * Games deleted outright (§35 session 4, item 7c), defaulted to empty so
     * a v1 through v5 zip still reads -- nothing on a phone before this fix
     * could hold one anyway.
     */
    val deletedGames: List<ManifestDeletedGame> = emptyList(),
    /**
     * The rider's own saved YouTube links (§32, §35 session 11), defaulted to
     * empty so a v1 through v7 zip still reads.
     */
    val tutorialLinks: List<ManifestTutorialLink> = emptyList(),
    /**
     * The rider's lines and their tricks (§25o, §35 session 12), defaulted to
     * empty so a v1 through v9 zip still reads.
     */
    val lines: List<ManifestLine> = emptyList(),
    val lineSegments: List<ManifestLineSegment> = emptyList(),
    /**
     * The rider's uploaded tutorial videos (§29a, §35 session 14), defaulted
     * to empty so a v1 through v11 zip still reads.
     */
    val tutorialVideos: List<ManifestTutorialVideo> = emptyList(),
    /** Saved renders. File paths are blank on export and re-derived on restore. */
    val parts: List<dev.forgesworn.skative.data.db.PartEntity> = emptyList(),
    /** A friend's decryption key arrives only once. Public proofs are re-established after restore. */
    val remoteParts: List<dev.forgesworn.skative.data.db.RemotePartEntity> = emptyList(),
    /** Part-only withdrawals, so an older backup cannot resurrect a received part. */
    val partWithdrawals: List<ManifestPartWithdrawal> = emptyList(),
)

@Serializable
data class ManifestPartWithdrawal(val owner: String, val address: String, val withdrawnAt: Long, val recordedAt: Long)
