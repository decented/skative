package dev.forgesworn.skative.ui.common

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.ui.theme.Ink
import dev.forgesworn.skative.ui.theme.OnSketchyAmberDark
import dev.forgesworn.skative.ui.theme.OnSketchyAmberLight
import dev.forgesworn.skative.ui.theme.SketchyAmberDark
import dev.forgesworn.skative.ui.theme.SketchyAmberLight

/**
 * One place that says how an outcome is worded (decisions-v0.2 §20a, §30).
 *
 * There are four outcomes now and five screens that name them -- the tag
 * step, the clip sheet, the Bag, the Timeline and both feeds -- and the way
 * the two-outcome version of this was written, as `if (landed) A else B` at
 * every one of those sites, is exactly what silently turned a fail into a bail
 * wherever a site was missed. A `when` over the enum cannot be added to
 * without every caller failing to compile, which is the point.
 */
@StringRes
fun Outcome.labelRes(): Int = when (this) {
    Outcome.LANDED -> R.string.outcome_landed
    Outcome.BAIL -> R.string.outcome_bail
    Outcome.FAIL -> R.string.outcome_fail
    Outcome.SKETCHY -> R.string.outcome_sketchy
}

/** The same for the wire's outcome, which is what a remote clip carries. */
@StringRes
fun ClaimOutcome.labelRes(): Int = when (this) {
    ClaimOutcome.LANDED -> R.string.outcome_landed
    ClaimOutcome.BAIL -> R.string.outcome_bail
    ClaimOutcome.FAIL -> R.string.outcome_fail
    ClaimOutcome.SKETCHY -> R.string.outcome_sketchy
}

/**
 * The badge a not-landed clip wears, wherever it is shown.
 *
 * Draws nothing at all for a landed clip: "Landed" on every square would be
 * noise, and the Bag's own grid already says what a rider can do. Shared so
 * that the Bag, both feeds and the player cannot drift into saying "Bail" for
 * a fail, which is what three copies of an `if` did.
 *
 * Bail and Fail keep the tint they always had -- one shared
 * `tertiaryContainer` -- and Sketchy is the first outcome to need a colour of
 * its own (§30, owner's request): amber, picked here in the `when` that
 * already forces every caller to handle a new outcome, rather than an inline
 * `Color(0x…)` at a call site.
 */
@Composable
fun OutcomeBadge(outcome: ClaimOutcome, modifier: Modifier = Modifier) {
    if (outcome == ClaimOutcome.LANDED) return
    val dark = MaterialTheme.colorScheme.background == Ink
    val (container, content) = when (outcome) {
        ClaimOutcome.LANDED -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        ClaimOutcome.BAIL, ClaimOutcome.FAIL ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        ClaimOutcome.SKETCHY ->
            if (dark) SketchyAmberDark to OnSketchyAmberDark else SketchyAmberLight to OnSketchyAmberLight
    }
    Surface(
        color = container,
        shape = RoundedCornerShape(50),
        modifier = modifier,
    ) {
        Text(
            text = stringResource(outcome.labelRes()),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/** The same, for the rider's own claims, which carry :core's outcome. */
@Composable
fun OutcomeBadge(outcome: Outcome, modifier: Modifier = Modifier) {
    OutcomeBadge(
        outcome = when (outcome) {
            Outcome.LANDED -> ClaimOutcome.LANDED
            Outcome.BAIL -> ClaimOutcome.BAIL
            Outcome.FAIL -> ClaimOutcome.FAIL
            Outcome.SKETCHY -> ClaimOutcome.SKETCHY
        },
        modifier = modifier,
    )
}
