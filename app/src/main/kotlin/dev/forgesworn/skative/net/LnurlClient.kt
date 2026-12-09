package dev.forgesworn.skative.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * The HTTP half of an LNURL-pay round trip (decisions-v0.2 §13a).
 *
 * Deliberately tiny: two GETs and a string back, with the parsing left to
 * `dev.forgesworn.skative.protocol.LnurlPay` so the whole flow can be tested
 * without a network.
 *
 * **Redirects are not followed**, the same as in
 * [dev.forgesworn.skative.data.WellKnownFetch]. It was argued once that an
 * LNURL callback decides nothing, since the payer's wallet shows them the
 * invoice before they pay -- but the app itself shows an amount above that
 * wallet, and the answer to this request is what the badge, the amount check
 * and the provider key are all read out of. Only https is requested, so a
 * redirect is precisely the one way that answer could come from a host other
 * than the project's own provider. A provider that genuinely moves can be
 * followed by changing the Lightning address, which is a deliberate act.
 *
 * Every failure is null. A payment screen has to say "that did not work, here
 * is the address, pay it however you like" -- never throw at somebody standing
 * in a car park.
 */
class LnurlClient(
    private val client: OkHttpClient = newHttpClient(),
) {

    /** GETs [url] and returns the body, or null for anything that is not a 2xx. */
    suspend fun get(url: String): String? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        runCatching {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                // A provider's 4xx carries a `reason` worth quoting, so the
                // body comes back either way and the caller reads it -- but
                // only as much of it as an LNURL answer can honestly be.
                BoundedBody.read(response, MAX_BODY_BYTES)?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    companion object {
        /** Ten seconds, the same as every other outbound fetch in this app. */
        private const val TIMEOUT_SECONDS = 10L

        /** An LNURL answer is a small JSON object; a bolt11 invoice is a few hundred bytes. */
        private const val MAX_BODY_BYTES = 128L * 1024

        /** The configured client. Exposed so a test can read the policy off it. */
        fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
