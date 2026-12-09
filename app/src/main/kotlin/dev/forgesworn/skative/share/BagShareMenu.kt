package dev.forgesworn.skative.share

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.home.StickerCardUi

/**
 * The Bag's ⋮ menu (§25): share the current sport's bag as a picture, print it as a PDF, or make
 * a part (the part editor; [onMakePart] null leaves that item disabled).
 */
@Composable
fun BagShareMenu(
    sport: Sport,
    inTheBag: List<StickerCardUi>,
    landed: List<StickerCardUi>,
    share: BagShare,
    onMakePart: ((Sport) -> Unit)? = null,
    onOpenParts: ((Sport) -> Unit)? = null,
    /** The Bag has not loaded yet, so empty lists mean nothing: do not say "Land something first". */
    loading: Boolean = false,
    mapLabel: String? = null,
    onToggleMap: (() -> Unit)? = null,
    onOpenTricks: (() -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    val hasSomethingLanded = inTheBag.isNotEmpty() || landed.isNotEmpty()
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.bag_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (onOpenTricks != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.tricks_open)) },
                    onClick = { open = false; onOpenTricks() },
                )
            }
            if (onToggleMap != null && mapLabel != null) {
                DropdownMenuItem(
                    text = { Text(mapLabel) },
                    onClick = { open = false; onToggleMap() },
                )
            }
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(R.string.bag_share_picture))
                        if (!hasSomethingLanded && !loading) {
                            Text(
                                stringResource(R.string.bag_share_picture_empty),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                enabled = hasSomethingLanded && !share.busy,
                onClick = {
                    open = false
                    share.shareBagPicture(sport, inTheBag, landed)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.bag_print)) },
                enabled = !share.busy,
                onClick = {
                    open = false
                    share.printBag(sport)
                },
            )
            if (onOpenParts != null) {
                DropdownMenuItem(text = { Text("Your parts") }, onClick = { open = false; onOpenParts(sport) })
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.bag_make_part)) },
                enabled = onMakePart != null,
                onClick = {
                    open = false
                    onMakePart?.invoke(sport)
                },
            )
        }
    }
}
