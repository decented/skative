package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.ClipOffer

/**
 * Where an offer sitting in the rider's inbox has got to (decisions-v0.2 §15).
 *
 * Only three, and only one of them is a decision the rider made. An offer that
 * lapses is not marked: [ClipOffer.hasExpired] is a comparison against the
 * rumor's own `created_at`, so an offer that went stale while the app was shut
 * is already invisible the next time the inbox is read, without anything
 * having had to run.
 */
enum class ClipOfferState {
    /** Arrived, unanswered, and not yet 30 days old. */
    PENDING,

    /** The rider took it: a claim of theirs exists and the filmer has been told. */
    ACCEPTED,

    /** The rider said no. The key material is dropped; the filmer is told nothing. */
    DECLINED,
    ;

    companion object {
        fun fromStored(value: String): ClipOfferState = entries.firstOrNull { it.name == value } ?: PENDING
    }
}

/**
 * One offer as the inbox shows it.
 *
 * The row rather than the [ClipOffer] because the inbox needs what only this
 * device knows -- when it arrived, whether the sticker has been fetched, what
 * the rider did about it -- alongside what the filmer said.
 */
data class InboxOffer(
    val id: String,
    val filmerPubkey: String,
    val sport: String,
    val trickId: String,
    val contextId: String?,
    val modifierIds: List<String>,
    val label: String?,
    val performed: String?,
    val spotId: String?,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    val blobHash: String,
    val blobUrl: String?,
    val imageUrl: String?,
    /** The sticker blob's own sha256, when the filmer sent one. */
    val imageHash: String? = null,
    val contentKeyHex: String?,
    val chunkSize: Int?,
    val caption: String,
    /** How the filmer tagged the segment (§20a): what the accepted claim becomes. */
    val outcome: Outcome = Outcome.LANDED,
    val state: ClipOfferState,
    /** Seconds since the epoch, from the rumor. */
    val createdAt: Long,
    val claimId: String?,
    val stickerPath: String?,
) {
    val durationMs: Long get() = endMs - startMs

    /** When this offer stops being answerable: §15's 30 days from the rumor. */
    val expiresAt: Long get() = ClipOffer.expiresAt(createdAt)

    fun hasExpired(nowSeconds: Long): Boolean = ClipOffer.hasExpired(createdAt, nowSeconds)

    /** How long the rider has left, in whole days, floored at zero. */
    fun daysLeft(nowSeconds: Long): Int =
        ((expiresAt - nowSeconds).coerceAtLeast(0) / SECONDS_PER_DAY).toInt()

    private companion object {
        const val SECONDS_PER_DAY = 24L * 60 * 60
    }
}

/**
 * Which offers the inbox shows (decisions-v0.2 §15: "expired offers are
 * hidden").
 *
 * Pure, so the rule is readable without a database: unanswered, and inside the
 * 30 days. An answered offer leaves the inbox rather than turning into a
 * greyed row -- the rider's Bag is where an accepted clip lives, and a decline
 * is meant to be the end of it.
 */
object OfferInbox {
    fun visible(offers: List<InboxOffer>, nowSeconds: Long): List<InboxOffer> =
        offers.filter { it.state == ClipOfferState.PENDING && !it.hasExpired(nowSeconds) }
            .sortedByDescending { it.createdAt }
}

/**
 * Which sport an offer is for, if this build has one (decisions-v0.2 §15).
 *
 * The wire calls a sport by name and the name is chosen by whoever sent the
 * offer -- :protocol keeps it an opaque string on purpose, because a NIP has
 * no business knowing what Skative's catalogue contains. So the sport is
 * resolved here, at the boundary, and an offer naming a sport with no
 * catalogue behind it is refused at ingest rather than stored: it can never
 * become a claim, and keeping it only moves the failure to the moment the
 * rider taps Accept.
 */
object OfferSport {
    fun of(offer: ClipOffer): Sport? = Sport.fromIdOrNull(offer.sport)
}

fun ClipOfferEntity.toInboxOffer(): InboxOffer = InboxOffer(
    id = id,
    filmerPubkey = filmerPubkey,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds.split(",").filter { it.isNotBlank() },
    label = label,
    performed = performed,
    spotId = spotId,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    blobHash = blobHash,
    blobUrl = blobUrl,
    imageUrl = imageUrl,
    imageHash = imageHash,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    caption = caption,
    // The wire's word, read through the same fallback every cached remote
    // outcome uses: an offer naming an outcome this build has never heard of
    // is landed rather than a crash in the inbox.
    outcome = ClaimMapping.localOutcome(ClaimOutcome.fromTag(outcome) ?: ClaimOutcome.LANDED),
    state = ClipOfferState.fromStored(state),
    createdAt = createdAt,
    claimId = claimId,
    stickerPath = stickerPath,
)
