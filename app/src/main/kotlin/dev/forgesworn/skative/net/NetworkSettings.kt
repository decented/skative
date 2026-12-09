package dev.forgesworn.skative.net

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.forgesworn.skative.protocol.BlossomAuth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.networkDataStore by preferencesDataStore(name = "skative_network")

/**
 * Stored in [NetworkSettings.Keys.RELAYS] when the rider has deliberately
 * emptied the relay list (review round 6, P2). Never a valid relay --
 * [NetworkSettings.setRelays] only ever keeps `wss://` or `ws://` URLs -- so
 * it can never collide with one a rider adds, and it is what lets "no
 * relays" be a state the datastore holds rather than one indistinguishable
 * from "never configured".
 */
private const val EMPTY_RELAYS_MARKER = "skative:no-relays"

/**
 * What [NetworkSettings.relays] reads a stored value as (review round 6,
 * P2): absent means defaults, but only because nothing has been saved yet
 * -- not because the rider emptied the list, which now saves
 * [EMPTY_RELAYS_MARKER] rather than removing the key.
 *
 * Pure and separate from the datastore-backed flow, on purpose: a real
 * `preferencesDataStore` is a singleton for the life of the process (that
 * is the whole point of the delegate), so it is shared by every test that
 * touches this file's storage in one JVM fork and cannot honestly answer
 * "what does an untouched store read as" once anything else has written to
 * it. This is the part of the fix that can.
 */
internal fun relaysFrom(stored: Set<String>?): List<String> = when {
    stored == null -> RelayPool.DEFAULT_RELAYS
    stored == setOf(EMPTY_RELAYS_MARKER) -> emptyList()
    else -> stored.sorted()
}

/**
 * The relay list and the Blossom server, both configurable per decisions v0.2
 * sections 7 and 8. Defaults are the ones in the decisions doc.
 *
 * A stored set is unordered, so the relay order is not preserved -- which does
 * not matter: the pool talks to all of them at once and merges the answers.
 */
class NetworkSettings(private val context: Context) {

    private object Keys {
        val RELAYS = stringSetPreferencesKey("relays")
        val BLOSSOM = stringPreferencesKey("blossom_server")
        val MAP_STYLE = stringPreferencesKey("map_style_url")
    }

    val relays: Flow<List<String>> = context.networkDataStore.data.map { prefs -> relaysFrom(prefs[Keys.RELAYS]) }

    val blossomServer: Flow<String> = context.networkDataStore.data.map { prefs ->
        prefs[Keys.BLOSSOM] ?: DEFAULT_BLOSSOM_SERVER
    }

    /**
     * The vector style the Events map draws (decisions-v0.2 §18d).
     *
     * A setting rather than a constant because it is a **third-party server**:
     * opening the map tells whoever serves the tiles roughly where the rider
     * is looking, and a rider who would rather that were somebody else -- or
     * nobody -- must be able to say so. Nothing else in the app touches it.
     */
    val mapStyleUrl: Flow<String> = context.networkDataStore.data.map { prefs ->
        prefs[Keys.MAP_STYLE]?.takeIf { it.isNotBlank() } ?: DEFAULT_MAP_STYLE_URL
    }

    /**
     * Blank, or anything that is not `https://`, puts the default back.
     *
     * Checked here rather than only in the Settings field, exactly as
     * [setRelays] refuses a URL that is not a relay's: a stored setting the
     * app can never load leaves a rider with a blank map and no way to tell
     * that the value is the reason.
     */
    suspend fun setMapStyleUrl(url: String) {
        val cleaned = url.trim().takeIf { it.startsWith(HTTPS) && it.length > HTTPS.length }
        context.networkDataStore.edit { prefs ->
            if (cleaned == null) prefs.remove(Keys.MAP_STYLE) else prefs[Keys.MAP_STYLE] = cleaned
        }
    }

    suspend fun setRelays(urls: List<String>) {
        val cleaned = urls.map { it.trim() }
            .filter { it.startsWith("wss://") || it.startsWith("ws://") }
            .map(RelayPool::normaliseRelayUrl)
            .distinct()
        context.networkDataStore.edit { prefs ->
            // An explicit empty list is stored as the marker, not removed:
            // removing the key is what "never configured" looks like, and
            // [relays] reads that back as the defaults (review round 6, P2).
            prefs[Keys.RELAYS] = if (cleaned.isEmpty()) setOf(EMPTY_RELAYS_MARKER) else cleaned.toSet()
        }
    }

    companion object {
        /**
         * Where blobs go by default.
         *
         * The same value as [BlossomAuth.DEFAULT_SERVER], kept here because
         * this is the one the app reads. Not blossom.primal.net, which
         * decisions v0.2 section 7 originally named: that server sniffs the
         * bytes it is given and answers `415 unsupported media type
         * application/octet-stream` for anything it cannot identify. A Friends
         * clip is AES-GCM ciphertext with no file signature at all, so that
         * server cannot host the Friends tier -- verified against the live
         * server, not guessed. This one takes it.
         *
         * The setting exists so this moves to blossom.signet.you when it is up.
         */
        const val DEFAULT_BLOSSOM_SERVER: String = "https://nostr.download"

        /**
         * OpenFreeMap's Liberty style: free, no key, and its attribution is
         * drawn by the library rather than by us (§18d).
         *
         * The default and not a requirement -- any MapLibre style URL works,
         * including one on a rider's own machine.
         */
        const val DEFAULT_MAP_STYLE_URL: String = "https://tiles.openfreemap.org/styles/liberty"

        private const val HTTPS = "https://"
    }

    /**
     * Where blobs go, refusing anything [blossomServerProblem] objects to;
     * blank puts the default back. False, and nothing stored, on a refusal.
     *
     * [setRelays] checks the scheme and [setMapStyleUrl] requires https; this
     * took any string at all. A typo -- a missing scheme, a pasted host --
     * became a setting every upload then failed against, silently and for
     * ever, with nothing on the screen to say the value was the reason.
     *
     * https, except that plain http is allowed for a server on the rider's
     * own machine or network (review 0.5.2): a self-hosted Blossom server is
     * a legitimate thing to point this at, but over the internet the bytes
     * and the signed upload token must not travel in the clear.
     */
    suspend fun setBlossomServer(url: String): Boolean {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned.isNotEmpty() && blossomServerProblem(cleaned) != null) return false
        context.networkDataStore.edit { prefs ->
            if (cleaned.isEmpty()) prefs.remove(Keys.BLOSSOM) else prefs[Keys.BLOSSOM] = cleaned
        }
        return true
    }
}

/**
 * Why [url] cannot be a Blossom server, in words for the Settings field, or
 * null when it can (review 0.5.2). https anywhere; plain http only to
 * localhost, 127.0.0.0/8, ::1, a private LAN address (10/8, 172.16/12,
 * 192.168/16) or a `.local` name.
 */
internal fun blossomServerProblem(url: String): String? {
    val trimmed = url.trim()
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    val host = uri?.host?.takeIf { it.isNotBlank() }
    if (host == null || (scheme != "https" && scheme != "http")) {
        return "Enter the server's full address, starting with https://"
    }
    if (scheme == "http" && !isLocalNetworkHost(host)) {
        return "Use https://. Plain http is only allowed for a server on this phone or your own network " +
            "(localhost, 10.x, 172.16-31.x, 192.168.x or a .local name)."
    }
    return null
}

/** Whether [host] is this device or a private LAN address, where plain http stays off the internet. */
internal fun isLocalNetworkHost(host: String): Boolean {
    val name = host.lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
    if (name == "localhost" || name == "::1" || name.endsWith(".local")) return true
    val octets = name.split('.')
    if (octets.size != 4) return false
    val n = octets.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && part.length <= 3 } ?: return false }
    return n[0] == 127 || n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
}
