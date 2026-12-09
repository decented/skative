package dev.forgesworn.skative.ui.part

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.media.ClipSpeed
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.LookPreview
import dev.forgesworn.skative.media.PartLook
import dev.forgesworn.skative.media.PartPlan
import dev.forgesworn.skative.media.PreviewFrame
import dev.forgesworn.skative.media.TextPosition
import dev.forgesworn.skative.media.TextStyle
import dev.forgesworn.skative.media.Transition
import dev.forgesworn.skative.ui.import.TrimTrack
import dev.forgesworn.skative.ui.import.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// The part editor's phases 2 and 3 (§37a.2, §37a.3): the pieces PartScreen's steps add.

/** A row's slow motion: 1x, ½x, ¼x, tapped round. */
@Composable
internal fun SpeedChip(speed: ClipSpeed, onClick: () -> Unit) {
    val label = stringResource(speed.label())
    val description = stringResource(R.string.part_speed_desc, label)
    FilterChip(
        selected = speed != ClipSpeed.NORMAL,
        onClick = onClick,
        label = { Text(label) },
        modifier = Modifier.semantics { contentDescription = description },
    )
}

/** The gap between two rows, tapped round cut, crossfade, dip to black. */
@Composable
internal fun GapControl(from: String, to: String, transition: Transition, onClick: () -> Unit) {
    val label = stringResource(transition.label())
    val description = stringResource(R.string.part_gap_desc, from, to, label)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        AssistChip(
            onClick = onClick,
            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
            leadingIcon = { Icon(Icons.Filled.SwapVert, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
            modifier = Modifier.heightIn(max = 32.dp).semantics { contentDescription = description },
        )
    }
}

/** One setting for every gap at once. */
@Composable
internal fun AllGapsRow(current: Transition?, onPick: (Transition) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.part_all_gaps), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Transition.entries.forEach { transition ->
                FilterChip(
                    selected = current == transition,
                    onClick = { onPick(transition) },
                    label = { Text(stringResource(transition.label())) },
                )
            }
        }
    }
}

/** The Finish step's Text row: how many, and a button into the sheet. */
@Composable
internal fun TextRow(count: Int, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.part_text), style = MaterialTheme.typography.bodyLarge)
            Text(
                if (count == 0) stringResource(R.string.part_text_none) else pluralStringResource(R.plurals.part_text_count, count, count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = onOpen) {
            Text(stringResource(if (count == 0) R.string.part_text_add else R.string.part_text_edit))
        }
    }
}

/** The text sheet (§37a.2): each overlay's words, place, style and time on the part. */
@Composable
internal fun PartTextSheet(state: PartUiState, viewModel: PartViewModel) {
    val total = state.totalMs.coerceAtLeast(1L)
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.part_text), style = MaterialTheme.typography.titleMedium)
        state.texts.forEachIndexed { index, text ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = text.text,
                            onValueChange = { viewModel.updateText(index, it) },
                            placeholder = { Text(stringResource(R.string.part_text_hint)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { viewModel.removeText(index) }) {
                            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.part_text_remove))
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextPosition.entries.forEach { position ->
                            FilterChip(
                                selected = text.position == position,
                                onClick = { viewModel.setTextPosition(index, position) },
                                label = { Text(stringResource(position.label())) },
                            )
                        }
                        TextStyle.entries.forEach { style ->
                            FilterChip(
                                selected = text.style == style,
                                onClick = { viewModel.setTextStyle(index, style) },
                                label = { Text(stringResource(style.label())) },
                            )
                        }
                    }
                    val start = text.startMs.coerceIn(0L, total)
                    val end = text.endMs.coerceIn(start, total)
                    Text(
                        stringResource(R.string.part_text_when, formatDuration(start), formatDuration(end)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TrimTrack(
                        range = start.toFloat()..end.toFloat(),
                        valueRange = 0f..total.toFloat(),
                        playheadFraction = start.toFloat() / total,
                        onValueChange = { range -> viewModel.setTextTiming(index, range.start.toLong(), range.endInclusive.toLong()) },
                        onValueChangeFinished = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (state.texts.size >= PartPlan.MAX_TEXTS) {
            Text(stringResource(R.string.part_text_cap), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        } else {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = { viewModel.addText() },
                    label = { Text(stringResource(R.string.part_text_add)) },
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
                )
                state.spots.forEach { spot ->
                    AssistChip(
                        onClick = { viewModel.addSpotText(spot) },
                        label = { Text(stringResource(R.string.part_text_spot, spot)) },
                        leadingIcon = { Icon(Icons.Filled.Place, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
                    )
                }
            }
        }
        Button(onClick = viewModel::closeTextSheet, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.part_text_done))
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** The Finish step's look: three chips and a still of the first clip through it (§37a.3). */
@Composable
internal fun LookPicker(state: PartUiState, viewModel: PartViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.part_look), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PartLook.entries.forEach { look ->
                FilterChip(
                    selected = state.look == look,
                    onClick = { viewModel.setLook(look) },
                    label = { Text(stringResource(look.label())) },
                )
            }
        }
        when (state.look) {
            PartLook.FISHEYE -> R.string.part_look_fisheye_hint
            PartLook.ANALOG -> R.string.part_look_analog_hint
            PartLook.NONE -> null
        }?.let { hint ->
            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val first = state.rows.firstOrNull()
        if (state.look != PartLook.NONE && first != null) {
            LookStill(first, state.look, fills = state.firstClipFillsAnalog)
        }
        if (state.lookDropped) {
            Text(stringResource(R.string.part_look_dropped), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** One frame from the middle of [row]'s cut, through [look] on the CPU ([LookPreview]). */
@Composable
private fun LookStill(row: PartRow, look: PartLook, fills: Boolean) {
    val context = LocalContext.current
    val frames = remember { FrameExtractor(context.applicationContext) }
    var still by remember { mutableStateOf<ImageBitmap?>(null) }
    val atMs = row.candidate.rangeStartInFileMs + (row.inMs + row.outMs) / 2
    LaunchedEffect(row.candidate.filePath, atMs, look, fills) {
        still = null
        val frame = frames.frameAt(Uri.fromFile(File(row.candidate.filePath)), atMs, maxSize = PREVIEW_SIZE) ?: return@LaunchedEffect
        still = withContext(Dispatchers.Default) {
            val pixels = IntArray(frame.width * frame.height)
            frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            val out = LookPreview.apply(look, PreviewFrame(frame.width, frame.height, pixels), fills)
            Bitmap.createBitmap(out.pixels, out.width, out.height, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
    }
    val lookName = stringResource(look.label())
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 120.dp, max = 220.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        still?.let { image ->
            Image(
                bitmap = image,
                contentDescription = stringResource(R.string.part_look_preview, lookName),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private const val PREVIEW_SIZE = 360

internal fun ClipSpeed.label(): Int = when (this) {
    ClipSpeed.NORMAL -> R.string.part_speed_normal
    ClipSpeed.HALF -> R.string.part_speed_half
    ClipSpeed.QUARTER -> R.string.part_speed_quarter
}

/** CROSSFADE is a quick fade when crossfades cannot overlap ([PartPlan.CROSSFADE_OVERLAPS]). */
internal fun Transition.label(): Int = when (this) {
    Transition.CUT -> R.string.part_gap_cut
    Transition.CROSSFADE -> if (PartPlan.CROSSFADE_OVERLAPS) R.string.part_gap_crossfade else R.string.part_gap_quick_fade
    Transition.DIP_TO_BLACK -> R.string.part_gap_dip
}

private fun TextPosition.label(): Int = when (this) {
    TextPosition.TOP -> R.string.part_text_top
    TextPosition.MIDDLE -> R.string.part_text_middle
    TextPosition.BOTTOM -> R.string.part_text_bottom
}

private fun TextStyle.label(): Int = when (this) {
    TextStyle.STICKER -> R.string.part_text_sticker
    TextStyle.PLAIN -> R.string.part_text_plain
}

internal fun PartLook.label(): Int = when (this) {
    PartLook.NONE -> R.string.part_look_none
    PartLook.FISHEYE -> R.string.part_look_fisheye
    PartLook.ANALOG -> R.string.part_look_analog
}
