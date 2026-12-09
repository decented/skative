package dev.forgesworn.skative.ui.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.outcome
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.SupporterStatus
import dev.forgesworn.skative.social.PublicFeedMapping
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.friends.FeedThumb
import dev.forgesworn.skative.ui.friends.FeedThumbnail
import dev.forgesworn.skative.ui.player.Shelf
import dev.forgesworn.skative.ui.support.SupporterBadge
import java.io.File

/**
 * One clip in a feed's row: the app's one clip card ([ClipCard], regular
 * width) with the picture, the trick, the outcome badge and the rider
 * (navigation overhaul §5). A day row mixes riders, so the card names whose
 * clip it is; the day is the row's title, so the card does not repeat it.
 */
@Composable
fun FeedClipCard(
    thumb: FeedThumb,
    title: String,
    outcome: ClaimOutcome,
    rider: String,
    supporter: SupporterStatus?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isPart: Boolean = false,
) {
    ClipCard(
        title = title,
        onClick = onClick,
        modifier = modifier,
        // §20a, §30: bail, fail or sketchy, in the badge's own words;
        // a landed clip wears none.
        badge = { if (isPart) Text("Part", style = MaterialTheme.typography.labelSmall) else OutcomeBadge(outcome) },
        footer = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = rider,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // §14: riders get the badge too, wherever they are named.
                SupporterBadge(supporter)
            }
        },
    ) {
        when (thumb) {
            is FeedThumb.Picture -> ClipPicture(thumb.model, null)
            // The padlock only where it is honest: a Friends clip
            // whose key never reached this phone (§35 item 2).
            else -> Icon(
                imageVector = when (thumb) {
                    FeedThumb.Locked -> Icons.Filled.Lock
                    FeedThumb.Opening -> Icons.Filled.People
                    else -> Icons.Filled.PlayArrow
                },
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A friend's clip as a feed card, its sticker opened once the card is on screen. */
@Composable
fun FriendClipCard(claim: RemoteClaim, rider: String, supporter: SupporterStatus?, onClick: () -> Unit) {
    FeedClipCard(
        thumb = FeedThumbnail.of(claim, rememberFriendSticker(claim)),
        title = claim.title,
        isPart = claim.isPart,
        outcome = claim.outcome,
        rider = rider,
        supporter = supporter,
        onClick = onClick,
    )
}

/** A stranger's clip as a feed card: the event's own poster frame, from a web url only. */
@Composable
fun EveryoneClipCard(row: PublicFeedEntity, rider: String, supporter: SupporterStatus?, onClick: () -> Unit) {
    FeedClipCard(
        thumb = row.imageUrl?.takeIf { PublicFeedMapping.isWebUrl(it) }?.let { FeedThumb.Picture(it) } ?: FeedThumb.None,
        title = row.title.ifBlank { "Untitled clip" },
        isPart = row.partChapters != null,
        outcome = row.outcome(),
        rider = rider,
        supporter = supporter,
        onClick = onClick,
    )
}

/**
 * One row of a feed: its title, and its cards in a row that scrolls sideways
 * (navigation overhaul §5). The player shows the same row under the same
 * title. [focusClipId], on the way back from the player, scrolls the row to
 * the clip the rider left it on -- only when that card is not already in view.
 */
@Composable
fun FeedRow(
    shelf: Shelf,
    focusClipId: String?,
    onFocused: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp),
    card: @Composable (id: String) -> Unit,
) {
    val rowState = rememberLazyListState()
    LaunchedEffect(focusClipId) {
        if (focusClipId == null) return@LaunchedEffect
        val index = shelf.items.indexOf(focusClipId)
        if (index >= 0 && rowState.layoutInfo.visibleItemsInfo.none { it.key == focusClipId }) {
            rowState.scrollToItem(index)
        }
        onFocused()
    }
    Column {
        Text(
            text = shelf.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(contentPadding).padding(top = 8.dp, bottom = 4.dp),
        )
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = contentPadding,
        ) {
            items(shelf.items, key = { it }) { id -> card(id) }
        }
    }
}

/**
 * A friend's encrypted sticker, opened once its card is on screen (§35 item 2).
 *
 * Fetched when the card appears rather than when the claim arrives, for the
 * offers inbox's reason: a card nobody scrolled to should not have opened a
 * socket to anybody's blob server.
 */
@Composable
internal fun rememberFriendSticker(claim: RemoteClaim): File? {
    if (!FeedThumbnail.wantsDecrypt(claim)) return null
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val sticker by produceState<File?>(null, claim.cacheKey, claim.imageUrl, claim.contentKeyHex) {
        value = container.remoteStickers.fetch(claim)
    }
    return sticker
}
