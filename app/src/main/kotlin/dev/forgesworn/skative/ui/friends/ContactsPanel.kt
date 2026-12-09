package dev.forgesworn.skative.ui.friends

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R
import dev.forgesworn.skative.contacts.ContactsDirectoryState
import dev.forgesworn.skative.data.AppContainer
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Nip46
import dev.forgesworn.skative.ui.identity.SecureWhileShown
import dev.forgesworn.skative.ui.identity.launchMySignet
import dev.forgesworn.skative.ui.identity.openMySignet
import kotlinx.coroutines.launch

internal const val CHILD_PHONE_CONTACTS_NOTE = "On a child's phone, a guardian approves this from their own My Signet."

/** Signet keeps the contact book and performs the in-person verification. */
@Composable
internal fun ContactsPanel(container: AppContainer, state: ContactsDirectoryState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showing by remember { mutableStateOf(false) }
    LaunchedEffect(state.pairingLink) {
        state.pairingLink?.let { launchMySignet(context, Uri.parse(it)) }
    }
    fun openSignet() {
        state.pairingLink?.let { launchMySignet(context, Uri.parse(it)) } ?: openMySignet(context)
    }
    val connected = state.pairing != null && !state.contacts.revoked && state.pairingCode == null && state.blocksAvailable
    if (connected && !state.busy && state.pairingLink == null && state.error == null && state.message == null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ux_signet_connected), style = MaterialTheme.typography.labelLarge)
                Text(
                    stringResource(R.string.ux_signet_contacts),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { showing = true }, enabled = !state.busy) {
                Text(stringResource(R.string.ux_manage))
            }
        }
    } else {
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (connected) "My Signet contacts" else "Connect My Signet contacts", style = MaterialTheme.typography.titleSmall)
                Text("Kin and Kith are friends. Private clips go to Kin.", style = MaterialTheme.typography.bodySmall)
                state.pairingCode?.let { Text("Enter $it in My Signet to finish.") }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (state.busy) Text("Waiting for My Signet…", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = { showing = true }, enabled = !state.busy) {
                        Text(if (connected) "Connection" else "Connect")
                    }
                    TextButton(onClick = ::openSignet) { Text("Open My Signet") }
                }
            }
        }
    }
    if (showing) {
        SecureWhileShown()
        fun dismiss() { showing = false; container.contacts.cancelPairing() }
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text("My Signet contacts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Approve Skative in My Signet to use your contacts, their circles and your blocks. Invites finish there too.")
                    // A child's My Signet cannot approve this itself; "open My Signet to approve" would be wrong there.
                    Text(CHILD_PHONE_CONTACTS_NOTE, style = MaterialTheme.typography.bodySmall)
                    if (state.pairingCode == null) {
                        // My Signet ticks only the first box; the Friends list needs three.
                        Text(
                            "In My Signet, tick names, Kin/Kith labels and blocks (and both invite boxes to swap invites) before you approve.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    state.pairingCode?.let {
                        Text(it, style = MaterialTheme.typography.headlineLarge)
                        Text("Type this code into My Signet, then come back and tap I've entered it.")
                    }
                    if (state.busy) Text("Waiting for My Signet…")
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(onClick = ::openSignet) { Text("Open My Signet") }
                }
            },
            confirmButton = {
                if (state.pairingCode != null) {
                    TextButton(onClick = { scope.launch { container.contacts.confirmCodeEntered() } }) { Text("I've entered it") }
                }
                else TextButton(enabled = !state.busy, onClick = {
                    val relay = container.identity.signetConnection.value?.bunkerUri
                        ?.let(Nip46::parseBunkerUri)?.relays?.firstOrNull() ?: RelayPool.DEFAULT_RELAYS.first()
                    scope.launch { container.signetReconnect.nudge(); container.contacts.beginPairing(relay) }
                }) { Text(if (state.pairing == null) "Connect" else "Reconnect contacts") }
            },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("Done") } },
        )
    }
}
