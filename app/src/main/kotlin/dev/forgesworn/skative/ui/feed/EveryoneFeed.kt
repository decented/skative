package dev.forgesworn.skative.ui.feed

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.data.db.ProfileEntity
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.meaningfulName
import dev.forgesworn.skative.social.shortIdentifier

/**
 * The Everyone feed with nothing to show (decisions-v0.2 §14).
 *
 * The feed itself is the Feed tab's Everyone segment ([FeedScreen]): rows of
 * cards rather than a full-screen swiping player, and that is a decision
 * rather than a shortcut -- the feed is unmoderated, and a reader who has to
 * choose what to open next is in a different relationship with it than one
 * who is fed the next thing automatically.
 */
@Composable
internal fun EmptyFeed(refreshing: Boolean, chip: FeedChip) {
    // A scrollable empty state, so pull-to-refresh still works when there is
    // nothing to pull down on.
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(64.dp))
                Text(
                    when {
                        refreshing -> "Looking for clips…"
                        chip == FeedChip.BAILS -> "No bails on the relays right now. Pull down to look again."
                        // §30: its own row, its own honest empty state.
                        chip == FeedChip.SKETCHY -> "No sketchy clips on the relays right now. Pull down to look again."
                        else ->
                            "Nothing has arrived yet. Skative asks the relays for clips tagged skate, " +
                                "scooter or BMX from the last week — pull down to look again."
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** A stranger's name, or the short npub that is the honest alternative. */
fun authorName(pubkey: String, profile: ProfileEntity?, friend: Friend? = null): String {
    val publicName = meaningfulName(profile?.displayName, pubkey)
    val publicNip05 = meaningfulName(profile?.nip05, pubkey)
    return friend?.copy(name = publicName ?: friend.name, nip05 = publicNip05 ?: friend.nip05)?.displayName
        ?: publicName ?: publicNip05 ?: shortIdentifier(pubkey)
}

/** "BMX", not "Bmx". One place, so a card and a player screen cannot disagree. */
internal fun sportLabel(id: String): String = when (id) {
    "skate" -> "Skate"
    "scooter" -> "Scooter"
    "bmx" -> "BMX"
    else -> id
}

/**
 * "3 h ago", for a feed row.
 *
 * Deliberately coarse and never a clock time: §4's rule about a rider's
 * whereabouts is about their own clips, but showing a stranger's exact posting
 * time to the second is a precision the card has no use for either.
 */
object RelativeTime {
    fun of(createdAtSeconds: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val seconds = (nowMillis / 1000 - createdAtSeconds).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3_600 -> "${seconds / 60} min ago"
            seconds < 86_400 -> "${seconds / 3_600} h ago"
            seconds < 7 * 86_400 -> "${seconds / 86_400} d ago"
            else -> "${seconds / (7 * 86_400)} w ago"
        }
    }
}
