package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.BoundedBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Fetching `https://<domain>/.well-known/skative.json` (decisions-v0.2 §12).
 *
 * The same shape and the same rules as the NIP-05 lookup next door, for the
 * same reason: redirects are not followed, because a redirect would let a
 * domain hand the answer to a host nobody agreed to trust — and the answer
 * here decides who gets to rewrite a park's record.
 *
 * Every failure is null. "No file found" is a sentence a shop owner can act
 * on; a stack trace is not.
 */
object WellKnownFetch {

    fun overHttp(
        client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
    ): suspend (String) -> String? = { url ->
        withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    if (response.isSuccessful) BoundedBody.read(response, MAX_BODY_BYTES) else null
                }
            }.getOrNull()
        }
    }

    /** Ten seconds, as §12 asks: long enough for a slow host, short enough to give up on a dead one. */
    private const val TIMEOUT_SECONDS = 10L

    /**
     * A well-known document is a few hundred bytes of JSON. The host is a
     * stranger's, so this is the size at which the answer stops being read
     * rather than the size at which it stops being useful.
     */
    private const val MAX_BODY_BYTES = 256L * 1024
}
