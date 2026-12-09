package dev.forgesworn.skative.protocol

/**
 * The compiled-in identity of the Skative project itself: the key that issues
 * supporter badges, and the Lightning address that receives the zaps behind
 * them (decisions v0.2 §13, §13a).
 *
 * A **third** pinned key, separate from the release key
 * ([dev.forgesworn.skative.protocol.release.ReleaseTrust]) and from the
 * verifier keys ([SkativeVerifiers]), and deliberately so: the key that says
 * "this APK is genuine" and the key that says "this shop chipped in" answer
 * different questions, and one key answering both would mean a leak of the
 * quiet one compromised the loud one.
 *
 * Both values ship as placeholders. 64 zeros can never verify a Schnorr
 * signature, so no attestation is ever accepted while the pubkey is unset, and
 * the Support screen says "Support isn't set up yet" rather than showing a
 * QR nobody can pay. Filling them in is a deliberate ceremony -- see
 * `docs/RELEASING.md`, "The project key and the Lightning address" -- committed
 * like any other code change.
 *
 * Note what is *not* here: any server. §13a is explicit that the project runs
 * none. The Lightning address belongs to whatever provider the owner chose, the
 * receipt is signed by that provider, and anybody can check a badge without
 * asking Skative anything.
 */
object SkativeProject {

    /**
     * The project's own pubkey: the issuer of supporter attestations
     * (kind 31000, `dev.skative:supporter`) and the recipient of the zaps
     * (kind 9735, `p`) that prove them.
     *
     * Placeholder until the ceremony; see [isConfigured].
     */
    const val PROJECT_PUBKEY_HEX: String =
        "0000000000000000000000000000000000000000000000000000000000000000"

    /**
     * Where a zap actually goes: the `lud16` on the project's profile.
     *
     * A Lightning address (`name@domain`) rather than a raw LNURL, because it
     * is the form a human can read off a screen and type into any wallet --
     * which is the fallback the Support screen leans on when the LNURL round
     * trip fails. The app does not depend on which provider it is: §13a leaves
     * that to the owner, and the receipt's signer is the provider whoever it
     * turns out to be.
     */
    const val LIGHTNING_ADDRESS: String = "support@skative.invalid"

    /**
     * The placeholder Lightning address, for telling "unset" from "set".
     *
     * `.invalid` is reserved by RFC 2606 and can never resolve, so a build
     * that shipped with this in place cannot accidentally send anybody's money
     * somewhere real.
     */
    private const val PLACEHOLDER_ADDRESS: String = "support@skative.invalid"

    /**
     * Whether support is set up at all.
     *
     * Both halves have to be real: a pubkey with no address means a badge
     * nobody can earn, and an address with no pubkey means a payment no
     * receipt can be bound to. Everything that touches support checks this
     * first and fails quiet -- §13's "no freemium, no advertising" cuts both
     * ways, and an unconfigured build must not nag.
     */
    val isConfigured: Boolean
        get() = PROJECT_PUBKEY_HEX.any { it != '0' } &&
            LIGHTNING_ADDRESS.isNotBlank() &&
            LIGHTNING_ADDRESS != PLACEHOLDER_ADDRESS

    /** Whether [pubkey] is the project key. Case-insensitive, like every hex comparison here. */
    fun isProjectKey(pubkey: String?): Boolean =
        isConfigured && pubkey != null && pubkey.hexEquals(PROJECT_PUBKEY_HEX)

    /** The `lightning:` URI a wallet app understands, for the QR and the intent. */
    fun lightningUri(address: String = LIGHTNING_ADDRESS): String = "lightning:$address"
}
