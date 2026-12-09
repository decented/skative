package dev.forgesworn.skative.ui.common

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import dev.forgesworn.skative.R

/**
 * What a rider may read when something fails: the exception's own message
 * when it is plain, readable text, otherwise [fallback].
 *
 * A bare `failure.message` is null for many exceptions (so the action
 * reverts with no word said) and a raw class name or library text for others
 * ("java.net.SocketTimeoutException", "failed to connect to ..."). The
 * fallback is specific to the action, e.g. "Couldn't delete the clip. Try
 * again.", and lives in strings.xml.
 */
fun Throwable.userMessage(fallback: String): String =
    message?.trim()?.takeIf { it.isUserReadable() } ?: fallback

/** [userMessage] for a failure that was stored as text (an Outbox row's `lastError`). */
fun String?.userMessage(fallback: String): String =
    this?.trim()?.takeIf { it.isUserReadable() } ?: fallback

/** [userMessage] with the fallback read from a string resource. */
fun Throwable.userMessage(context: Context, @StringRes fallback: Int): String =
    userMessage(context.getString(fallback))

/** Pure text rule behind [userMessage], so it is unit-tested without a device. */
internal fun String.isUserReadable(): Boolean {
    if (isBlank() || length > MAX_READABLE_LENGTH) return false
    if (TECHNICAL_MARKERS.any { contains(it) }) return false
    val firstToken = trim().substringBefore(' ').removeSuffix(":")
    // "IOException", "SocketTimeoutError", "com.example.Thing": a class name, not a sentence.
    if (CLASS_NAME.matches(firstToken) && (firstToken.contains('.') || trim() == firstToken)) return false
    return true
}

private const val MAX_READABLE_LENGTH = 160
private val TECHNICAL_MARKERS = listOf(
    "Exception", "java.", "javax.", "kotlin.", "kotlinx.", "android.", "okhttp3.", "dev.forgesworn.",
)
private val CLASS_NAME = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$")

/** The one toast for a link, dial or maps intent that no installed app answered. */
fun toastNoAppCanOpen(context: Context) {
    Toast.makeText(context, context.getString(R.string.no_app_can_open), Toast.LENGTH_SHORT).show()
}
