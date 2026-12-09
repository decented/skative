package dev.forgesworn.skative.ui.common

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * "Send clip" and "Send sticker" (decisions-v0.2, marketing-v0.1 §2): hand a
 * file to whatever app the rider picks, never Skative's own upload path.
 *
 * This is deliberately not the Nostr "Publish" sheet -- nothing here touches
 * the outbox, a claim's visibility tier, or relays, and the file goes out
 * exactly as stored on disk: no watermark, no logo, no overlay burned in.
 *
 * Returns `false` rather than throwing for either of the two ways this can
 * fail on a real phone: [file] sits outside the directories `file_paths.xml`
 * exposes through the FileProvider (`IllegalArgumentException`), or there is
 * no app installed that can take the [mime] type
 * (`ActivityNotFoundException`). Both are the caller's cue to tell the rider
 * rather than let the sheet crash.
 */
fun sendFile(context: Context, file: File, mime: String, text: String? = null): Boolean {
    val authority = "${context.packageName}.fileprovider"
    val uri = try {
        FileProvider.getUriForFile(context, authority, file)
    } catch (e: IllegalArgumentException) {
        return false
    }
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        if (text != null) putExtra(Intent.EXTRA_TEXT, text)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(sendIntent, null).apply {
        // A non-Activity context (e.g. the application context) needs its own
        // task to start an activity from; an Activity context already has one.
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(chooser)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

/**
 * Which file "Send sticker" hands over: the sticker crop if the rider has
 * made one, the clip's plain thumbnail otherwise, or nothing if neither has
 * been written yet -- which is the sheet's cue to hide the action rather than
 * offer a file that is not there.
 *
 * A pure function so the choice can be tested without a device: the only
 * thing it looks at is whether each [File] exists.
 */
fun stickerToSend(stickerFile: File?, thumbFile: File?): File? = when {
    stickerFile != null && stickerFile.exists() -> stickerFile
    thumbFile != null && thumbFile.exists() -> thumbFile
    else -> null
}
