package dev.forgesworn.skative.ui.support

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.protocol.SkativeProject
import dev.forgesworn.skative.protocol.SupporterStatus

/**
 * Every badge this device holds, for a screen that names several pubkeys.
 *
 * A composable read of one shared flow rather than a field on each of the six
 * view models that want it: the badge is a fact about a pubkey and not about
 * any one screen, and threading it through six state classes would be six
 * places for it to go stale.
 *
 * Empty on an unconfigured build, so every call site below renders nothing
 * without having to ask.
 */
@Composable
fun rememberSupporters(): Map<String, SupporterStatus> {
    if (!SkativeProject.isConfigured) return emptyMap()
    val context = androidx.compose.ui.platform.LocalContext.current
    val container = androidx.compose.runtime.remember {
        dev.forgesworn.skative.data.SkativeContainer.get(context.applicationContext)
    }
    val supporters by container.support.observeSupporters()
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    return supporters
}

/**
 * The supporter badge, wherever a pubkey is named (decisions-v0.2 §13, §14).
 *
 * Small and quiet on purpose. A badge is a thank-you, not an advert: it earns
 * one icon and, where there is room, an amount. It never outranks the name it
 * sits beside, and it never appears at all on a build with no project key --
 * a badge that could not be verified would be decoration.
 */
@Composable
fun SupporterBadge(status: SupporterStatus?, showAmount: Boolean = false) {
    if (!SkativeProject.isConfigured || status?.isSupporter != true) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.Bolt,
            contentDescription = "Supporter",
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(16.dp),
        )
        if (showAmount && status.totalSats > 0) {
            Text(
                sats(status.totalSats),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

/**
 * "Cheapskate", tongue in cheek (§13).
 *
 * Deliberately narrow, and the narrowness is what keeps it a joke rather than
 * a shaming: it appears only on a business that has **claimed** its listing --
 * so it is always a shop that has chosen to be here, never one that has never
 * heard of us -- and never on a rider. The caller works out whether it applies;
 * `Supporters.isCheapskate` is the one place that rule lives.
 */
@Composable
fun CheapskateLabel(show: Boolean) {
    if (!SkativeProject.isConfigured || !show) return
    Text(
        "Cheapskate",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
