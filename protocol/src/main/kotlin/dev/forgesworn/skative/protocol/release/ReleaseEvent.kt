package dev.forgesworn.skative.protocol.release

import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.hexEquals
import java.net.URI

private val HEX64 = Regex("^[0-9a-f]{64}$")
private val DECIMAL = Regex("^[0-9]+$")
private val CANONICAL_BLOSSOM_PATH = Regex("^/([0-9a-f]{64})(\\.[A-Za-z0-9]{1,8})?$")

/**
 * A verified, well-formed kind-30063 release announcement — the adapted form
 * [ReleaseEvent.parse] hands back once an event has cleared every check.
 * `size` is bytes, `createdAt` is the event's own `created_at` (informational
 * only: there is deliberately no freshness window here, matching Vitark
 * Train's `release_event.dart` — downgrade safety is entirely the caller's
 * strictly-greater `versionCode` comparison).
 */
data class Release(
    val version: String,
    val versionCode: Int,
    val sha256: String,
    val size: Long,
    val cert: String,
    val urls: List<String>,
    val notes: String,
    val createdAt: Long,
)

/**
 * Authenticates and adapts kind-30063 "software release" Nostr events for
 * Skative's in-app update check (docs/decisions-v0.2.md §8). Ported from
 * Vitark Train's `lib/updates/release_event.dart`
 * (`releaseFromEvent`/`latestRelease`).
 */
object ReleaseEvent {

    /**
     * Authenticates [event] against [channel] and [trustedPubkeyHex] and, if
     * every check passes, adapts it into a [Release]. Returns null on ANY
     * problem — wrong kind, wrong `d` tag, a bad event id or signature, an
     * untrusted signer, or a malformed/missing tag — and NEVER throws. The
     * caller renders a null as "couldn't verify", never as "behind".
     *
     * Check order: kind -> `d` tag -> event id/signature -> pinned pubkey ->
     * tag shapes (mirrors the Dart original).
     */
    fun parse(event: NostrEvent, channel: String, trustedPubkeyHex: String): Release? = try {
        if (event.kind != ReleaseTrust.RELEASE_KIND) {
            null
        } else if (event.tagValue("d") != channel) {
            null
        } else if (!Events.verify(event)) {
            null
        } else if (!event.pubkey.hexEquals(trustedPubkeyHex)) {
            null
        } else {
            adapt(event)
        }
    } catch (_: Exception) {
        null
    }

    /** The best-verified announcement among [releases]: highest [Release.versionCode] wins. */
    fun pickLatest(releases: List<Release>): Release? = releases.maxByOrNull { it.versionCode }

    private fun adapt(event: NostrEvent): Release? {
        val version = event.tagValue("version")
        if (version.isNullOrEmpty()) return null

        val versionCodeRaw = event.tagValue("version_code") ?: return null
        if (!DECIMAL.matches(versionCodeRaw)) return null
        val versionCode = versionCodeRaw.toIntOrNull() ?: return null
        if (versionCode <= 0) return null

        val sha256 = event.tagValue("x") ?: return null
        if (!HEX64.matches(sha256)) return null

        val sizeRaw = event.tagValue("size") ?: return null
        if (!DECIMAL.matches(sizeRaw)) return null
        val size = sizeRaw.toLongOrNull() ?: return null
        if (size <= 0) return null

        val cert = event.tagValue("cert") ?: return null
        if (!HEX64.matches(cert)) return null

        val urls = event.tags.filter { it.size >= 2 && it[0] == "url" }.map { it[1] }
        if (urls.isEmpty() || urls.any { !isCanonicalBlossomUrl(it, sha256) }) return null

        return Release(
            version = version,
            versionCode = versionCode,
            sha256 = sha256,
            size = size,
            cert = cert,
            urls = urls,
            notes = event.content,
            createdAt = event.createdAt,
        )
    }
}

/**
 * Is [url] the blob's canonical Blossom address for [sha256] —
 * `https://host/<sha>` or `https://host/<sha>.<ext>` (BUD-01), with no query
 * string, fragment or embedded credentials? That is the one address a
 * Blossom server promises to keep serving; a CDN redirect target is not.
 * Mirrors `isCanonicalBlossomUrl` in both `release-helpers.mjs` and Vitark
 * Train's `release_trust.dart`.
 */
internal fun isCanonicalBlossomUrl(url: String, sha256: String): Boolean {
    if (!HEX64.matches(sha256)) return false
    val uri = try {
        URI(url)
    } catch (_: Exception) {
        return false
    }
    if (uri.scheme != "https") return false
    if (!uri.rawUserInfo.isNullOrEmpty()) return false
    if (!uri.rawQuery.isNullOrEmpty()) return false
    if (!uri.rawFragment.isNullOrEmpty()) return false
    val path = uri.rawPath ?: return false
    val match = CANONICAL_BLOSSOM_PATH.find(path) ?: return false
    return match.groupValues[1] == sha256
}
