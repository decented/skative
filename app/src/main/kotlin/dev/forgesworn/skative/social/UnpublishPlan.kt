package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.ClaimPublication
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.SkativeClaim
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What "unpublish this claim" has to say, and to whom (decisions v0.2 §9, §14).
 *
 * Two things make this worth being its own object rather than two private
 * methods on [Publisher].
 *
 * The first is *when* it is built. The job outlives the row: a rider who
 * deletes a claim outright has no `claims` row left by the time the outbox
 * runs, so everything the deletion needs is captured into the job's payload at
 * queue time. A payload that forgot a field would be a published event nobody
 * can ever ask a relay to drop.
 *
 * The second is that a Public claim is now **two** events (§14): the kind
 * 30580 and the NIP-71 video every other client actually shows. Withdrawing
 * one and not the other is the worst of both -- the rider is told it is gone,
 * and the copy the rest of Nostr can see stays up. So one deletion request
 * names both.
 */
object UnpublishPlan {

    private val JSON = Json { ignoreUnknownKeys = true }

    private val EVENT_ID = Regex("^[0-9a-f]{64}$")

    private const val CAPTURED = "captured"
    private const val PUBLISHED_AT = "publishedAt"
    private const val PUBLIC_RUNNING = "publicRunning"
    private const val IN_FLIGHT = "inFlight"
    private const val BLOBS_ONLY = "blobsOnly"
    private const val RETIRED_VIDEO = "retiredVideo"
    private const val BLOB_RETRY = "blobRetry"
    private const val SHARED_WITH = "sharedWith"

    /**
     * The job payload, captured while the row is still there.
     *
     * A Friends claim has no signed event -- it went out as gift wraps -- so
     * its stored "event id" is the addressable coordinate, and only a real
     * 64-hex id belongs in an `e` tag. Both ids are filtered here rather than
     * at the far end, so a malformed one never reaches a relay.
     */
    fun payload(
        claimId: String,
        published: ClaimPublication?,
        /**
         * The row's key opens a blob somebody else put up -- an accepted
         * offer's -- or a game move's, and no Friends publish of this claim
         * has been tried. A key alone is then no sign of a Friends share.
         */
        keyBorrowed: Boolean = false,
        /** Blob hashes a game move or an offer still needs (§40): never deleted from here. */
        protectedBlobs: Set<String> = emptySet(),
        /**
         * The tier a publish of this claim that is running at the tap is
         * putting out, read from that job's own payload ([publishTier]) and
         * never from the row; null when none is running, or when it is
         * putting out the tier just tapped, which is what the rider asked for.
         */
        inFlight: Visibility? = null,
    ): String = buildJsonObject {
        put("claimId", claimId)
        // What the job does is decided by what the row said *now*. A payload
        // built from a row is used on its own when the job runs, so a newer
        // publish that rewrites the row cannot be withdrawn by this one.
        if (published != null) {
            put(CAPTURED, true)
            published.publishedAt?.let { put(PUBLISHED_AT, it) }
        }
        if (wasFriendsShare(published, keyBorrowed)) put("friends", true)
        published?.nostrEventId?.takeIf { EVENT_ID.matches(it) }?.let { put("eventId", it) }
        published?.noteEventId?.takeIf { EVENT_ID.matches(it) }?.let { put("noteEventId", it) }
        published?.videoEventId?.takeIf { EVENT_ID.matches(it) }?.let { put("videoEventId", it) }
        published?.videoKind?.let { put("videoKind", it) }
        // What the publish in flight writes after this capture is this job's
        // to take back too; see [settle].
        inFlight?.let { put(IN_FLIGHT, it.name) }
        // A Public publish in flight may sign and send the 30580 a moment
        // after the tap, before the row names it. Its address is then the
        // only handle a deletion request has. Only a Public one (review W
        // P2-3): a Friends claim's address in a public kind 5 tells every
        // relay the claim exists.
        if (inFlight == Visibility.PUBLIC) put(PUBLIC_RUNNING, true)
        published?.sharedWith?.takeIf { it.isNotBlank() }?.let { put(SHARED_WITH, it) }
        putBlobs(published, protectedBlobs)
    }.toString()

    /**
     * The tier a PUBLISH_CLAIM or PUBLISH_TRAIN job was queued to put out, from
     * its own payload; null when the payload does not say.
     */
    fun publishTier(payload: String?): Visibility? {
        val name = parse(payload)?.get("visibility")?.jsonPrimitive?.content ?: return null
        return Visibility.entries.firstOrNull { it.name == name }
    }

    /**
     * The payload with what the publish in flight at the tap wrote folded in,
     * or null when there is nothing to fold (no publish was in flight, or it
     * has been folded already).
     *
     * Called on the job's first run. The queue runs one job at a time, oldest
     * first, and holds everything behind a job that did not finish on its
     * target, so by then the publish in flight has finished and nothing queued
     * after the tap has run: what the row names beyond the capture is that
     * publish's, and this job's to withdraw (review W P2-1). The result is
     * saved on the job, so a later run -- a retry after the job FAILED and a
     * newer share went out -- compares against this and not against whatever
     * the row says by then (review W P2-2).
     */
    fun settle(payload: String?, live: ClaimPublication?, protectedBlobs: Set<String> = emptySet()): String? {
        val json = parse(payload) ?: return null
        if (json[CAPTURED]?.jsonPrimitive?.content != "true") return null
        val tier = json[IN_FLIGHT]?.jsonPrimitive?.content ?: return null
        val fields = json.toMutableMap()
        fields.remove(IN_FLIGHT)
        if (live != null) {
            fields.remove(PUBLISHED_AT)
            live.publishedAt?.let { fields[PUBLISHED_AT] = JsonPrimitive(it) }
            fun fill(name: String, value: String?) {
                if (fields[name] == null && value != null) fields[name] = JsonPrimitive(value)
            }
            fill("eventId", live.nostrEventId?.takeIf { EVENT_ID.matches(it) })
            fill("noteEventId", live.noteEventId?.takeIf { EVENT_ID.matches(it) })
            if (fields["videoEventId"] == null) {
                live.videoEventId?.takeIf { EVENT_ID.matches(it) }?.let { id ->
                    fields["videoEventId"] = JsonPrimitive(id)
                    live.videoKind?.let { fields["videoKind"] = JsonPrimitive(it) }
                }
            }
            // A Friends publish in flight has been tried, so its key is its own.
            if (tier == Visibility.FRIENDS.name && wasFriendsShare(live)) fields["friends"] = JsonPrimitive(true)
            // Whoever that publish sent its wraps to is told too (review 0.5.2, M9).
            joinRecipients(recipients(fields[SHARED_WITH]?.jsonPrimitive?.content) + recipients(live.sharedWith))
                ?.let { fields[SHARED_WITH] = JsonPrimitive(it) }
            val kept = protectedBlobs.map { it.lowercase() }.toSet()
            if (fields["clipBlobHash"] == null) {
                clearClipBlob(live)?.takeIf { it !in kept }?.let { hash ->
                    fields["clipBlobHash"] = JsonPrimitive(hash)
                    blobServer(live.blobServer, live.blobUrl)?.let { fields["clipBlobServer"] = JsonPrimitive(it) }
                }
            }
            if (fields["stickerBlobHash"] == null) {
                clearStickerBlob(live)?.takeIf { it !in kept }?.let { hash ->
                    fields["stickerBlobHash"] = JsonPrimitive(hash)
                    blobServer(live.stickerServer, live.stickerUrl)?.let { fields["stickerBlobServer"] = JsonPrimitive(it) }
                }
            }
        }
        return JsonObject(fields).toString()
    }

    /**
     * The clip and sticker blob fields, with the host each is on.
     *
     * The host, not just the hash: the rider may point Settings at another
     * Blossom server between the publish and the withdrawal, and a DELETE sent
     * there answers 404 -- which BUD-02 reads as success, so the job completes
     * and the clip stays on the server it is actually on.
     */
    private fun kotlinx.serialization.json.JsonObjectBuilder.putBlobs(
        published: ClaimPublication?,
        protectedBlobs: Set<String>,
    ) {
        val kept = protectedBlobs.map { it.lowercase() }.toSet()
        clearClipBlob(published)?.takeIf { it !in kept }?.let { hash ->
            put("clipBlobHash", hash)
            blobServer(published?.blobServer, published?.blobUrl)?.let { put("clipBlobServer", it) }
        }
        clearStickerBlob(published)?.takeIf { it !in kept }?.let { hash ->
            put("stickerBlobHash", hash)
            blobServer(published?.stickerServer, published?.stickerUrl)?.let { put("stickerBlobServer", it) }
        }
    }

    /**
     * Whether the row says this claim really went to friends (§54, review A
     * P2-4): the coordinate a finished Friends publish writes, or a key the
     * Friends publish wrote itself before its wraps went out. A key that came
     * with an accepted offer or a game move is not a Friends share, and Kin
     * who never had the clip are not told it existed.
     */
    fun wasFriendsShare(published: ClaimPublication?, keyBorrowed: Boolean = false): Boolean {
        if (published == null) return false
        val coordinate = published.nostrEventId?.let { it.isNotBlank() && !EVENT_ID.matches(it) } == true
        return coordinate || (published.contentKeyHex != null && !keyBorrowed)
    }

    /**
     * The job that drops a Friends claim's old ciphertext when it goes Public
     * (review A P2-2, P3-3), or null when there is nothing of ours to drop.
     *
     * Friends are not sent a withdrawal: the Public 30580 replaces their copy
     * by its address. Only the encrypted bytes would otherwise be left on
     * Blossom with nothing on the phone naming them, because the Public
     * upload overwrites the row's blob and key.
     */
    fun retiredFriendsBlobs(claimId: String, published: ClaimPublication?, protectedBlobs: Set<String> = emptySet()): String? {
        if (published?.contentKeyHex == null) return null
        val payload = buildJsonObject {
            put("claimId", claimId)
            put(CAPTURED, true)
            put(BLOBS_ONLY, true)
            putBlobs(published, protectedBlobs)
        }
        return payload.takeIf { it.containsKey("clipBlobHash") || it.containsKey("stickerBlobHash") }?.toString()
    }

    /**
     * The job that asks the relays to drop an edited Public clip's superseded
     * NIP-71 video (§1.7, review A P2-5): `e` and `k` alone, never the claim's
     * address, which would take the live claim down with it.
     */
    fun retiredVideo(claimId: String, videoEventId: String, videoKind: Int?): String = buildJsonObject {
        put("claimId", claimId)
        put(CAPTURED, true)
        put(RETIRED_VIDEO, true)
        put("videoEventId", videoEventId)
        videoKind?.let { put("videoKind", it) }
    }.toString()

    /**
     * A clear-blob delete that did not go through after its withdrawal did
     * (review 0.5.2, M8), queued as a job of its own so it is tried again
     * rather than reported done. At most a clip and a sticker, as every
     * withdrawal names.
     */
    fun blobRetry(claimId: String, targets: List<BlobTarget>): String = buildJsonObject {
        put("claimId", claimId)
        put(CAPTURED, true)
        put(BLOBS_ONLY, true)
        put(BLOB_RETRY, true)
        targets.distinctBy { it.hash }.take(2).forEachIndexed { index, target ->
            put(if (index == 0) "clipBlobHash" else "stickerBlobHash", target.hash)
            target.server?.let { put(if (index == 0) "clipBlobServer" else "stickerBlobServer", it) }
        }
    }.toString()

    fun isBlobRetry(payload: String?): Boolean = flag(payload, BLOB_RETRY)

    fun isBlobsOnly(payload: String?): Boolean = flag(payload, BLOBS_ONLY)

    fun isRetiredVideo(payload: String?): Boolean = flag(payload, RETIRED_VIDEO)

    /** Whether the payload was built from a row, and so is the whole of what the job acts on. */
    fun isCaptured(payload: String?): Boolean = flag(payload, CAPTURED)

    /**
     * Whether a publish newer than this withdrawal has rewritten the row since
     * it was captured: a different `publishedAt`, at a tier the rider still
     * wants shared. Wiping the row then would leave the new share live with
     * nothing on the phone naming it. A row the rider made Private is wiped
     * whatever published last, since that is what the tap asked for.
     */
    fun rewrittenSince(payload: String?, live: ClaimPublication?): Boolean {
        val json = parse(payload) ?: return false
        if (json[CAPTURED]?.jsonPrimitive?.content != "true") return false
        // Not settled yet: whatever is on the row past the capture is the
        // publish that was in flight at the tap, and this job's to take back.
        if (json[IN_FLIGHT] != null) return false
        if (live == null) return false
        if (live.visibility == Visibility.PRIVATE.name) return false
        // A 30580 signed since: a newer Public publish, even one no relay has
        // acknowledged yet.
        val liveId = live.nostrEventId?.takeIf { EVENT_ID.matches(it) }
        if (liveId != null && liveId != json["eventId"]?.jsonPrimitive?.content) return true
        val at = live.publishedAt ?: return false
        return at != json[PUBLISHED_AT]?.jsonPrimitive?.longOrNull
    }

    /**
     * What a job overtaken by a newer publish ([rewrittenSince]) may still
     * name: the payload's own ids, never the row's (review W P2-2).
     *
     * An id the live row still carries is left out when the row is Public: a
     * newer Public share that kept the old video or note is still using it.
     * On a Friends row the video and note it carries are the old Public
     * share's (`recordPublication` carries them through) and still go.
     */
    fun staleTargets(payload: String?, live: ClaimPublication?): Targets {
        val own = targets(payload, null)
        val public = live?.visibility == Visibility.PUBLIC.name
        fun kept(id: String?, liveId: String?): String? = id?.takeUnless { public && it == liveId }
        return own.copy(
            eventId = kept(own.eventId, live?.nostrEventId),
            videoEventId = kept(own.videoEventId, live?.videoEventId),
            noteEventId = kept(own.noteEventId, live?.noteEventId),
            coordinate = false,
        )
    }

    private fun flag(payload: String?, name: String): Boolean =
        parse(payload)?.get(name)?.jsonPrimitive?.content == "true"

    private fun parse(payload: String?): JsonObject? =
        payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    /** Clip and sticker targets, including encrypted Friends blobs (§54). */
    fun clearBlobs(published: ClaimPublication?): List<BlobTarget> = listOfNotNull(
        clearClipBlob(published)?.let { BlobTarget(it, blobServer(published?.blobServer, published?.blobUrl)) },
        clearStickerBlob(published)?.let { BlobTarget(it, blobServer(published?.stickerServer, published?.stickerUrl)) },
    ).distinctBy { it.hash }

    /** Also used for game moves, after checking the claim has no independent share (§40). */
    fun allBlobs(published: ClaimPublication?): List<BlobTarget> = listOfNotNull(
        published?.blobSha256?.takeIf { EVENT_ID.matches(it) }?.lowercase()
            ?.let { BlobTarget(it, blobServer(published.blobServer, published.blobUrl)) },
        published?.stickerUrl?.let(BlossomAuth::hashFromUrl)
            ?.let { BlobTarget(it, blobServer(published.stickerServer, published.stickerUrl)) },
    ).distinctBy { it.hash }

    /**
     * Where a stored blob is to be deleted: the server it was uploaded to,
     * as recorded beside it (review 0.5.2, M8). A server may answer with a
     * url on another host -- a CDN, a mirror -- that takes no deletes. Only a
     * row written before the server was recorded falls back to the url's host.
     */
    fun blobServer(recorded: String?, url: String?): String? =
        recorded?.takeIf { it.isNotBlank() } ?: url?.let(BlossomAuth::serverFromUrl)

    /**
     * One blob to drop, and where it actually is.
     *
     * [server] is null when nothing on the row named a host -- an older row,
     * or a url a Blossom server answered in a shape this app cannot read. The
     * caller falls back to the configured server then, which is the best guess
     * there is and what the code did before it captured the host at all.
     */
    data class BlobTarget(val hash: String, val server: String?)

    private fun clearClipBlob(published: ClaimPublication?): String? {
        return published?.blobSha256?.takeIf { EVENT_ID.matches(it) }?.lowercase()
    }

    private fun clearStickerBlob(published: ClaimPublication?): String? {
        return published?.stickerUrl?.let { BlossomAuth.hashFromUrl(it) }
    }

    /**
     * The same, preferring the payload, for the job that runs after the row is
     * gone.
     *
     * A rider who deletes a Public claim outright is exactly the rider who
     * most meant "take it down", and by the time the outbox reaches the job
     * there is no row left to read a blob hash off.
     */
    fun clearBlobs(payload: String?, published: ClaimPublication?): List<BlobTarget> {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        fun string(name: String): String? = json?.get(name)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val fromPayload = listOf(
            "clipBlobHash" to "clipBlobServer",
            "stickerBlobHash" to "stickerBlobServer",
        ).mapNotNull { (hashField, serverField) ->
            string(hashField)?.takeIf { EVENT_ID.matches(it) }?.let { BlobTarget(it, string(serverField)) }
        }
        // A payload built from a row names everything this job may delete.
        // Falling back to the live row then would delete a blob a newer
        // publish uploaded, or one a game move still needs.
        if (json?.get(CAPTURED)?.jsonPrimitive?.content == "true") return fromPayload.distinctBy { it.hash }
        return fromPayload.ifEmpty { clearBlobs(published) }.distinctBy { it.hash }
    }

    /**
     * Whether the job sends the Friends withdrawal. A captured payload
     * answers alone (review A P2-1): the live row may already be a newer
     * Friends share, and withdrawing that at a later time would make every
     * friend drop it.
     */
    fun friends(payload: String?, published: ClaimPublication?, keyBorrowed: Boolean = false): Boolean {
        val json = parse(payload)
        val said = json?.get("friends")?.jsonPrimitive?.content == "true"
        if (json?.get(CAPTURED)?.jsonPrimitive?.content == "true") return said
        return said || wasFriendsShare(published, keyBorrowed)
    }

    /**
     * Who the Friends withdrawal goes to, besides the rider (review 0.5.2,
     * M9): everyone the share was sent to, as recorded when it went out --
     * including whoever has since left Kin, who already holds the clip, so
     * the notice tells them nothing new. Empty for a share recorded before
     * this was kept; the caller falls back to the Kin of the day then. A
     * captured payload answers alone, for [friends]' reason.
     */
    fun sharedWith(payload: String?, published: ClaimPublication?): List<String> {
        val json = parse(payload)
        val said = recipients(json?.get(SHARED_WITH)?.jsonPrimitive?.content)
        if (json?.get(CAPTURED)?.jsonPrimitive?.content == "true") return said
        return said.ifEmpty { recipients(published?.sharedWith) }
    }

    /** A stored comma-joined recipient list, as lower-case pubkeys; malformed entries dropped. */
    fun recipients(stored: String?): List<String> =
        stored.orEmpty().split(',').map { it.trim().lowercase() }.filter { EVENT_ID.matches(it) }.distinct()

    /** [recipients] written back for the row, or null when there is nobody. */
    fun joinRecipients(pubkeys: List<String>): String? =
        pubkeys.map { it.lowercase() }.filter { EVENT_ID.matches(it) }.distinct().joinToString(",").ifEmpty { null }

    /** The public event ids and the video's kind, as the job carries them. */
    data class Targets(
        val eventId: String?,
        val videoEventId: String?,
        val videoKind: Int?,
        val noteEventId: String? = null,
        /** Name the claim's address even with no id: a Public publish was in flight at the tap. */
        val coordinate: Boolean = false,
    )

    /**
     * Reads a payload, preferring it over the row.
     *
     * The row is the fallback and not the other way round: this job also runs
     * after a delete, when there is no row left to read anything off.
     */
    fun targets(payload: String?, published: ClaimPublication?): Targets {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        fun field(name: String): String? =
            json?.get(name)?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) }
        return Targets(
            noteEventId = field("noteEventId") ?: published?.noteEventId?.takeIf { EVENT_ID.matches(it) },
            eventId = field("eventId") ?: published?.nostrEventId?.takeIf { EVENT_ID.matches(it) },
            videoEventId = field("videoEventId") ?: published?.videoEventId?.takeIf { EVENT_ID.matches(it) },
            videoKind = runCatching { json?.get("videoKind")?.jsonPrimitive?.int }.getOrNull()
                ?: published?.videoKind,
            coordinate = json?.get(PUBLIC_RUNNING)?.jsonPrimitive?.content == "true",
        )
    }

    /**
     * Names the coordinate and concrete public events; Friends-only claims have no public request.
     *
     * [withAddress] false leaves the `a` coordinate out, for a job a newer
     * publish has overtaken: the coordinate names every version of the claim
     * up to the request's time, the newer share included, and friends act on
     * it too.
     */
    fun tags(claimId: String, authorPubkey: String, targets: Targets, withAddress: Boolean = true): List<List<String>> {
        val named = targets.eventId != null || targets.videoEventId != null || targets.noteEventId != null
        if (!named && !(withAddress && targets.coordinate)) return emptyList()
        val address = "${SkativeClaim.KIND}:${authorPubkey.lowercase()}:$claimId"
        return buildList {
            targets.eventId?.let { add(listOf("e", it)) }
            targets.videoEventId?.let { add(listOf("e", it)) }
            targets.noteEventId?.let { add(listOf("e", it)) }
            if (withAddress) add(listOf("a", address))
            if (withAddress || targets.eventId != null) add(listOf("k", SkativeClaim.KIND.toString()))
            if (targets.noteEventId != null) add(listOf("k", "1"))
            if (targets.videoEventId != null && targets.videoKind != null) {
                add(listOf("k", targets.videoKind.toString()))
            }
        }
    }
}
