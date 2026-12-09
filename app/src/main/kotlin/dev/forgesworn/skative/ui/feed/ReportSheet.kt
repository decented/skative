@file:OptIn(ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.feed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.social.ReportPreview
import dev.forgesworn.skative.social.ReportResult
import dev.forgesworn.skative.social.ReportTarget
import dev.forgesworn.skative.data.db.MyReportEntity
import dev.forgesworn.skative.ui.common.FlagLine
import dev.forgesworn.skative.ui.common.reportLabel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

sealed interface ReportPreviewState {
    data object Loading : ReportPreviewState
    data object Failed : ReportPreviewState
    data class Ready(val preview: ReportPreview) : ReportPreviewState
}

/** A failed audience check never grants permission to send. Retry performs a fresh check. */
internal suspend fun loadReportPreview(load: suspend () -> ReportPreview): ReportPreviewState = try {
    ReportPreviewState.Ready(load())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    ReportPreviewState.Failed
}

internal fun reportForTarget(reports: List<MyReportEntity>, target: ReportTarget): MyReportEntity? = reports.firstOrNull {
    it.targetPubkey.equals(target.authorPubkey, ignoreCase = true) && when {
        target.address != null -> it.targetAddress == target.address
        target.eventId != null -> it.targetEventId == target.eventId
        else -> it.targetAddress == null && it.targetEventId == null
    }
}

/** The completed action opens the actual report, including its reason and withdrawal. */
@Composable
fun ReportAction(target: ReportTarget, authorName: String, onSent: () -> Unit = {}) {
    val container = SkativeContainer.get(LocalContext.current.applicationContext)
    val reports by produceState<List<MyReportEntity>?>(null, container) {
        container.reports.observeMine().collect { value = it }
    }
    var showing by remember(target) { mutableStateOf(false) }
    TextButton(enabled = reports != null, onClick = { showing = true }) {
        Text(stringResource(if (reports?.let { reportForTarget(it, target) } == null) R.string.remote_report else R.string.report_yours))
    }
    if (showing) ReportSheet(target, authorName, onDismiss = { showing = false }, onSent = { showing = false; onSent() })
}

/** What the report sheet offers, pure so the order and the tiers can be tested. */
object ReportSheetRules {
    /** The chips by tier, in the order A, B, C, and within a tier in the order the copy table gives them. */
    val groups: List<Pair<ReportTier, List<ReportType>>> = listOf(
        ReportTier.A to listOf(ReportType.ILLEGAL, ReportType.MALWARE),
        ReportTier.B to listOf(ReportType.NUDITY, ReportType.HARASSMENT, ReportType.VIOLENCE),
        ReportTier.C to listOf(ReportType.PROFANITY, ReportType.SPAM, ReportType.IMPERSONATION, ReportType.OTHER),
    )

    /** The header over a tier's chips. */
    fun tierLabelRes(tier: ReportTier): Int = when (tier) {
        ReportTier.A -> R.string.report_tier_a
        ReportTier.B -> R.string.report_tier_b
        ReportTier.C -> R.string.report_tier_c
    }

    /** Whether Report may be tapped: not while sending, and not for a report that would be refused for naming no item. */
    fun canSend(preview: ReportPreview?, busy: Boolean): Boolean = !busy && preview != null && !preview.needsItem

    fun canSend(state: ReportPreviewState, busy: Boolean): Boolean =
        canSend((state as? ReportPreviewState.Ready)?.preview, busy)
}

/**
 * The report sheet (report abuse v1a, "UI"): chips by tier with the selected
 * one's help line, an optional note, what will happen to the report ("Only
 * <author> is told" or "Reports are public and signed by you"), the "a lot"
 * warning, and the daily-limit refusal. It sends through the publisher itself;
 * [onSent] runs once the report is queued.
 */
@Composable
fun ReportSheet(
    target: ReportTarget,
    authorName: String,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    val context = LocalContext.current
    val container = SkativeContainer.get(context.applicationContext)
    val scope = rememberCoroutineScope()
    var type by rememberSaveable { mutableStateOf(ReportType.OTHER) }
    // rememberSaveable: the note is what makes a report useful, so a dark-mode or
    // font-size change must not lose it.
    var note by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var dailyLimit by remember { mutableStateOf<Int?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var previewAttempt by remember(target) { mutableStateOf(0) }
    var previewState by remember(target, previewAttempt) { mutableStateOf<ReportPreviewState>(ReportPreviewState.Loading) }
    LaunchedEffect(target, previewAttempt) {
        previewState = loadReportPreview { container.publisher.previewReport(target) }
    }
    val preview = (previewState as? ReportPreviewState.Ready)?.preview
    val reports by produceState<List<MyReportEntity>?>(null, container) {
        container.reports.observeMine().collect { value = it }
    }
    val existing = reports?.let { reportForTarget(it, target) }
    var editing by remember(target) { mutableStateOf(false) }
    val aLot by produceState(false, target.authorPubkey) {
        value = runCatching { container.reports.reportedALot(target.authorPubkey) }.getOrDefault(false)
    }

    if (existing != null && !editing) {
        AlertDialog(
            onDismissRequest = { if (!busy) onDismiss() },
            title = { Text(stringResource(R.string.report_yours)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(reportLabel(ReportType.fromTag(existing.type) ?: ReportType.OTHER))
                    Text(stringResource(if (existing.isPrivate) R.string.reports_private else R.string.report_public))
                    if (existing.note.isNotBlank()) Text(existing.note)
                    existing.secondLookAt?.let { Text(stringResource(R.string.reports_second_look, authorName)) }
                    Text(stringResource(R.string.report_withdraw_hint), style = MaterialTheme.typography.bodySmall)
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    TextButton(enabled = !busy, onClick = { type = ReportType.fromTag(existing.type) ?: ReportType.OTHER; note = existing.note; editing = true }) {
                        Text(stringResource(R.string.report_edit))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            container.reports.withdraw(existing.id)
                            container.outbox.kick()
                            android.widget.Toast.makeText(context, context.getString(R.string.report_withdraw_queued), android.widget.Toast.LENGTH_SHORT).show()
                            onDismiss()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failure = context.getString(R.string.report_action_failed) }
                        finally { busy = false }
                    }
                }) { Text(stringResource(R.string.report_withdraw)) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.done)) } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.report_sheet_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (previewState) {
                    ReportPreviewState.Loading -> Text(stringResource(R.string.report_checking_audience))
                    ReportPreviewState.Failed -> {
                        Text(stringResource(R.string.report_audience_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { previewAttempt += 1 }) { Text(stringResource(R.string.retry)) }
                    }
                    is ReportPreviewState.Ready -> Unit
                }
                failure?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                preview?.let {
                    Text(
                        if (it.isPrivate) stringResource(R.string.report_will_be_private, authorName)
                        else stringResource(R.string.report_will_be_public),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                ReportSheetRules.groups.forEach { (tier, types) ->
                    Text(
                        stringResource(ReportSheetRules.tierLabelRes(tier)),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        types.forEach { candidate ->
                            FilterChip(
                                selected = type == candidate,
                                onClick = { type = candidate },
                                label = { Text(reportLabel(candidate)) },
                            )
                        }
                    }
                }
                FlagLine.helpRes(type)?.let {
                    Text(stringResource(it), style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(280) },
                    label = { Text(stringResource(R.string.report_note_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (aLot) {
                    Text(
                        stringResource(R.string.report_a_lot, authorName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (preview?.needsItem == true) {
                    Text(
                        stringResource(R.string.report_needs_item),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                dailyLimit?.let {
                    Text(
                        stringResource(R.string.report_daily_limit, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = reports != null && ReportSheetRules.canSend(previewState, busy),
                onClick = send@{
                    val reviewedPreview = (previewState as? ReportPreviewState.Ready)?.preview ?: return@send
                    busy = true
                    failure = null
                    scope.launch {
                        val result = runCatching {
                            container.publisher.publishReport(target, type, note.trim(), expectedPreview = reviewedPreview)
                        }
                        busy = false
                        result.onSuccess {
                            when (it) {
                                is ReportResult.Queued -> { container.outbox.kick(); onSent() }
                                is ReportResult.DailyLimit -> dailyLimit = it.limit
                                ReportResult.AudienceChanged -> {
                                    failure = context.getString(R.string.report_audience_changed)
                                    previewState = ReportPreviewState.Loading
                                    previewAttempt += 1
                                }
                                ReportResult.NeedsItem -> {
                                    failure = context.getString(R.string.report_needs_item)
                                    previewAttempt += 1
                                }
                            }
                        }.onFailure { if (it is CancellationException) throw it; failure = context.getString(R.string.report_action_failed) }
                    }
                },
            ) { Text(stringResource(R.string.report_send)) }
        },
        dismissButton = { OutlinedButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
