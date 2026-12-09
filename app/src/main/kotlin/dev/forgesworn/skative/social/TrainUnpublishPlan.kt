package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.TrainEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What "Private" has to mean for a train that has already gone out (§9, §14,
 * §15).
 *
 * [UnpublishPlan]'s reasoning, one table over, and the reason it needed
 * writing at all is that a train had none of it: tapping Private answered
 * "Kept to this phone." and did nothing whatever. The NIP-71 video naming
 * every rider who accepted stayed on every relay, the clip and its sticker
 * stayed on Blossom in the clear, and the train view still said Public.
 *
 * A train is not a claim in one way that matters here: a Public train is a
 * *regular* NIP-71 video and not an addressable event, so there is no `a`
 * coordinate that reaches it. Its id is the only handle there is, which is
 * exactly why the job has to capture it at queue time -- the row is rewritten
 * by the publish that replaces it, and a train the rider then deletes has no
 * row at all.
 */
object TrainUnpublishPlan {

    private val JSON = Json { ignoreUnknownKeys = true }

    private val EVENT_ID = Regex("^[0-9a-f]{64}$")

    private const val CAPTURED = "captured"
    private const val PUBLISHED_AT = "publishedAt"
    private const val IN_FLIGHT = "inFlight"
    private const val SHARED_WITH = "sharedWith"

    /**
     * Narrowing withdraws public events or Friends wraps before dropping the blobs (§54).
     *
     * [offerBlobs] are the blob hashes the train's segments offered (§42) and
     * [friendsTried] says a Friends publish of the train is running or has
     * spent an attempt; see [wasFriendsShare].
     */
    fun needsWithdrawal(
        train: TrainEntity?,
        wanted: Visibility,
        offerBlobs: Set<String> = emptySet(),
        friendsTried: Boolean = false,
    ): Boolean =
        train != null && (
            (wanted == Visibility.PRIVATE && wasFriendsShare(train, offerBlobs, friendsTried)) ||
                (wanted != Visibility.PUBLIC && train.videoEventId != null)
            )

    /**
     * Whether going Public leaves an encrypted Friends copy behind that has to
     * be withdrawn first (review A P2-2): the Public publish overwrites the
     * row's blob and key, and a later Delete would then reach no friend.
     */
    fun leavesFriends(
        train: TrainEntity?,
        wanted: Visibility,
        offerBlobs: Set<String> = emptySet(),
        friendsTried: Boolean = false,
    ): Boolean =
        wanted == Visibility.PUBLIC && wasFriendsShare(train, offerBlobs, friendsTried)

    /**
     * Whether the row is a Friends share of the train, not merely a key: a
     * whole-train offer records its encrypted blob and key on the train too
     * (§42), and the Kin it never went to are not told about it.
     *
     * Not the tier, which is written on the tap (review W P2-4): a Private
     * train holding an offer's key that the rider taps Friends and then
     * Private before anything went out reads FRIENDS. So, as for a claim
     * ([UnpublishPlan.wasFriendsShare]): a finished Friends publish
     * (`publishedAt` beside the key), or a key that is not an offer's, or one
     * a Friends publish of the train has been tried with ([friendsTried]).
     */
    fun wasFriendsShare(
        train: TrainEntity?,
        offerBlobs: Set<String> = emptySet(),
        friendsTried: Boolean = false,
    ): Boolean {
        val row = train ?: return false
        if (row.contentKeyHex == null) return false
        return row.publishedAt != null || friendsTried || !offered(row, offerBlobs)
    }

    /** Whether the train's own blob is the one its segments offered (§42). */
    private fun offered(train: TrainEntity, offerBlobs: Set<String>): Boolean {
        val hash = train.blobHash?.lowercase() ?: return false
        return offerBlobs.any { it.equals(hash, ignoreCase = true) }
    }

    /**
     * Everything the withdrawal needs, captured while the row still says it.
     *
     * An offer's blob on a train that was never shared with friends is left
     * out, sticker and all (review W P2-4): riders' offers and the claims
     * they became still fetch it. [inFlight] is the tier a PUBLISH_TRAIN
     * running at the tap is putting out, from its own payload, or null; see
     * [settle].
     */
    fun payload(
        trainId: String,
        train: TrainEntity?,
        withdrawalKind: Int? = null,
        offerBlobs: Set<String> = emptySet(),
        friendsTried: Boolean = false,
        inFlight: Visibility? = null,
    ): String = buildJsonObject {
        put("trainId", trainId)
        train?.visibility?.let { put("tier", it) }
        // Built from a row: the job acts on this alone (review A P2-1).
        if (train != null) {
            put(CAPTURED, true)
            train.publishedAt?.let { put(PUBLISHED_AT, it) }
        }
        val friends = wasFriendsShare(train, offerBlobs, friendsTried)
        if (friends) put("friends", true)
        train?.sharedWith?.takeIf { it.isNotBlank() }?.let { put(SHARED_WITH, it) }
        train?.blobHash?.let { put("blobHash", it) }
        put("withdrawalKind", withdrawalKind ?: train?.videoKind ?: 21)
        train?.videoEventId?.takeIf { EVENT_ID.matches(it) }?.let { put("videoEventId", it) }
        train?.videoKind?.let { put("videoKind", it) }
        inFlight?.let { put(IN_FLIGHT, it.name) }
        val borrowed = train != null && !friends && offered(train, offerBlobs)
        if (!borrowed) {
            clearBlobs(train).forEachIndexed { index, target ->
                put(if (index == 0) "clipBlobHash" else "stickerBlobHash", target.hash)
                target.server?.let { put(if (index == 0) "clipBlobServer" else "stickerBlobServer", it) }
            }
        }
    }.toString()

    /**
     * The payload with what the PUBLISH_TRAIN in flight at the tap wrote
     * folded in, or null when there is nothing to fold; [UnpublishPlan.settle]
     * for a train, run on the job's first run and saved on the job.
     */
    fun settle(payload: String?, live: TrainEntity?, offerBlobs: Set<String> = emptySet()): String? {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
        if (json[CAPTURED]?.jsonPrimitive?.content != "true") return null
        val tier = json[IN_FLIGHT]?.jsonPrimitive?.content ?: return null
        val fields = json.toMutableMap()
        fields.remove(IN_FLIGHT)
        if (live != null) {
            fields.remove(PUBLISHED_AT)
            live.publishedAt?.let { fields[PUBLISHED_AT] = JsonPrimitive(it) }
            if (fields["videoEventId"] == null) {
                live.videoEventId?.takeIf { EVENT_ID.matches(it) }?.let { id ->
                    fields["videoEventId"] = JsonPrimitive(id)
                    live.videoKind?.let { fields["videoKind"] = JsonPrimitive(it) }
                }
            }
            // A Friends publish in flight has been tried, so its key is its own.
            val friends = fields["friends"]?.jsonPrimitive?.content == "true" ||
                (tier == Visibility.FRIENDS.name && wasFriendsShare(live, offerBlobs, friendsTried = true))
            if (friends) {
                fields["friends"] = JsonPrimitive(true)
                if (fields["blobHash"] == null) live.blobHash?.let { fields["blobHash"] = JsonPrimitive(it) }
                UnpublishPlan.joinRecipients(
                    UnpublishPlan.recipients(fields[SHARED_WITH]?.jsonPrimitive?.content) +
                        UnpublishPlan.recipients(live.sharedWith),
                )?.let { fields[SHARED_WITH] = JsonPrimitive(it) }
            }
            if (fields["clipBlobHash"] == null && fields["stickerBlobHash"] == null && (friends || !offered(live, offerBlobs))) {
                clearBlobs(live).forEachIndexed { index, target ->
                    fields[if (index == 0) "clipBlobHash" else "stickerBlobHash"] = JsonPrimitive(target.hash)
                    target.server?.let {
                        fields[if (index == 0) "clipBlobServer" else "stickerBlobServer"] = JsonPrimitive(it)
                    }
                }
            }
        }
        return JsonObject(fields).toString()
    }

    /**
     * What a job overtaken by a newer publish ([rewrittenSince]) may name: the
     * payload's own video, never the row's, and not one a Public row still
     * carries; see [UnpublishPlan.staleTargets].
     */
    fun staleTargets(payload: String?, live: TrainEntity?): Pair<String?, Int?> {
        val (id, kind) = targets(payload, null)
        val carried = live?.visibility == Visibility.PUBLIC.name && id != null && id == live?.videoEventId
        return if (carried) null to null else id to kind
    }

    /** Clip and sticker targets, including encrypted Friends blobs. */
    fun clearBlobs(train: TrainEntity?): List<UnpublishPlan.BlobTarget> {
        if (train == null) return emptyList()
        return listOfNotNull(
            train.blobHash?.takeIf { EVENT_ID.matches(it) }
                ?.let { UnpublishPlan.BlobTarget(it, UnpublishPlan.blobServer(train.blobServer, train.blobUrl)) },
            train.stickerHash?.takeIf { EVENT_ID.matches(it) }
                ?.let { UnpublishPlan.BlobTarget(it, UnpublishPlan.blobServer(train.stickerServer, train.stickerUrl)) },
        ).distinctBy { it.hash }
    }

    /** The same, preferring the payload, for the job that runs after the row has moved on. */
    fun clearBlobs(payload: String?, train: TrainEntity?): List<UnpublishPlan.BlobTarget> {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        fun string(name: String): String? = json?.get(name)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val fromPayload = listOf(
            "clipBlobHash" to "clipBlobServer",
            "stickerBlobHash" to "stickerBlobServer",
        ).mapNotNull { (hashField, serverField) ->
            string(hashField)?.takeIf { EVENT_ID.matches(it) }
                ?.let { UnpublishPlan.BlobTarget(it, string(serverField)) }
        }
        if (json?.get(CAPTURED)?.jsonPrimitive?.content == "true") return fromPayload.distinctBy { it.hash }
        return fromPayload.ifEmpty { clearBlobs(train) }.distinctBy { it.hash }
    }

    /** The video's id and kind, preferring the payload over the row. */
    fun targets(payload: String?, train: TrainEntity?): Pair<String?, Int?> {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val id = json?.get("videoEventId")?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) }
            ?: train?.videoEventId?.takeIf { EVENT_ID.matches(it) }
        val kind = runCatching { json?.get("videoKind")?.jsonPrimitive?.int }.getOrNull() ?: train?.videoKind
        return id to kind
    }

    /**
     * The Friends withdrawal rumor, or null. A captured payload answers alone
     * (review A P2-1): the live row may be a newer Friends share by then, and
     * a withdrawal naming its blob would make every friend drop it.
     */
    fun friendWithdrawal(
        payload: String?,
        train: TrainEntity?,
        at: Long,
        offerBlobs: Set<String> = emptySet(),
        friendsTried: Boolean = false,
    ): dev.forgesworn.skative.protocol.UnsignedEvent? {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val captured = json?.get(CAPTURED)?.jsonPrimitive?.content == "true"
        val live = train.takeIf { !captured }
        val friends = json?.get("friends")?.jsonPrimitive?.content == "true" || wasFriendsShare(live, offerBlobs, friendsTried)
        val hash = json?.get("blobHash")?.jsonPrimitive?.content ?: live?.blobHash
        if (!friends || hash == null || !EVENT_ID.matches(hash)) return null
        val kind = runCatching { json?.get("withdrawalKind")?.jsonPrimitive?.int }.getOrNull() ?: live?.videoKind ?: 21
        return FriendTrains.withdrawal(hash, kind, at)
    }

    /** [UnpublishPlan.sharedWith] for a train: who its Friends share went to, as recorded then. */
    fun sharedWith(payload: String?, train: TrainEntity?): List<String> {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val said = UnpublishPlan.recipients(json?.get(SHARED_WITH)?.jsonPrimitive?.content)
        if (json?.get(CAPTURED)?.jsonPrimitive?.content == "true") return said
        return said.ifEmpty { UnpublishPlan.recipients(train?.sharedWith) }
    }

    /**
     * Whether a publish newer than this withdrawal has rewritten the train row
     * since it was captured, at a tier the rider still wants shared; see
     * [UnpublishPlan.rewrittenSince].
     */
    fun rewrittenSince(payload: String?, live: TrainEntity?): Boolean {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return false
        if (json[CAPTURED]?.jsonPrimitive?.content != "true") return false
        // Not settled yet: the publish in flight at the tap is this job's.
        if (json[IN_FLIGHT] != null) return false
        if (live == null) return false
        if (live.visibility == Visibility.PRIVATE.name) return false
        val liveVideo = live.videoEventId?.takeIf { EVENT_ID.matches(it) }
        if (liveVideo != null && liveVideo != json["videoEventId"]?.jsonPrimitive?.content) return true
        val at = live.publishedAt ?: return false
        return at != json[PUBLISHED_AT]?.jsonPrimitive?.longOrNull
    }

    /** The train id the job is about, whatever else the payload has lost. */
    fun trainId(payload: String?): String? {
        val json = payload?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        return json?.get("trainId")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    }

    /**
     * The NIP-09 request's tags.
     *
     * No `a` coordinate, unlike a claim's: a NIP-71 video is a regular event
     * and has no addressable form, so naming one would be a claim about the
     * network that is not true. `k` is listed only when there is a kind to
     * list, for the same reason.
     */
    fun tags(videoEventId: String?, videoKind: Int?): List<List<String>> = buildList {
        if (videoEventId == null) return@buildList
        add(listOf("e", videoEventId))
        videoKind?.let { add(listOf("k", it.toString())) }
    }
}
