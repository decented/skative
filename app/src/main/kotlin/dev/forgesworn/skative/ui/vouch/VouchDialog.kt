package dev.forgesworn.skative.ui.vouch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.protocol.VouchMethod

/**
 * The ways of vouching, and the one qualifier.
 *
 * "I watched this" needs the clip, so it is offered only when there is one to
 * watch. "I saw this in person" needs nothing at all, which is why it is in
 * the MVP at all (decisions v0.2 section 2, resolution 3).
 *
 * [canConfirmFilmed] adds a third, above both and only for one person: the
 * rider the claim names as its filmer (§3). It is the same
 * witnessed-in-person vouch, with §15's `role` = `filmer` on it -- somebody
 * who was behind the camera did not merely watch, and their word is the layer
 * of proof that a clip was filmed by a person and not made by a machine. It
 * is offered to nobody else, because nobody else can honestly tap it.
 *
 * When it is on, the other two are demoted to outlines: for the filmer, "I
 * filmed this" is the answer, and the other two are what is left.
 *
 * [busy] is true from the moment either button is tapped until the vouch has
 * signed and queued (review round 6, P3): both buttons carried no such gate,
 * so a rider who tapped "I saw this in person" and then, before the dialog
 * closed, "I watched this — it counts" queued two kind 31000s for the same
 * claim with two different `method`s -- and §2 resolution 4 gives no way to
 * take either back.
 */
@Composable
fun VouchDialog(
    title: String,
    canWatchVideo: Boolean,
    busy: Boolean = false,
    canConfirmFilmed: Boolean = false,
    onDismiss: () -> Unit,
    onVouch: (VouchMethod, Boolean) -> Unit,
    onFilmed: (Boolean) -> Unit = {},
) {
    var clean by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "A vouch is your word that it happened. There is no way to say it did not — " +
                        "if you are not sure, do not vouch.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = clean, onCheckedChange = { clean = it }, enabled = !busy)
                    Text("Landed clean", style = MaterialTheme.typography.bodyMedium)
                }
                if (canConfirmFilmed) {
                    Button(onClick = { onFilmed(clean) }, enabled = !busy, modifier = Modifier) {
                        Text(stringResource(R.string.vouch_filmed_it))
                    }
                    Text(
                        stringResource(R.string.vouch_filmed_it_explainer),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = { onVouch(VouchMethod.WITNESSED_IN_PERSON, clean) },
                        enabled = !busy,
                    ) { Text("I saw this in person") }
                } else {
                    Button(
                        onClick = { onVouch(VouchMethod.WITNESSED_IN_PERSON, clean) },
                        enabled = !busy,
                        modifier = Modifier,
                    ) { Text("I saw this in person") }
                }
                if (canWatchVideo) {
                    OutlinedButton(onClick = { onVouch(VouchMethod.WATCHED_VIDEO, clean) }, enabled = !busy) {
                        Text("I watched this — it counts")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
