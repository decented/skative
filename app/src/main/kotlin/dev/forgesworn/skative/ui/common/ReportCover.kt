package dev.forgesworn.skative.ui.common

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.ContentFilter
import dev.forgesworn.skative.protocol.FlagReason
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.FineReceipt
import dev.forgesworn.skative.social.TrustedReporters
import kotlinx.coroutines.launch

/**
 * A feed item's verdict and what it needs to be acted on, carried by a page
 * of the player's deck and by the small lists (a place's page): the item's
 * key (see [dev.forgesworn.skative.social.ReportItems]), the filter's
 * [verdict], and the sharer's own "not for under-18s" tag.
 */
data class ClipFlag(
    val itemKey: String,
    val verdict: Verdict,
    val contentWarningU18: Boolean = false,
)

/** Who is behind a flag, as the reason line says it. */
sealed interface FlagWho {
    /** One or more people the rider trusts, who cannot be named (no longer in the list). */
    data object Friend : FlagWho

    /** Trusted reporters by name; [includesMe] adds the rider's own report as "you". */
    data class Named(val names: List<String>, val includesMe: Boolean) : FlagWho

    /** Strangers, only counted. */
    data class Strangers(val count: Int) : FlagWho

    /** Nobody reported it: the sharer's own "not for under-18s". */
    data object SharerTag : FlagWho
}

/**
 * The rules behind the covers, pure so they can be tested: when a verdict
 * covers the item, whether the rider may lift the cover, whether they are
 * offered "It's fine", and who the reason line names (a reporter is named
 * only if the rider trusts them; strangers are counted).
 */
object FlagLine {
    fun reasonOf(verdict: Verdict): FlagReason? = when (verdict) {
        Verdict.Show -> null
        is Verdict.ShowWithNote -> verdict.reason
        is Verdict.Blur -> verdict.reason
        is Verdict.Hide -> verdict.reason
    }

    /** Blur and Hide put a cover over the item (Hide only ever reaches a single-clip view or a deck's opened clip). */
    fun covers(verdict: Verdict): Boolean = verdict is Verdict.Blur || verdict is Verdict.Hide

    /**
     * A dependant cannot lift a Hide, nor a Blur at tier A or B (a stranger blur included): the warning has no
     * Show. A Blur at tier C keeps it, and adults can always.
     */
    fun canShow(verdict: Verdict, dependant: Boolean): Boolean =
        !(verdict is Verdict.Hide && dependant) && ContentFilter.canShow(verdict, dependant)

    /** Whether the cover can be a real blur: `Modifier.blur` does nothing below Android 12. */
    fun canBlur(sdk: Int = android.os.Build.VERSION.SDK_INT): Boolean = sdk >= android.os.Build.VERSION_CODES.S

    /** "It's fine" is offered on something flagged, unless a dependant may not overrule that tier. */
    fun canFine(verdict: Verdict, dependant: Boolean): Boolean =
        verdict !is Verdict.Show && ContentFilter.canOverride(verdict, dependant)

    fun who(reason: FlagReason, reporters: TrustedReporters): FlagWho = when {
        reason.selfTaggedU18 && reason.count == 0 -> FlagWho.SharerTag
        !reason.trusted -> FlagWho.Strangers(reason.count)
        reporters.names.isNotEmpty() || reporters.includesMe -> FlagWho.Named(reporters.names, reporters.includesMe)
        else -> FlagWho.Friend
    }

    @StringRes
    fun labelRes(type: ReportType): Int = when (type) {
        ReportType.ILLEGAL -> R.string.report_type_illegal
        ReportType.MALWARE -> R.string.report_type_malware
        ReportType.NUDITY -> R.string.report_type_nudity
        ReportType.HARASSMENT -> R.string.report_type_harassment
        ReportType.VIOLENCE -> R.string.report_type_violence
        ReportType.PROFANITY -> R.string.report_type_profanity
        ReportType.SPAM -> R.string.report_type_spam
        ReportType.IMPERSONATION -> R.string.report_type_impersonation
        ReportType.OTHER -> R.string.report_type_other
    }

    /** The help line shown under a selected chip, for the types that have one. */
    @StringRes
    fun helpRes(type: ReportType): Int? = when (type) {
        ReportType.ILLEGAL -> R.string.report_help_illegal
        ReportType.MALWARE -> R.string.report_help_malware
        ReportType.NUDITY -> R.string.report_help_nudity
        ReportType.HARASSMENT -> R.string.report_help_harassment
        ReportType.VIOLENCE -> R.string.report_help_violence
        else -> null
    }
}

@Composable
fun reportLabel(type: ReportType): String = stringResource(FlagLine.labelRes(type))

/** "a friend", "Ada, you", or "3 people you don't know". */
@Composable
private fun whoText(who: FlagWho): String = when (who) {
    FlagWho.Friend -> stringResource(R.string.flag_by_friend)
    is FlagWho.Named -> {
        val you = stringResource(R.string.flag_by_you)
        (who.names + listOfNotNull(you.takeIf { who.includesMe })).joinToString(", ")
    }
    is FlagWho.Strangers -> pluralStringResource(R.plurals.flag_by_strangers, who.count, who.count)
    FlagWho.SharerTag -> ""
}

/** The reason line, "Reported as Bullying by a friend", for a flagged [verdict]; null when nothing is flagged. */
@Composable
fun rememberFlagLine(itemKey: String, verdict: Verdict): String? {
    val reason = FlagLine.reasonOf(verdict) ?: return null
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val reporters by produceState(TrustedReporters(emptyList(), false), itemKey, reason.trusted) {
        value = if (reason.trusted) container.reportFilter.trustedReporters(itemKey) else TrustedReporters(emptyList(), false)
    }
    val who = FlagLine.who(reason, reporters)
    if (who == FlagWho.SharerTag) return stringResource(R.string.flag_u18_line)
    val labels = reason.types.map { reportLabel(it) }.joinToString(", ")
    return stringResource(R.string.flag_blur_line, labels, whoText(who))
}

@Composable
fun rememberIsDependant(): Boolean {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    // Until the cached stage has been read, assume the stricter answer: a dependant's cover must not offer Show
    // on the first frame.
    val dependant by container.reportFilter.dependant.collectAsStateWithLifecycle(initialValue = true)
    return dependant
}

/** One item's cover state: whether the rider pressed Show, and the "It's fine" they can still Undo. */
@Stable
class FlagState {
    var revealed by mutableStateOf(false)
    var receipt by mutableStateOf<FineReceipt?>(null)
}

@Composable
fun rememberFlagState(key: Any): FlagState = remember(key) { FlagState() }

/**
 * The cover itself: the reason, and Show (or, for a dependant on something
 * hidden, only the warning). [onDark] for the player, which draws over black.
 */
@Composable
fun FlagCover(
    line: String?,
    canShow: Boolean,
    onShow: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onDark: Boolean = false,
) {
    val scrim = if (onDark) Color.Black.copy(alpha = 0.88f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.86f)
    val text = if (onDark) Color.White else MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .background(scrim)
            // The cover takes the taps: what is under it is not to be opened by a stray one.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(if (compact) 6.dp else 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!compact) {
            Icon(Icons.Filled.VisibilityOff, contentDescription = null, tint = text, modifier = Modifier.size(24.dp))
        }
        if (line != null) {
            Text(
                line,
                style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodyMedium,
                color = text,
                textAlign = TextAlign.Center,
                maxLines = if (compact) 3 else Int.MAX_VALUE,
            )
        }
        if (canShow) {
            TextButton(onClick = onShow) { Text(stringResource(R.string.flag_show)) }
        } else {
            Text(
                stringResource(R.string.flag_hidden_for_you),
                style = MaterialTheme.typography.bodySmall,
                color = text,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Under an item the rider has seen past a cover (or that carries a note): the
 * reason line, with "It's fine" when they may say so, and after it "Marked as
 * fine . Undo". Draws nothing when there is nothing to say.
 */
@Composable
fun FlagFineRow(
    itemKey: String,
    verdict: Verdict,
    state: FlagState,
    modifier: Modifier = Modifier,
    contentWarningU18: Boolean = false,
    onDark: Boolean = false,
) {
    val container = SkativeContainer.get(LocalContext.current.applicationContext)
    val scope = rememberCoroutineScope()
    val dependant = rememberIsDependant()
    val textColor = if (onDark) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    val receipt = state.receipt
    if (receipt != null) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.flag_fine_done),
                style = MaterialTheme.typography.bodySmall,
                color = textColor,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                state.receipt = null
                scope.launch { container.reportFilter.undoFine(receipt) }
            }) { Text(stringResource(R.string.flag_undo)) }
        }
        return
    }
    val showNote = verdict is Verdict.ShowWithNote
    val showFine = FlagLine.covers(verdict) && state.revealed
    if (!showNote && !showFine) return
    val line = rememberFlagLine(itemKey, verdict)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            line.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = textColor,
            modifier = Modifier.weight(1f),
        )
        if (showFine && FlagLine.canFine(verdict, dependant)) {
            TextButton(onClick = {
                scope.launch { state.receipt = container.reportFilter.markFine(itemKey, contentWarningU18) }
            }) { Text(stringResource(R.string.flag_fine)) }
        }
    }
}

/**
 * Wraps one card (or one block of a sheet): blurred under the reason and Show
 * for a Blur, the item as it is with a small reason line for a note, and
 * after Show the "It's fine" row. For a dependant, a Hide has no Show and its
 * content is not even composed under the cover.
 */
@Composable
fun FlagGate(
    itemKey: String,
    verdict: Verdict,
    modifier: Modifier = Modifier,
    contentWarningU18: Boolean = false,
    compact: Boolean = false,
    state: FlagState = rememberFlagState(itemKey),
    content: @Composable () -> Unit,
) {
    val dependant = rememberIsDependant()
    val canShow = FlagLine.canShow(verdict, dependant)
    // Where Show is not allowed, a Show pressed earlier (the first frame, before the stage was known) lifts nothing.
    val covered = FlagLine.covers(verdict) && (!state.revealed || !canShow)
    Column(modifier) {
        if (covered && (!canShow || !FlagLine.canBlur())) {
            // No Show for a dependant, or no real blur on this Android (10 and 11): the content is not composed
            // at all under the cover, so nothing flagged shows through a scrim.
            FlagCover(
                line = rememberFlagLine(itemKey, verdict),
                canShow = canShow,
                onShow = { if (canShow) state.revealed = true },
                compact = compact,
                modifier = Modifier.fillMaxWidth().heightIn(min = if (compact) 64.dp else 96.dp),
            )
        } else {
            Box {
                Box(if (covered) Modifier.blur(24.dp) else Modifier) { content() }
                if (covered) {
                    FlagCover(
                        line = rememberFlagLine(itemKey, verdict),
                        canShow = true,
                        onShow = { state.revealed = true },
                        compact = compact,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
        if (!compact) {
            FlagFineRow(itemKey, verdict, state, Modifier.padding(horizontal = 4.dp), contentWarningU18)
        }
    }
}
