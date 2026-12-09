package dev.forgesworn.skative.data.export

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A backup whose `identity.json` names an account other than the one restoring it. */
class ForeignBackupException(val backupPubkey: String) : IllegalStateException(
    "This backup belongs to a different account (${backupPubkey.take(8)}…). " +
        "Log in as that account to restore it.",
)

/**
 * Makes a backup's rows the restoring rider's own, or refuses them (§45).
 *
 * Restoring is not logging in, so a backup that names another account is
 * refused outright: claims, clips, friends and games carry no owner column,
 * and merging them would hand rider A's scrapbook, with A's published events,
 * to rider B.
 *
 * A backup that names nobody -- the pre-isolation shared archive, a zip
 * written before `identity.json` or while logged out -- cannot be checked as a
 * whole, so each row's publication state is kept only where the row itself
 * proves it is the rider's: a claim whose stored event was made by the rider.
 * Everything else comes back private and unpublished, but keeps the handles
 * of what went out -- event ids, blob hashes and urls, and the servers they
 * went to -- so the restore can queue the usual withdrawal for it
 * ([withdrawals]): if those were the rider's own videos they come down, and
 * if they were somebody else's, Blossom refuses the delete (it needs the
 * uploader's key) and relays ignore a kind 5 from a non-author, so nothing is
 * lost by asking. Nothing that would let the app re-share it is kept: no
 * signed event, no key, no published clip hash. Rows keyed on an owner
 * (saved links, uploaded tutorials, parts) are always re-owned, or they would
 * sit under a pubkey nothing on this account ever lists, deletes or exports
 * correctly.
 *
 * Pure, so the rules are testable without a database.
 */
internal object BackupAdoption {

    /** Throws [ForeignBackupException] when [identity] names an account other than [owner]. */
    fun check(owner: String, identity: BackupIdentity?) {
        if (identity != null && !identity.pubkeyHex.equals(owner, ignoreCase = true)) {
            throw ForeignBackupException(identity.pubkeyHex)
        }
    }

    /**
     * The identity-independent half: every owner-keyed row under [owner].
     * Ids do not change, so the media a restore wants out of the zip is the
     * same before and after.
     */
    fun reown(manifest: ScrapbookManifest, owner: String): ScrapbookManifest {
        val me = owner.lowercase()
        fun mine(pubkey: String) = pubkey.equals(me, ignoreCase = true)
        return manifest.copy(
            tutorialLinks = manifest.tutorialLinks.map { link ->
                if (mine(link.ownerPubkey)) link else link.copy(ownerPubkey = me, shared = false)
            },
            tutorialVideos = manifest.tutorialVideos.map { video ->
                // Unshared, [RestorePlan.readable] drops the blob fields too.
                if (mine(video.ownerPubkey)) video else video.copy(ownerPubkey = me, shared = false)
            },
            parts = manifest.parts.map { part ->
                if (mine(part.ownerPubkey)) part else part.copy(
                    ownerPubkey = me,
                    visibility = "PRIVATE",
                    publishedAt = null,
                    publishedTier = null,
                    blobHash = null,
                    blobUrl = null,
                    posterHash = null,
                    posterUrl = null,
                    contentKeyHex = null,
                    blobServer = null,
                    blobReady = false,
                    posterReady = false,
                    manifestEventId = null,
                    videoEventIds = "[]",
                    lastEventAt = 0,
                )
            },
        )
    }

    /**
     * [check], then [reown], then -- for a backup that names nobody -- the
     * publication state of every row that cannot show it is the rider's.
     */
    fun adopt(manifest: ScrapbookManifest, owner: String, identity: BackupIdentity?): ScrapbookManifest {
        check(owner, identity)
        val reowned = reown(manifest, owner)
        if (identity != null) return reowned
        return reowned.copy(
            claims = reowned.claims.map { claim ->
                if (signedBy(claim.nostrEventJson, owner)) claim else claim.unpublished()
            },
            trains = reowned.trains.map { it.unpublished() },
            // A move's own blob (review 0.5.2, H2) is only ever the rider's:
            // one the backup cannot show is this account's is not kept.
            gameMoves = reowned.gameMoves.map { move ->
                if (move.riderPubkey.equals(owner, ignoreCase = true)) move else move.withoutBlob()
            },
        )
    }

    /**
     * The claims and trains whose publication [adopt] takes away but whose
     * handles it keeps: the restore queues a withdrawal for each of these
     * that it lands. Empty for a backup that names its account.
     */
    fun withdrawals(manifest: ScrapbookManifest, owner: String, identity: BackupIdentity?): Withdrawals {
        if (identity != null) return Withdrawals(emptySet(), emptySet())
        return Withdrawals(
            claims = manifest.claims.filter { !signedBy(it.nostrEventJson, owner) && it.leftTrace() }.mapTo(mutableSetOf()) { it.id },
            trains = manifest.trains.filter { it.leftTrace() }.mapTo(mutableSetOf()) { it.id },
        )
    }

    /** Ids from [withdrawals]. */
    data class Withdrawals(val claims: Set<String>, val trains: Set<String>)

    private fun ManifestClaim.leftTrace() = listOf(nostrEventId, videoEventId, noteEventId, blobSha256, blobUrl, stickerUrl)
        .any { !it.isNullOrBlank() }

    private fun ManifestTrain.leftTrace() = listOf(videoEventId, blobHash, blobUrl, stickerHash, stickerUrl)
        .any { !it.isNullOrBlank() }

    /** Whether [eventJson] is an event (or rumor) whose `pubkey` is [owner]. */
    internal fun signedBy(eventJson: String?, owner: String): Boolean = runCatching {
        val json = ScrapbookZip.json.parseToJsonElement(eventJson ?: return false) as? JsonObject ?: return false
        json["pubkey"]?.jsonPrimitive?.content.equals(owner, ignoreCase = true)
    }.getOrDefault(false)

    /** Private and unpublished, keeping only what its withdrawal names ([withdrawals]). */
    private fun ManifestClaim.unpublished() = copy(
        visibility = "PRIVATE",
        publishedAt = null,
        nostrEventJson = null,
        postToNostrFeed = false,
        contentKeyHex = null,
        publishedClipSha256 = null,
        videoEventJson = null,
        noteEventJson = null,
    )

    private fun ManifestGameMove.withoutBlob() = copy(
        blobSha256 = null,
        blobUrl = null,
        stickerUrl = null,
        contentKeyHex = null,
        publishedClipSha256 = null,
        blobServer = null,
        stickerServer = null,
    )

    /** [ManifestClaim.unpublished] for a train. Without its key it sends no Friends withdrawal. */
    private fun ManifestTrain.unpublished() = copy(
        visibility = "PRIVATE",
        publishedAt = null,
        contentKeyHex = null,
        publishedClipSha256 = null,
        videoEventJson = null,
        sharedWith = null,
    )
}
