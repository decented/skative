package dev.forgesworn.skative.net

import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.protocol.TutorialLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * The title of a YouTube video or playlist, from YouTube's oEmbed endpoint
 * (§32c, §35 session 11).
 *
 * Asked **by the saver's phone, on the save sheet**, as soon as a pasted link
 * cleans (and again if its canonical form changes, a start time added, say),
 * so the title field is pre-filled by the time they tap Save; never after
 * that: the title then travels with the bookmark, so a list of links does not
 * report to Google who looked at it. This is the only request Skative makes
 * to Google for a tutorial before the rider taps one, and it asks for no
 * thumbnail.
 *
 * Every failure (offline, a private video, a bad answer, five seconds up) is
 * null, and the rider types a title instead.
 */
class YouTubeOEmbed(private val fetch: suspend (String) -> String? = overHttp()) {

    /** The cleaned title, or null. [link] is already canonical, so it is all that is sent. */
    suspend fun title(link: CleanResult.Ok): String? {
        val url = ENDPOINT + "?url=" + URLEncoder.encode(link.url, "UTF-8") + "&format=json"
        val body = withTimeoutOrNull(TIMEOUT_SECONDS * 1000) { runCatching { fetch(url) }.getOrNull() } ?: return null
        val title = runCatching { (Json.parseToJsonElement(body) as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull }
            .getOrNull() ?: return null
        return TutorialLink.tidyTitle(title).takeIf { it.isNotEmpty() }
    }

    companion object {
        const val ENDPOINT = "https://www.youtube.com/oembed"
        const val TIMEOUT_SECONDS = 5L

        /** An oEmbed answer is a few hundred bytes of JSON. */
        private const val MAX_BODY_BYTES = 64L * 1024

        /**
         * The app's shared OkHttp client (the relay one: one connection pool),
         * held to five seconds in all and told not to follow redirects, as every
         * other fetch of a stranger's answer is.
         */
        fun overHttp(
            client: () -> OkHttpClient = { OkHttpClientForOEmbed.client },
        ): suspend (String) -> String? = { url ->
            withContext(Dispatchers.IO) {
                client().newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    if (response.isSuccessful) BoundedBody.read(response, MAX_BODY_BYTES) else null
                }
            }
        }
    }
}

private object OkHttpClientForOEmbed {
    val client: OkHttpClient by lazy {
        OkHttpRelayTransport.defaultClient.newBuilder()
            .callTimeout(YouTubeOEmbed.TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(YouTubeOEmbed.TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(YouTubeOEmbed.TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .pingInterval(0, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
