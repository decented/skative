package dev.forgesworn.skative.social

import dev.forgesworn.skative.net.BoundedBody
import dev.forgesworn.skative.protocol.Nip05
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** What a NIP-05 lookup came back with. */
sealed interface Nip05Result {
    data class Resolved(
        val identifier: String,
        val pubkey: String,
        val relays: List<String> = emptyList(),
    ) : Nip05Result

    /** The document loaded but does not claim that name. */
    data object NotFound : Nip05Result

    /** Not a NIP-05 identifier at all. */
    data object Malformed : Nip05Result

    /**
     * The document could not be fetched. Distinct from [NotFound] because the
     * two mean opposite things to the rider: "no such person" versus "try again
     * when you have signal".
     */
    data object Unreachable : Nip05Result
}

/**
 * Kenspeckle's "ken" tier in one call: turn `name@domain` into a pubkey
 * (decisions v0.2 section 5).
 *
 * The fetch is a lambda so the lookup logic is testable without a network and
 * without pointing a test at somebody's real domain.
 */
class Nip05Lookup(private val fetch: suspend (String) -> String?) {

    suspend fun resolve(identifier: String): Nip05Result {
        val address = Nip05.parse(identifier) ?: return Nip05Result.Malformed
        val document = fetch(address.wellKnownUrl()) ?: return Nip05Result.Unreachable
        val pubkey = Nip05.pubkeyFrom(document, address.name) ?: return Nip05Result.NotFound
        return Nip05Result.Resolved(
            identifier = address.display(),
            pubkey = pubkey,
            relays = Nip05.relaysFor(document, pubkey),
        )
    }

    companion object {
        /** A NIP-05 document names a handful of people; a megabyte is generous. */
        private const val MAX_BODY_BYTES = 1024L * 1024

        /**
         * The real thing. NIP-05 forbids following redirects from the
         * well-known endpoint -- a redirect would let a domain hand the answer
         * to a host the user never agreed to trust.
         */
        fun overHttp(
            client: OkHttpClient = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        ): Nip05Lookup = Nip05Lookup { url ->
            withContext(Dispatchers.IO) {
                runCatching {
                    client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                        // A `nostr.json` is a stranger's file on a stranger's
                        // host, and one that never ends must not be read to
                        // the end. As CalendarFeeds does.
                        if (response.isSuccessful) BoundedBody.read(response, MAX_BODY_BYTES) else null
                    }
                }.getOrNull()
            }
        }
    }
}

/** What a fresh NIP-05 resolution says about a key that was pinned before. */
enum class TofuVerdict { FIRST_USE, MATCHES, CHANGED }

/**
 * Trust on first use for public profiles.
 *
 * A NIP-05 identifier is a claim by a domain, not a proof, and a domain can
 * change its mind. Pinning the key at first sight means a domain that is later
 * taken over cannot silently become someone else in the rider's friend list --
 * the rider is asked.
 */
object Tofu {

    fun check(pinnedPubkey: String?, resolved: String): TofuVerdict = when {
        pinnedPubkey.isNullOrBlank() -> TofuVerdict.FIRST_USE
        pinnedPubkey.equals(resolved, ignoreCase = true) -> TofuVerdict.MATCHES
        else -> TofuVerdict.CHANGED
    }

    fun pinnedKeyOrNull(stored: String?): String? = stored?.trim()?.takeIf { it.length == 64 }
}
