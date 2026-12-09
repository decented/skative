package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.BlossomVerb
import dev.forgesworn.skative.protocol.Signer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * A file as a request body that reports how much of it has been written.
 *
 * [onProgress] gets bytes written so far and the file's length after every
 * buffer. The count starts again at zero on each [writeTo]: OkHttp writes a
 * body a second time when it retries a dropped connection or follows a
 * redirect, and a count that carried on would run past the total.
 */
internal class CountingFileBody(
    private val file: File,
    private val type: MediaType?,
    private val onProgress: (sent: Long, total: Long) -> Unit,
) : RequestBody() {

    override fun contentType(): MediaType? = type

    override fun contentLength(): Long = file.length()

    override fun writeTo(sink: BufferedSink) {
        val total = file.length()
        var sent = 0L
        file.source().use { source ->
            while (sent < total) {
                val n = source.read(sink.buffer, CHUNK_BYTES)
                if (n < 0) break
                sent += n
                sink.emitCompleteSegments()
                onProgress(sent, total)
            }
        }
    }

    private companion object {
        const val CHUNK_BYTES = 64L * 1024
    }
}

/**
 * A Blossom server answered an upload with an HTTP failure: [code] is its
 * status, 413 when the blob is too big for it.
 *
 * An [IOException] with the message the upload always threw, so a caller that
 * only retries is unaffected. The outbox keeps a failure as the job's
 * `lastError` text and nothing else, so [codeIn] is how a screen gets the
 * code back from a stored job: the message's format is written down here,
 * once, beside the one place that writes it.
 */
class BlossomRefused(val code: Int, server: String, detail: String) :
    IOException("Blossom upload to $server failed: $code $detail".trim()) {

    companion object {
        /** HTTP 413: the server will not take a blob that big. Trying again sends the same bytes. */
        const val TOO_LARGE: Int = 413

        private val FORMAT = Regex("""^Blossom upload to \S+ failed: (\d{3})\b""")

        /** The status a [BlossomRefused] left in a job's `lastError`, or null when it was some other failure. */
        fun codeIn(lastError: String?): Int? =
            lastError?.let { FORMAT.find(it) }?.groupValues?.get(1)?.toIntOrNull()
    }
}

/**
 * A Blossom server answered a delete with 401 or 403: this key may not
 * delete that blob. Usually because somebody else uploaded it -- a blob a
 * backup that named nobody carried in -- and asking again will not change
 * the answer, so a withdrawal takes it as final rather than retrying.
 */
class BlossomDeleteRefused(val code: Int, server: String, detail: String) :
    IOException("Blossom delete at $server refused: $code $detail".trim())

/**
 * A server that answered a HEAD with something that settles nothing (a 5xx,
 * an unexpected code). An HTTP answer all the same, which is what tells it
 * apart from a server that gives none: no such host, refused, timed out.
 */
class BlossomHeadFailed(val code: Int, server: String) :
    IOException("Blossom at $server did not say whether it has that blob: $code")

/** What a Blossom server says it stored. */
data class BlobDescriptor(
    val url: String,
    val sha256: String,
    val size: Long,
    val type: String? = null,
)

/** What a server's answer to "do you hold this blob?" settles. */
enum class BlobPresence {
    /** It is there. */
    Present,

    /** The server said it is not (404, 410). */
    Gone,

    /** The server answered but would not say (401, 403, 405). Not a miss: do not upload again on this. */
    Unknown,
}

/**
 * Blossom (BUD-01) over OkHttp: upload a blob, ask whether a server has one,
 * fetch one back.
 *
 * Every call takes the server as an argument rather than holding one, because
 * the server is configurable (decisions v0.2 section 7) and a Friends clip may
 * end up mirrored across several.
 *
 * A download is hashed as it is written and the file is deleted if the digest
 * does not match: Blossom addresses blobs by hash, so a mismatch means the
 * server handed over something other than what was asked for, and half a
 * stranger's video left in the cache directory is not a useful outcome.
 *
 * Open, and its four network calls with it, for one reason: what
 * [dev.forgesworn.skative.social.Publisher] does *while* an upload is running
 * -- a rider tapping Private on a 40 MB clip -- cannot be tested against a
 * socket at all. A stand-in that runs the tap in the middle of `upload` is the
 * only way to hold the publisher to honouring it.
 */
open class BlossomClient(private val client: OkHttpClient = defaultClient) {

    private val json = Json { ignoreUnknownKeys = true }

    /** Optional BUD-06 optimisation: unsupported/authenticated HEAD falls back to the signed PUT. */
    open suspend fun checkUpload(file: File, mimeType: String, server: String): Unit = withContext(Dispatchers.IO) {
        requireUploadServer(server)
        val hash = file.inputStream().use { BlossomAuth.sha256(it) }
        val request = Request.Builder().url("${server.trimEnd('/')}/upload").head()
            .header("X-SHA-256", hash).header("X-Content-Type", mimeType)
            .header("X-Content-Length", file.length().toString()).build()
        client.newCall(request).execute().use { response ->
            if (response.code in listOf(413, 415, 402, 429, 503)) {
                throw BlossomRefused(response.code, server, response.header("X-Reason").orEmpty().take(200))
            }
        }
    }

    /**
     * PUTs [file] to `<server>/upload` with a signed kind 24242 authorisation.
     *
     * The token names the blob's sha256, so a server can check that what
     * arrived is what was authorised, and a signer app can show the user a
     * meaningful approval prompt. A server that answers with an HTTP failure
     * throws [BlossomRefused], carrying its status.
     *
     * [onProgress] is called with bytes handed to the connection and the
     * file's length, as the download's is. It runs on the upload's own thread,
     * so it must not block; a caller that has to suspend passes the value on
     * through a flow. The count restarts if the body is written again, which
     * OkHttp does for a retry or a redirect.
     */
    open suspend fun upload(
        file: File,
        mimeType: String,
        signer: Signer,
        server: String,
        reason: String = "Upload a Skative clip",
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): BlobDescriptor = withContext(Dispatchers.IO) {
        requireUploadServer(server)
        val hash = file.inputStream().use { BlossomAuth.sha256(it) }
        val token = BlossomAuth.sign(
            signer = signer,
            verb = BlossomVerb.UPLOAD,
            blobHashes = listOf(hash),
            reason = reason,
            servers = listOf(server),
        )
        val request = Request.Builder()
            .url("${server.trimEnd('/')}/upload")
            .put(CountingFileBody(file, mimeType.toMediaTypeOrNull(), onProgress))
            .header("Authorization", BlossomAuth.headerValue(token))
            .header("Content-Type", mimeType)
            .build()

        client.newCall(request).execute().use { response ->
            // Bounded: a descriptor is a few hundred bytes, and a server that
            // answers with a gigabyte must not take the app down (review 0.5.2).
            val body = BoundedBody.read(response, MAX_ANSWER_BYTES).orEmpty()
            if (!response.isSuccessful) throw BlossomRefused(response.code, server, "${response.message} $body")
            descriptorFor(body, server, hash, file.length(), mimeType)
        }
    }

    /**
     * Refuses to send a blob to [server] over plain http beyond the rider's
     * own network (review 0.5.2): the setting refuses it too, but a value
     * stored before it did would otherwise keep uploading in the clear.
     * Deletes are left alone, so a blob already on such a server can still be
     * taken down.
     */
    private fun requireUploadServer(server: String) {
        blossomServerProblem(server)?.let { throw IOException("Blossom server $server refused: $it") }
    }

    /**
     * BUD-02 `DELETE /<sha256>`: asks the server to forget a blob this
     * identity uploaded.
     *
     * The authorisation is the same kind 24242 the upload uses, with `t` =
     * `delete` and the blob's own hash in `x`, so a server can check that the
     * key asking is the key that put it there and a signer app can show the
     * user what it is approving.
     *
     * **A 404 is a success.** The only thing the caller wants is for the bytes
     * not to be there; a server that has already dropped the blob, or that
     * never had it because a mirror did, has given exactly that answer. Any
     * other failure throws, so a caller that cares can retry.
     */
    open suspend fun delete(
        sha256: String,
        server: String,
        signer: Signer,
        reason: String = "Unpublish a Skative clip",
    ): Unit = withContext(Dispatchers.IO) {
        val token = BlossomAuth.sign(
            signer = signer,
            verb = BlossomVerb.DELETE,
            blobHashes = listOf(sha256),
            reason = reason,
            servers = listOf(server),
        )
        val request = Request.Builder()
            .url(BlossomAuth.blobUrl(server, sha256))
            .delete()
            .header("Authorization", BlossomAuth.headerValue(token))
            .build()

        client.newCall(request).execute().use { response ->
            if (response.isSuccessful || response.code == HTTP_NOT_FOUND) return@use
            val body = BoundedBody.read(response, MAX_ANSWER_BYTES).orEmpty()
            if (response.code == 401 || response.code == 403) throw BlossomDeleteRefused(response.code, server, body)
            throw IOException("Blossom delete at $server failed: ${response.code} ${response.message} $body".trim())
        }
    }

    /**
     * BUD-01 HEAD: does this server already hold the blob?
     *
     * [BlobPresence.Present] on success, [BlobPresence.Gone] on 404 or 410,
     * the answers that mean the blob is not there, and [BlobPresence.Unknown]
     * on 401, 403 or 405: a server that answers but will not say, as many
     * private ones do to an unsigned HEAD. No network or a 5xx throws: "could
     * not ask" is not "it is gone", and a caller that uploads again on a miss
     * would leave the first copy on the server for good. A 5xx is a
     * [BlossomHeadFailed]; no answer at all is any other [IOException].
     */
    open suspend fun has(sha256: String, server: String): BlobPresence = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(BlossomAuth.blobUrl(server, sha256)).head().build()
        client.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> BlobPresence.Present
                response.code == HTTP_NOT_FOUND || response.code == HTTP_GONE -> BlobPresence.Gone
                response.code in HEAD_WITHHELD -> BlobPresence.Unknown
                else -> throw BlossomHeadFailed(response.code, server)
            }
        }
    }

    /**
     * Downloads [url] into [destination], checking the digest as it goes.
     *
     * [onProgress] is called with bytes read and the content length (or -1 when
     * the server does not say), which is what drives the clip screen's
     * "Downloading 43%".
     *
     * Two limits, both for the case that matters -- a url that arrived on an
     * event a *stranger* signed, which is most of them: an offer's sticker, a
     * spot photo, a feed row's thumbnail. [requireHttps] refuses to fetch one
     * in the clear, and [maxBytes] refuses to fill the disk for one. Neither
     * is on by default, because the rider's own configured Blossom server may
     * legitimately be plain http on their own network and a clip has no
     * sensible size cap; the callers that hold somebody else's url pass both.
     */
    open suspend fun download(
        url: String,
        destination: File,
        expectedSha256: String? = null,
        requireHttps: Boolean = false,
        maxBytes: Long? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        checkDownloadUrl(url, requireHttps)
        val request = Request.Builder().url(url).get().build()
        destination.parentFile?.mkdirs()
        // Written beside the destination and moved onto it only once the whole
        // body is in and the digest matches. A download is cancellable -- the
        // rider swipes off the page, the ViewModel's scope is cleared -- and a
        // half a video left at the name the cache looks under was then handed
        // back as "already downloaded" and played as a broken file that no
        // amount of re-tapping would fix.
        val part = File(destination.parentFile, destination.name + PART_SUFFIX)
        var complete = false
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Blossom download of $url failed: ${response.code} ${response.message}")
                }
                val body = response.body ?: throw IOException("Blossom returned no body for $url")
                val total = body.contentLength()
                val digest = MessageDigest.getInstance("SHA-256")
                var read = 0L
                // A declared length over the cap saves reading a byte of it.
                // Not trusted as the *only* check -- a server need not declare
                // one, and one that lies is caught by the loop below.
                if (maxBytes != null && total > maxBytes) {
                    throw IOException("$url says it is $total bytes, over the ${maxBytes}-byte limit")
                }
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            read += n
                            if (maxBytes != null && read > maxBytes) {
                                throw IOException("$url is over the ${maxBytes}-byte limit")
                            }
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            onProgress(read, total)
                        }
                    }
                }
                if (expectedSha256 != null) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        throw IOException("$url is not the blob it was said to be: got $actual")
                    }
                }
                // `renameTo` will not replace an existing file on every
                // filesystem, and the caller may be re-fetching over a copy it
                // decided not to trust.
                destination.delete()
                if (!part.renameTo(destination)) {
                    throw IOException("downloaded $url but could not move it into place at $destination")
                }
                complete = true
            }
        } finally {
            // A `finally` rather than a `catch (e: IOException)`: the ways out
            // of this that are not an IOException -- a cancellation, anything
            // the progress callback throws -- are exactly the ones that used to
            // leave the half that had arrived sitting at the destination.
            if (!complete) part.delete()
        }
        destination
    }

    /**
     * Whether this url may be fetched at all.
     *
     * Anything that is not http(s) is refused outright, whatever
     * [requireHttps] says: `file:`, `content:` and the rest are not remote
     * blobs, and a url from an event is the last thing that should be allowed
     * to name a local path. Internal so the policy can be read and tested
     * without a socket.
     */
    internal fun checkDownloadUrl(url: String, requireHttps: Boolean) {
        val https = url.startsWith("https://", ignoreCase = true)
        val http = url.startsWith("http://", ignoreCase = true)
        if (!https && !http) throw IOException("not an http(s) url: $url")
        if (requireHttps && !https) throw IOException("refusing to fetch $url over plain http")
    }

    /**
     * The descriptor a server sent back, checked against what was uploaded.
     *
     * Blossom addresses a blob by its hash, so a server that answers with a
     * different one is not describing the file that was sent -- and the claim
     * about to be published would carry an `x` tag naming somebody else's
     * video. A URL is likewise only useful if it names the blob: whatever the
     * server hosts it on, the hash has to be in the path, or a friend
     * downloading it has no way to tell they got the right file before
     * decrypting it.
     *
     * The scheme check is a downgrade check rather than a flat https rule: a
     * rider who has deliberately configured a plain-http Blossom server on
     * their own network still gets http back, but a server reached over https
     * may not push its blobs onto an unencrypted host.
     *
     * Internal rather than private so the policy can be unit-tested without a
     * TLS-terminating fake server.
     */
    internal fun descriptorFor(
        body: String,
        server: String,
        hash: String,
        size: Long,
        mimeType: String,
    ): BlobDescriptor {
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

        val declared = parsed?.get("sha256")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        if (declared != null && !declared.equals(hash, ignoreCase = true)) {
            throw IOException(
                "Blossom server $server stored a different blob than the one sent: it says $declared, not $hash",
            )
        }

        // A server is free to serve a blob from a CDN host of its own, so its
        // `url` wins; the canonical location is only the fallback.
        val url = parsed?.get("url")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: BlossomAuth.blobUrl(server, hash)

        if (server.startsWith("https://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw IOException("Blossom server $server answered with a url that is not https: $url")
        }
        if (!url.contains(hash, ignoreCase = true)) {
            throw IOException("Blossom server $server answered with a url that does not name the blob: $url")
        }

        return BlobDescriptor(
            url = url,
            sha256 = hash,
            size = parsed?.get("size")?.jsonPrimitive?.long ?: size,
            type = parsed?.get("type")?.jsonPrimitive?.content ?: mimeType,
        )
    }

    companion object {
        /** BUD-02: a blob the server does not have is a blob the caller wanted gone. */
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_GONE = 410
        private val HEAD_WITHHELD = setOf(401, 403, 405)

        /** The most of an upload or delete answer this reads: a descriptor or an error line. */
        internal const val MAX_ANSWER_BYTES: Long = 64L * 1024

        /**
         * What a download is called while it is still arriving.
         *
         * Public because the caches that read these files have to know the
         * name too: a file with a `.part` beside it is one nobody finished.
         */
        const val PART_SUFFIX: String = ".part"

        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(300, TimeUnit.SECONDS)
                .build()
        }
    }
}
