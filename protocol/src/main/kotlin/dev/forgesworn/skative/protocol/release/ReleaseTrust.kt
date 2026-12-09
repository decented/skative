package dev.forgesworn.skative.protocol.release

/**
 * The compiled-in trust anchor for Skative's Nostr-delivered update channel
 * (docs/decisions-v0.2.md §8, `tools/release/README.md`).
 *
 * Rotating [RELEASE_PUBKEY_HEX] means shipping a new APK to every device —
 * it is a deliberate, disruptive ceremony, never an accidental side effect.
 * The matching secret key lives only at `~/.skative-release/release-key.hex`
 * on the machine that runs `tools/release/publish-release.mjs`, and never in
 * this repo.
 */
object ReleaseTrust {

    /** Zapstore's "software release" kind — an external convention this app did not allocate. */
    const val RELEASE_KIND: Int = 30063

    /** The `d` tag identifying Skative's Android APK release channel. */
    const val RELEASE_CHANNEL: String = "skative-android-apk"

    /**
     * Deliberately wider than any one relay, so a device can learn it is out
     * of date even when one release relay is down.
     */
    val RELEASE_RELAYS: List<String> = listOf(
        "wss://relay.trotters.cc",
        "wss://relay.damus.io",
        "wss://nos.lol",
    )

    /**
     * The release announcement key, minted 2026-09-08 by
     * `tools/release/publish-release.mjs` on its first run
     * (`tools/release/README.md`, "One-time key ceremony"). Its npub is
     * `npub1u7cmynzt2qucqrf0alhsukdx6z3hvrlzlp7m7ps0jdk9vn2a0f6sgcc3ck`,
     * recorded in the README so a rider can check who announces a build.
     *
     * Were this ever the all-zero placeholder again, [isConfigured] would be
     * false and the update checker would report "not configured" instead of
     * calling a placeholder key trusted: 64 zeros can never verify a real
     * Schnorr signature.
     */
    const val RELEASE_PUBKEY_HEX: String =
        "e7b1b24c4b5039800d2fefef0e59a6d0a3760fe2f87dbf060f936c564d5d7a75"

    /** False while [RELEASE_PUBKEY_HEX] is still the all-zero placeholder. */
    val isConfigured: Boolean
        get() = RELEASE_PUBKEY_HEX.any { it != '0' }
}
