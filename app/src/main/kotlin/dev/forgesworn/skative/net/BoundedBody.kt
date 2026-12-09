package dev.forgesworn.skative.net

import okhttp3.Response

/**
 * Reading only as much of somebody else's response as is wanted.
 *
 * `ResponseBody.string()` buffers the whole body before anything can look at
 * its length, so a host that answers a three-hundred-byte question with a
 * gigabyte is answered by an OutOfMemoryError -- and every one of these hosts
 * is one the rider did not choose: a domain named in a spot record, a
 * Lightning provider, somebody's NIP-05 server.
 *
 * Okio's `request(n)` fills the buffer up to `n` bytes and stops, which is
 * what [dev.forgesworn.skative.data.CalendarFeeds] has always done. This is
 * that, in one place, for the three fetches that were reading the lot.
 *
 * A truncated body is returned rather than refused. Every caller parses the
 * result and every one of them treats unparseable as "no answer", so a
 * document that ran past the cap fails at the parse -- which is the same
 * outcome, arrived at without a second failure mode.
 */
internal object BoundedBody {

    fun read(response: Response, maxBytes: Long): String? {
        val source = response.body?.source() ?: return null
        source.request(maxBytes)
        return source.buffer.snapshot(minOf(source.buffer.size, maxBytes).toInt()).utf8()
    }
}
