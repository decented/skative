package dev.forgesworn.skative.protocol

/**
 * Every Nostr event kind Skative touches, in one place, matching the table in
 * decisions v0.2 section 6 and the additions of section 13.
 *
 * The individual builders re-export the one they own (`SkativeClaim.KIND` and
 * so on) so a call site reads naturally; this object is the cross-check that
 * two of them have not quietly been given the same number, which
 * [SkativeKindsTest] enforces.
 */
object SkativeKinds {
    /** NIP-01 text note, opt-in on Public clips (§56). */
    const val TEXT_NOTE = 1

    /** Skative claim, addressable. Checked against nip-drafts for collisions. */
    const val CLAIM = 30580

    /** Skative spot record, addressable: a park, a shop, a builder (decisions v0.2 sections 12 and 13). */
    const val SPOT = 30581

    /** NIP-32 label, used here to flag a spot as closed, outdated or wrong. */
    const val SPOT_FLAG = 1985

    /**
     * NIP-VA attestation.
     *
     * One kind carries several statements and the `type` tag tells them apart:
     * a vouch for a claim, an ownership claim on a spot, a verifier's word for
     * one, and the supporter badge. [VOUCH] and [SUPPORTER] are deliberate
     * aliases of this number rather than numbers of their own -- naming them
     * separately is what keeps a call site honest about which statement it
     * means, and the alias is what keeps them from drifting apart.
     */
    const val ATTESTATION = 31000

    /** NIP-VA attestation, used here for vouches. */
    const val VOUCH = ATTESTATION

    /** NIP-VA attestation, used here for the supporter badge (decisions v0.2 section 13). */
    const val SUPPORTER = ATTESTATION

    /** NIP-52 date-based calendar event: a jam on a Saturday, with no time of day meant. */
    const val EVENT_DATE = 31922

    /** NIP-52 time-based calendar event: a session from 18:00 to 20:00, an instant everywhere. */
    const val EVENT_TIME = 31923

    /** NIP-52 calendar event RSVP. */
    const val RSVP = 31925

    /**
     * A filmer's offer of somebody else's segment of a train, addressable
     * (decisions v0.2 section 15). Never published in the clear: it travels as
     * a NIP-59 rumor, and the kind is what the rider's inbox reads it by.
     */
    const val CLIP_OFFER = 30583

    /** The rider's answer to a [CLIP_OFFER], addressable, also gift-wrapped. */
    const val OFFER_ACCEPTED = 30584

    /**
     * A rider asking a brand to say they ride for it, addressable
     * (decisions v0.2 section 17).
     *
     * Never published in the clear: like [CLIP_OFFER] and [OFFER_ACCEPTED] it
     * travels as a NIP-59 rumor, because "will you sponsor me" is a private
     * question and a public one that goes unanswered is a public refusal.
     */
    const val SPONSOR_REQUEST = 30586

    /**
     * NIP-VA attestation, used here for a brand owner's word that a rider
     * rides for them (section 17).
     *
     * Another deliberate alias of [ATTESTATION], for [VOUCH]'s reason: the
     * statement is told apart by its `type` tag
     * (`dev.skative:sponsor`), never by its number, and naming it
     * separately is what keeps a call site honest about which it means.
     */
    const val SPONSOR = ATTESTATION

    /**
     * NIP-VA attestation, used here for a rider's own "I ride for X" (section
     * 17), which Skative never displays on its own.
     */
    const val RIDES_FOR = ATTESTATION

    /**
     * NIP-VA attestation, used here for a venue's "this event is off"
     * (decisions v0.2 §18i).
     *
     * Another deliberate alias of [ATTESTATION], for [VOUCH]'s reason: the
     * statement is told apart by its `type` tag (`dev.skative:cancelled`),
     * never by its number.
     */
    const val EVENT_CANCELLED = ATTESTATION

    // ---- the game of SKATE by post (decisions v0.2 section 19) ------------
    //
    // Kept in a block of their own, and added at the end rather than beside
    // the clip offer they are shaped after, because two numbers next to
    // 30586 were being taken the same week by different hands. Nothing else
    // in this object should reach into this block, and nothing in it should
    // reach out.

    /**
     * A challenge to a game of SKATE, addressable (decisions v0.2 section 19).
     *
     * Never published in the clear: like [CLIP_OFFER] it travels as a NIP-59
     * rumor to exactly one opponent, because section 19's first cut is Friends
     * tier only -- a child can play a friend they met in person and nothing
     * about it goes public.
     */
    const val SKATE_GAME = 30587

    /**
     * "Show me another angle": the one disagreement section 19 allows, and
     * the only shape it is allowed to take.
     *
     * MVP vouches are positive-only (section 2, item 4), so a rider who
     * doubts a move does not publish a negative attestation -- there is no
     * such kind and there is not going to be one. They ask, privately, for
     * another angle. This rumor is gift-wrapped to the opponent and is
     * published nowhere else, ever.
     */
    const val SKATE_ANGLE_REQUEST = 30588

    /**
     * "Left the game": the forfeit section 19 left out (§40, §35 session 3).
     *
     * Sent once, to the one opponent, when the rider deletes a game that is
     * still running -- so their app can close it ("Sam left the game")
     * rather than wait forever for a move that is never coming. In the
     * 30000-39999 range, so addressable like every other kind in this table
     * -- it carries a `d` tag ([GameLeft.toTags]) -- but nothing here relies
     * on that: it is gift-wrapped to one recipient and never published in
     * the clear, so there is nothing on a relay for a second copy to ever
     * replace.
     */
    const val SKATE_GAME_LEFT = 30589

    /**
     * A friend suggests a trick to try (§36b, §35 session 10).
     *
     * Gift-wrapped to the rider alone and published nowhere in the clear,
     * like the game kinds. An older app drops an unknown rumor kind
     * silently, so sending it to a friend on a build without it is safe.
     */
    const val TRICK_SUGGESTION = 30590

    /**
     * "I landed it": the rider's reply to a [TRICK_SUGGESTION], gift-wrapped
     * to the suggester alone (§36b). It carries no clip; the rider shares
     * clips as they always do.
     */
    const val SUGGESTION_LANDED = 30591

    /**
     * "Accept and share": the opponent's bag snapshot for one game played
     * as a random trick from both bags (§19a, §35 session 10 part 3).
     *
     * Gift-wrapped to the challenger alone and published nowhere in the
     * clear, like the game kinds; a snapshot for that game, never a
     * subscription. An older app drops the unknown kind and plays setter's
     * choice.
     */
    const val GAME_BAG = 30592

    /**
     * A YouTube tutorial link a rider saved against a trick variant and chose
     * to share with their Kin and Kith (§32, §35 session 11).
     *
     * Gift-wrapped to each friend and published nowhere in the clear. The same
     * kind, marked `deleted`, withdraws it.
     */
    const val TUTORIAL_LINK = 30593

    /**
     * A private abuse report, gift-wrapped to the author of the thing reported
     * and published nowhere in the clear (report abuse v1a, §35 session 13).
     * The same kind with status `withdrawn` takes it back.
     */
    const val PRIVATE_REPORT = 30594

    /**
     * "Ask for a second look": the reported rider asking a reporter to look
     * again, gift-wrapped to that reporter alone (report abuse v1a).
     */
    const val SECOND_LOOK = 30595

    /**
     * A tutorial video a rider uploaded and chose to share with their Kin and
     * Kith (§29a, §35 session 14). The video travels as an encrypted Blossom
     * blob, like a Friends clip; the rumor carries its key.
     *
     * Gift-wrapped to each friend and published nowhere in the clear. The same
     * kind, marked `deleted`, withdraws it. Its address, `30596:<author>:<d>`,
     * is the tutorial's only key.
     */
    const val TUTORIAL_VIDEO = 30596

    /**
     * "It worked for me": a rider's mark on a [TUTORIAL_VIDEO], gift-wrapped to
     * the tutorial's author alone and published nowhere in the clear
     * (§29b, §35 session 14). The same kind marked `deleted` takes it back.
     */
    const val TUTORIAL_WORKED = 30597

    /** A rendered part and its ordered trick chapters (§37 phase 4). */
    const val PART = 30598

    /** NIP-57 zap request: the payer's signed statement of what they are paying for. */
    const val ZAP_REQUEST = 9734

    /** NIP-57 zap receipt: the provider's witness that it was paid. The badge's proof. */
    const val ZAP_RECEIPT = 9735

    /** Evidence record. Roadmap; claims carry the file hash inline for now. */
    const val EVIDENCE = 30578

    /** Release announcement, verified against a pinned publisher key. */
    const val RELEASE = 30063

    /** NIP-46 remote signing. */
    const val NIP46 = 24133

    /** Blossom BUD-01 authorisation. */
    const val BLOSSOM_AUTH = 24242

    /** NIP-59 seal. */
    const val SEAL = 13

    /** NIP-59 gift wrap. */
    const val GIFT_WRAP = 1059

    /** NIP-09 deletion request: what "withdraw" actually sends. */
    const val DELETION = 5
}
