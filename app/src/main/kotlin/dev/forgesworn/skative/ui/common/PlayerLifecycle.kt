package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

/**
 * Stops a player decoding video the rider cannot see.
 *
 * A composable that is off screen is not necessarily disposed: navigating away,
 * a dialog on top, or the phone going in a pocket all leave the ExoPlayer
 * running, and a looping clip will happily decode 1080p into a surface nobody
 * is looking at until the battery is gone. ON_STOP is the point at which the
 * activity is no longer visible, which is exactly the question being asked.
 *
 * Playback resumes on ON_START only if it was running when it stopped, so a
 * player the rider had deliberately paused stays paused.
 */
@Composable
fun PauseOnStop(player: Player) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player) {
        var wasPlaying = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    wasPlaying = player.isPlaying || player.playWhenReady
                    player.pause()
                }
                Lifecycle.Event.ON_START -> if (wasPlaying) player.play()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/**
 * Whether the player has given up on what it was given.
 *
 * ExoPlayer reports a failure to a listener and then does nothing else: no
 * frame arrives, the surface stays the colour it was cleared to, and the rider
 * is left looking at a black rectangle with a play button on it. Nothing in
 * this app listened, so every unplayable clip -- a file damaged by a save that
 * was killed, a photo-picker grant that lapsed with the picker session, a
 * stranger's video the server no longer holds -- looked exactly like a bug.
 *
 * Cleared when the failure is, so a player handed something new stops saying
 * the old thing failed.
 */
@Composable
fun rememberPlayerFailed(player: Player): Boolean {
    var failed by remember(player) { mutableStateOf(player.playerError != null) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
            }

            override fun onPlayerErrorChanged(error: PlaybackException?) {
                failed = error != null
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return failed
}

/**
 * The line drawn over a player that cannot play. Deliberately opaque: what is
 * behind it is a black rectangle, and half a message over black is worse than
 * a message.
 */
@Composable
fun PlayerFailure(message: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(16.dp),
        )
    }
}
