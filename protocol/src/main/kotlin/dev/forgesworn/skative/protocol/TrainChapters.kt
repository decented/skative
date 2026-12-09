package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * One rider's part of a train, as it travels with the whole clip (decisions v0.2 §42).
 *
 * A clip offer (kind 30583) and a Friends-tier train rumor carry one `chapter`
 * tag per segment, `start|end|name|trick`, so the player can say who is on
 * screen. The times are milliseconds from the start of **the clip the rumor
 * delivers** -- the whole-train blob -- not of the filmer's source video, which
 * the receiver never has.
 *
 * [name] is the filmer's shared name for the rider: never a local rename, and
 * never a pubkey. §15's rule stands that only a Public train names riders by
 * `p` tag, and only riders who accepted.
 */
data class TrainChapter(
    val startMs: Long,
    val endMs: Long,
    val name: String,
    val trick: String,
) {
    /** The tag's value, `start|end|name|trick`. */
    fun tagValue(): String = "$startMs|$endMs|${TrainChapters.cleanName(name)}|$trick"

    fun toTag(): List<String> = listOf(TrainChapters.TAG, tagValue())

    /** Whether [positionMs] falls inside this chapter: half-open, `[start, end)`. */
    fun contains(positionMs: Long): Boolean = positionMs in startMs until endMs
}

/**
 * Reading and writing [TrainChapter]s.
 *
 * Everything arriving here was written on somebody else's phone, so [parse]
 * never throws and drops what it cannot read: a malformed chapter costs its
 * banner, never the offer or the train it rides on.
 */
object TrainChapters {

    const val TAG: String = "chapter"

    /** More than any real train has riders; a rumor is not allowed to make the player draw a thousand. */
    const val MAX_CHAPTERS: Int = 32

    /** Longer than any real name; a banner is one line. */
    const val MAX_NAME: Int = 64

    private val DIGITS = Regex("^\\d{1,10}$")
    private val TRICK = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val CONTROL_AND_BIDI =
        Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u2028-\\u202e\\u2066-\\u2069]")
    private val JSON = Json

    /**
     * A name fit for one line of the player and one field of the tag: no
     * control or bidi characters, no `|` (it is the separator), capped.
     */
    fun cleanName(raw: String): String = raw
        .replace(CONTROL_AND_BIDI, "")
        .replace('|', '/')
        .trim()
        .take(MAX_NAME)

    /** The `chapter` tags among [tags], in time order, malformed ones dropped. */
    fun parse(tags: List<List<String>>): List<TrainChapter> = tags
        .asSequence()
        .filter { it.size >= 2 && it[0] == TAG }
        .mapNotNull { parseValue(it[1]) }
        .take(MAX_CHAPTERS)
        .sortedWith(compareBy({ it.startMs }, { it.endMs }))
        .toList()

    /**
     * One tag value, or null.
     *
     * The trick is the last field and the name everything between the times
     * and it, so a name that somehow still carries a `|` is kept whole rather
     * than shifting the trick into it.
     */
    fun parseValue(value: String?): TrainChapter? {
        if (value == null) return null
        val parts = value.split('|')
        if (parts.size < 4) return null
        val start = parts[0].takeIf { DIGITS.matches(it) }?.toLongOrNull() ?: return null
        val end = parts[1].takeIf { DIGITS.matches(it) }?.toLongOrNull() ?: return null
        if (end <= start) return null
        val trick = parts.last().takeIf { TRICK.matches(it) } ?: return null
        val name = cleanName(parts.subList(2, parts.size - 1).joinToString("|"))
        if (name.isEmpty()) return null
        return TrainChapter(start, end, name, trick)
    }

    /** For a database column: the tag values as a JSON array. Empty is null. */
    fun encode(chapters: List<TrainChapter>): String? =
        chapters.takeIf { it.isNotEmpty() }
            ?.let { list -> JsonArray(list.map { JsonPrimitive(it.tagValue()) }).toString() }

    /** The inverse of [encode], as forgiving as [parse]: a bad column is no chapters. */
    fun decode(stored: String?): List<TrainChapter> {
        if (stored.isNullOrBlank()) return emptyList()
        val array = runCatching { JSON.parseToJsonElement(stored) as? JsonArray }.getOrNull() ?: return emptyList()
        val values = array.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
        return parse(values.map { listOf(TAG, it) })
    }
}
