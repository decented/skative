package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * "3 things waiting to send", while My Signet is not answering (decisions
 * v0.2 §45).
 *
 * Everything the rider sends is signed by My Signet, and the queue holds it
 * rather than failing while Signet is quiet. This is the one place that says
 * so, with the one thing that usually fixes it. Nothing at all when nothing
 * is waiting.
 */
@Composable
fun PendingSendsLine(count: Int, onOpenMySignet: () -> Unit, modifier: Modifier = Modifier) {
    if (count <= 0) return
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 8.dp),
        ) {
            Text(
                text = pendingSendsText(count),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenMySignet) { Text("Open My Signet") }
        }
    }
}

/** The line's words, for [count] things. */
fun pendingSendsText(count: Int): String =
    if (count == 1) "1 thing waiting to send" else "$count things waiting to send"
