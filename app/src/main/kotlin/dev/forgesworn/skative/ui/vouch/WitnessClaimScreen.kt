@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.vouch

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * "You saw this happen." The witness's side of a scanned claim code.
 *
 * There is no clip on this screen and there is not meant to be: the claim may
 * be Private and never leave its owner's phone. The only thing on offer is the
 * one vouch that needs no upload at all.
 */
@Composable
fun WitnessClaimScreen(encodedPayload: String, onDone: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: WitnessClaimViewModel = viewModel(
        key = "witness-claim-${encodedPayload.hashCode()}",
        factory = WitnessClaimViewModel.factory(application, encodedPayload),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }
    var clean by remember { mutableStateOf(false) }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbars.showSnackbar(text)
            viewModel.dismissMessage()
        }
    }

    LaunchedEffect(state.done) {
        if (state.done) onDone()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Vouch for this") },
                navigationIcon = {
                    IconButton(onClick = onDone) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        val payload = state.payload
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (payload == null) {
                Text(
                    state.error ?: "That isn't a Skative claim code.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                return@Column
            }

            Text(state.title, style = MaterialTheme.typography.headlineSmall)
            Text(
                buildString {
                    append(state.who)
                    payload.performed?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "A vouch is your word that it happened. There is no way to say it did not — " +
                    "if you are not sure, do not vouch.",
                style = MaterialTheme.typography.bodySmall,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = clean, onCheckedChange = { clean = it })
                Text("Landed clean", style = MaterialTheme.typography.bodyMedium)
            }

            Button(
                onClick = { viewModel.submit(clean) },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("I saw this in person") }

            Text(
                "This goes to them and nobody else — their clip may never have left their phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
