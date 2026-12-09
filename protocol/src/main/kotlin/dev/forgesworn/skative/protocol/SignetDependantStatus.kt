package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Signet's per-dependant status record, read from Skative's side.
 *
 * My Signet publishes a replaceable kind 30078 with `d` = [D_TAG], addressed
 * to the child device's NIP-46 transport pubkey with a `p` tag and encrypted
 * to it with NIP-44. The author is the guardian's per-dependant endpoint key:
 * the same key the `bunker://` pairing named, so Skative already has both
 * halves it needs to read this without any new pairing, new permission or new
 * scope.
 *
 * Skative uses exactly one field of it. Decisions v0.2 §14: a Signet identity
 * that is a dependant keeps the open feed off unless the guardian's autonomy
 * stage is `full-autonomy`. Everything else in the payload -- the timestamp,
 * the guardian's name -- is here so the Settings row can say who is managing
 * it and when that last changed.
 *
 * Nothing here throws and nothing here is authoritative about permission in
 * the security sense: a rider who never pairs with Signet is simply not a
 * dependant. This is a *courtesy* gate that honours what a guardian set, not
 * a lock -- see [FeedGate].
 */
object SignetDependantStatus {

    /**
     * NIP-78 application-specific data. Not a Skative kind and not Skative's
     * to allocate, so it is declared here rather than in [SkativeKinds].
     */
    const val KIND: Int = 30078

    /** The `d` tag Signet identifies this record with. */
    const val D_TAG: String = "signet:dependant-status"

    /** The only payload version this build understands. */
    const val SCHEMA_VERSION: Int = 1

    /** How long a guardian's display name may be once cleaned up. */
    private const val MAX_GUARDIAN_NAME = 64

    /** How long a stage token kept for a future build may be. */
    private const val MAX_STAGE_TOKEN = 64

    /**
     * The autonomy stages Signet's guardian UI offers, plus a sentinel.
     *
     * [UNKNOWN] is the forward-compatibility escape hatch: Signet may add a
     * stage after this build ships, and a stage token we cannot read must not
     * be mistaken for permission. It is deliberately *not* an absent value --
     * "the guardian set something we do not understand" is a different fact
     * from "there is no guardian", and only the first should grey the toggle
     * out with an explanation.
     */
    enum class Stage(val token: String) {
        /** The guardian signs everything for them. */
        FULL_CONTROL("full-control"),

        /** They request, the guardian approves each time. */
        REQUEST_APPROVE("request-approve"),

        /** They sign freely; the guardian is notified. */
        AUTONOMOUS_ALERTS("autonomous-alerts"),

        /** They sign freely; there is an audit log only. */
        AUTONOMOUS_LOGGING("autonomous-logging"),

        /** No restrictions. The only stage that opens the feed. */
        FULL_AUTONOMY("full-autonomy"),

        /** A stage token this build does not recognise. */
        UNKNOWN(""),
        ;

        companion object {
            /** Never null: an unrecognised or absent token is [UNKNOWN]. */
            fun fromToken(token: String?): Stage =
                entries.firstOrNull { it.token.isNotEmpty() && it.token.equals(token, ignoreCase = true) } ?: UNKNOWN
        }
    }

    /** A decrypted status record. */
    data class Status(
        val stage: Stage,
        /**
         * The stage token exactly as the guardian published it.
         *
         * Kept beside [stage] because [Stage.UNKNOWN] flattens every token
         * this build does not recognise to the same empty string, and a cache
         * that wrote that would lose the guardian's actual answer for the next
         * build -- which is the one that would understand it.
         */
        val rawStage: String,
        /** Unix seconds: when the stage changed on the guardian's device. */
        val updatedAt: Long,
        /** The guardian's display name, when they chose to share it. */
        val guardianName: String? = null,
        /** The endpoint key that published it: the bunker Skative is paired to. */
        val guardianPubkey: String,
        /** The event's own `created_at`, for picking the newest of several. */
        val createdAt: Long,
        /**
         * The event's id, kept so a replay of the record already believed is
         * recognised, even across a restart. Null for a synthesised status.
         */
        val eventId: String? = null,
    )

    /**
     * The subscription for this device's status record.
     *
     * `#p` is what makes it *this device's*: one guardian publishes one of
     * these per dependant, all with the same `d`. [guardianPubkey] pins the
     * author at the relay; [parse] pins it again on the way in, because a
     * relay is not obliged to honour a filter and this one decides what a
     * child sees.
     */
    fun filter(transportPubkey: String, guardianPubkey: String? = null, limit: Int = 1): Filter = Filter(
        kinds = listOf(KIND),
        authors = guardianPubkey?.let { listOf(it.normaliseHex()) },
        tags = mapOf(
            "d" to listOf(D_TAG),
            "p" to listOf(transportPubkey.normaliseHex()),
        ),
        limit = limit,
    )

    /**
     * Reads a status record with this device's transport signer.
     *
     * Returns null for anything that is not a well-formed, current-version
     * record addressed to [transport], decryptable by it, **and written by
     * [guardianPubkey]** -- the endpoint key the NIP-46 pairing named. Every
     * null is the same answer to the caller: we do not know this rider's
     * stage. For a Signet identity that is the closed direction, because
     * [FeedGate] treats an unknown stage as managed rather than as free.
     *
     * [guardianPubkey] is deliberately a required argument with no default. A
     * caller that has not got one has nothing to trust, and having to write
     * `null` is how it finds that out.
     */
    suspend fun parse(event: NostrEvent, transport: Signer, guardianPubkey: String?): Status? {
        if (event.kind != KIND) return null
        if (event.tagValue("d") != D_TAG) return null
        val addressee = event.tagValue("p") ?: return null
        if (!addressee.hexEquals(transport.pubkeyHex)) return null
        // Neither the `p` tag nor the NIP-44 conversation says who wrote this.
        // Both are symmetric: anyone who knows this device's transport pubkey
        // can address a record to it and encrypt one to it. Only the endpoint
        // key the pairing named makes it the guardian's, so a pairing that
        // never learned that key (a nostrconnect:// handshake that did not
        // report it) has no record it may trust at all.
        if (guardianPubkey == null) return null
        if (!event.pubkey.hexEquals(guardianPubkey)) return null

        val plaintext = try {
            transport.nip44Decrypt(event.pubkey, event.content)
        } catch (_: Exception) {
            return null
        }
        val payload = parsePayload(plaintext) ?: return null
        return Status(
            stage = Stage.fromToken(payload.rawStage),
            rawStage = payload.rawStage,
            updatedAt = payload.updatedAt,
            guardianName = payload.guardianName,
            guardianPubkey = event.pubkey.normaliseHex(),
            createdAt = event.createdAt,
            eventId = event.id,
        )
    }

    /**
     * Whether the open feed may be shown to a dependant at this stage.
     *
     * Only `full-autonomy`, per decisions v0.2 §14. A null stage -- no record,
     * an unreadable one, or one that has not arrived yet -- is not permission
     * either, and for a Signet identity [FeedGate] treats it as managed.
     */
    fun feedAllowed(stage: Stage?): Boolean = stage == Stage.FULL_AUTONOMY

    /**
     * Whether a coach's contact link may be put in front of a dependant
     * (decisions v0.2 §21c).
     *
     * The same stage as [feedAllowed], and stated separately rather than
     * called by the same name, because the two are different promises that
     * happen to have the same answer today: one is about strangers' clips, and
     * this is about a child being handed a way to contact an adult. If either
     * ever moves, it should be able to move alone.
     *
     * §21c's other half is not here because it is not a rule about a stage:
     * "a coach never learns who is a child" is enforced by there being no
     * channel at all -- the link goes out of the app to the coach's own site,
     * and Skative sends nobody anything.
     */
    fun contactAllowed(stage: Stage?): Boolean = stage == Stage.FULL_AUTONOMY

    /**
     * Whether this identity's answer to an event may be **published**
     * (decisions v0.2 §21c).
     *
     * §21c's own sentence, and it is flat: "a child's RSVP is never
     * published". An RSVP is a signed, public statement that a named person
     * intends to be at a named place at a named time, which is the one thing
     * about a child that must not go on a relay -- so the answer is kept on
     * their own phone and nothing leaves.
     *
     * Stated separately from [contactAllowed] and [feedAllowed] for the same
     * reason those two are stated separately from each other: three different
     * promises that happen to have the same answer today, and any of them
     * should be able to move without dragging the others.
     */
    fun rsvpAllowed(stage: Stage?): Boolean = stage == Stage.FULL_AUTONOMY

    /**
     * Whether this identity may share a clip **Public** (decisions v0.2 §4).
     *
     * §4's own sentence, and it is the broadest of the four: "Child accounts
     * are those whose Signet identity is a dependant. The app treats any
     * Signet-derived identity as private-by-default with Public disabled until
     * the guardian enables it in Signet."
     *
     * Public is the one tier that cannot be taken back. The clip goes up in
     * the clear -- a child's face, at a named park, on a date -- readable by
     * anybody with the url, and an unpublish is a request relays are entitled
     * to ignore and copies are not bound by at all. Private and Friends are
     * untouched: a dependant keeps their own scrapbook and may still send a
     * clip to the friends they scanned in person, which is the whole point of
     * the tier.
     *
     * Stated separately from [feedAllowed], [contactAllowed] and
     * [rsvpAllowed] for the reason those three are stated separately from each
     * other: four different promises that happen to have the same answer
     * today, and any of them should be able to move alone.
     */
    fun publicSharingAllowed(stage: Stage?): Boolean = stage == Stage.FULL_AUTONOMY

    /**
     * How much a stage opens, least first: the one ordering of stages by
     * restrictiveness. `full-control` is the tightest, `full-autonomy` the
     * loosest, and [Stage.UNKNOWN] ranks with `full-control` because an
     * unknown stage is read as closed everywhere.
     */
    fun permissiveness(stage: Stage): Int = when (stage) {
        Stage.UNKNOWN, Stage.FULL_CONTROL -> 0
        Stage.REQUEST_APPROVE -> 1
        Stage.AUTONOMOUS_ALERTS -> 2
        Stage.AUTONOMOUS_LOGGING -> 3
        Stage.FULL_AUTONOMY -> 4
    }

    private val JSON = Json { ignoreUnknownKeys = true }

    /**
     * `{v, stage, updatedAt, guardianName?}`, shape-checked the way Signet's
     * own reader checks it: a version that is not [SCHEMA_VERSION] and a
     * non-positive `updatedAt` both mean the record is not one this build can
     * trust, so the whole thing is discarded. An unrecognised *stage* is the
     * one exception -- that is the field designed to grow.
     */
    private data class Payload(val rawStage: String, val updatedAt: Long, val guardianName: String?)

    private fun parsePayload(raw: String): Payload? = try {
        val obj = JSON.parseToJsonElement(raw) as? JsonObject
        val version = obj?.get("v")?.jsonPrimitive?.longOrNull
        val updatedAt = obj?.get("updatedAt")?.jsonPrimitive?.longOrNull
        val stageToken = obj?.get("stage")?.jsonPrimitive?.contentOrNull
        if (version != SCHEMA_VERSION.toLong() || updatedAt == null || updatedAt <= 0 || stageToken == null) {
            null
        } else {
            Payload(
                // The token is carried through raw as well as resolved, so a
                // stage this build does not know survives the cache intact.
                rawStage = stageToken.take(MAX_STAGE_TOKEN),
                updatedAt = updatedAt,
                guardianName = cleanGuardianName(obj["guardianName"]?.jsonPrimitive?.contentOrNull),
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * The guardian's name is rendered in Skative's own UI, so it is stripped
     * of control and bidi characters and capped -- the same policy Signet
     * applies at the other end. A name that cleans away to nothing is absent
     * rather than empty.
     */
    private fun cleanGuardianName(raw: String?): String? = raw
        ?.replace(CONTROL_AND_BIDI, "")
        ?.take(MAX_GUARDIAN_NAME)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    private val CONTROL_AND_BIDI =
        Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u2028-\\u202e\\u2066-\\u2069]")
}
