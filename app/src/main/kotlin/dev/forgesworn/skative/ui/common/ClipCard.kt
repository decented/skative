package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.forgesworn.skative.R

/**
 * How wide a clip card is, in a row that scrolls sideways (navigation
 * overhaul §5). The same card, in two widths.
 */
enum class ClipCardWidth(val dp: Dp) {
    /** The Bag, the Feed and a friend's page: two and a bit on a phone, so a row reads as one that scrolls. */
    REGULAR(156.dp),

    /** The Timeline, the Trick page, the Spot page and Search, where a screen holds many rows. */
    COMPACT(112.dp),
}

/** The regular card's width, for the `Box` a screen puts round a card (a flag gate, say). */
val ROW_CARD_WIDTH: Dp = ClipCardWidth.REGULAR.dp

/** The compact card's width. */
val COMPACT_CARD_WIDTH: Dp = ClipCardWidth.COMPACT.dp

/**
 * The one clip card in the app (navigation overhaul §5).
 *
 * The picture fills a square at the top and nothing sits on it: the sticker
 * prints the trick's name across its top, and a badge there covered it. Under
 * it, the caption: [title] on up to two lines; then the [badge] (the outcome,
 * or a state) as a small chip leading the [subtitle]'s line; then a [footer]
 * for what a feed adds (the rider). [onInfo], where a card has one, is a
 * button at the caption's top end, its 48 dp target over the padding rather
 * than setting the caption's height.
 *
 * Every card of a width has the same caption height -- room for two title
 * lines and the chip line -- so a row of them lines up; the room a short
 * title leaves is at the bottom, not between the title and its subtitle.
 *
 * A long press runs [onLongClick], which the Bag uses for the trick page too.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ClipCard(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: ClipCardWidth = ClipCardWidth.REGULAR,
    subtitle: String? = null,
    onLongClick: (() -> Unit)? = null,
    onInfo: (() -> Unit)? = null,
    badge: @Composable () -> Unit = {},
    footer: (@Composable () -> Unit)? = null,
    picture: @Composable BoxScope.() -> Unit,
) {
    val compact = width == ClipCardWidth.COMPACT
    Card(
        modifier = modifier
            .width(width.dp)
            // The press ripple is the card's shape, not a square past its corners.
            .clip(CardDefaults.shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                picture()
            }
            Box(Modifier.fillMaxWidth()) {
                val side = if (compact) 8.dp else 10.dp
                Box(
                    Modifier.padding(
                        start = side,
                        end = side + if (onInfo != null) INFO_ROOM else 0.dp,
                        top = 8.dp,
                        bottom = 8.dp,
                    ),
                ) {
                    // The height every card of this width gets: two title
                    // lines and the chip's line, drawn invisibly and read by
                    // nothing. The caption below sits on top of it.
                    CaptionLines(
                        title = "",
                        reserve = true,
                        compact = compact,
                        subtitle = null,
                        badge = {},
                        footer = footer,
                        modifier = Modifier.alpha(0f).clearAndSetSemantics { },
                    )
                    CaptionLines(
                        title = title,
                        reserve = false,
                        compact = compact,
                        subtitle = subtitle,
                        badge = badge,
                        footer = footer,
                    )
                }
                if (onInfo != null) InfoButton(onInfo, Modifier.align(Alignment.TopEnd))
            }
        }
    }
}

/**
 * The caption's lines: the title, the chip and the subtitle, the footer.
 * [reserve] is the invisible copy that sets the height: two title lines
 * whatever the title, and a chip's height on the chip line.
 */
@Composable
private fun CaptionLines(
    title: String,
    reserve: Boolean,
    compact: Boolean,
    subtitle: String?,
    badge: @Composable () -> Unit,
    footer: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            text = title,
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            minLines = if (reserve) 2 else 1,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.padding(top = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (reserve) {
                // A chip's height: the badges are a labelSmall line with 3 dp above and below.
                Text("", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(vertical = 3.dp))
            } else {
                badge()
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        footer?.invoke()
    }
}

/**
 * The (i): 48 dp to touch, 20 dp to see, the icon level with the title's
 * first line. It overlaps the caption's padding rather than adding to it.
 */
@Composable
private fun InfoButton(onInfo: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.open_trick_detail)
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onInfo)
            .semantics { contentDescription = description },
    ) {
        Icon(
            Icons.Filled.Info,
            contentDescription = null,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** What the text keeps clear for the (i) at the caption's end, on top of the side padding. */
private val INFO_ROOM: Dp = 28.dp

/** A clip's picture: the file or url, cropped to the card's square. */
@Composable
fun ClipPicture(model: Any?, contentDescription: String?) {
    if (model == null) return
    AsyncImage(
        model = model,
        contentDescription = contentDescription,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
    )
}
