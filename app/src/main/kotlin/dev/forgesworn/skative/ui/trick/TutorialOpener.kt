package dev.forgesworn.skative.ui.trick

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.staticCompositionLocalOf
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.YouTubeLinks

/**
 * What tapping a tutorial does (§32c): provided once, by `SkativeApp`, which
 * knows the rider's setting and the nav controller. The default does nothing,
 * so a preview or a test of one screen needs no wiring.
 */
val LocalOpenTutorial = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * What tapping an uploaded tutorial does (§29a): open Skative's own player on
 * it. [from] is the friend who shared it, or null for the rider's own upload.
 * Uploads always play inside Skative; §32c's setting is about YouTube.
 */
val LocalOpenUploadedTutorial = staticCompositionLocalOf<(from: String?, id: String) -> Unit> { { _, _ -> } }

/** Explicit consent to download this friend's current video, never another version of it. */
val LocalDownloadUploadedTutorial = staticCompositionLocalOf<(from: String, id: String, blobHash: String) -> Unit> { { _, _, _ -> } }

/**
 * Opens a tutorial in YouTube: an `ACTION_VIEW` on the canonical URL, which the
 * YouTube app picks up and the browser otherwise gets. Cleaned again first
 * (a stored or received URL is never opened as it came), so nothing but a
 * `https://www.youtube.com/...` link ever leaves the app. Returns whether
 * anything opened.
 */
fun openTutorialInYouTube(context: Context, url: String): Boolean {
    val clean = YouTubeLinks.clean(url) as? CleanResult.Ok ?: return false
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
