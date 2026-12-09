package dev.forgesworn.skative.share

import android.app.Application
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.sendFile
import dev.forgesworn.skative.ui.home.StickerCardUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * "Print my bag (PDF)" and "Share my bag as a picture": makes the file off the main thread, then
 * hands it to the share sheet (which offers Print and save on most phones). One at a time: while
 * [busy], further taps are ignored.
 */
@Stable
class BagShare(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sharer: BagSharer,
) {
    var busy by mutableStateOf(false)
        private set

    fun printBag(sport: Sport) = run("application/pdf") { sharer.paperBag(sport) }

    fun shareBagPicture(sport: Sport, inTheBag: List<StickerCardUi>, landed: List<StickerCardUi>) =
        run("image/png") { sharer.bagPicture(sport, inTheBag, landed) }

    private fun run(mime: String, make: suspend () -> File) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val file = make()
                if (!sendFile(context, file, mime)) {
                    Toast.makeText(context, context.getString(R.string.share_no_app), Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BagShare", "could not make $mime", e)
                Toast.makeText(context, context.getString(R.string.share_failed), Toast.LENGTH_SHORT).show()
            } finally {
                busy = false
            }
        }
    }
}

@Composable
fun rememberBagShare(): BagShare {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val application = context.applicationContext as Application
    return remember(context) { BagShare(context, scope, BagSharer(application)) }
}
