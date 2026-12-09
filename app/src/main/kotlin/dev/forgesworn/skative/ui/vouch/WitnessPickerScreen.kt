@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.vouch

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/** "What did you see them land?" — their claims, today's first. */
@Composable
fun WitnessPickerScreen(pubkey: String, onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: VouchViewModel = viewModel(
        key = "vouch-$pubkey",
        factory = VouchViewModel.factory(application, pubkey),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbars.showSnackbar(text)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("What did you see?") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        if (state.claims.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(padding).padding(32.dp)) {
                Text(
                    "${state.friendName.ifBlank { "They" }} hasn't published anything you can see yet. " +
                        "Once they share a claim it turns up here and you can vouch for it.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Start,
                )
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            items(state.claims, key = { it.address }) { claim ->
                ListItem(
                    headlineContent = { Text(claim.title) },
                    supportingContent = { Text(claim.performed ?: "") },
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .clickable { viewModel.select(claim) },
                    trailingContent = {
                        IconButton(onClick = { viewModel.select(claim) }) {
                            Icon(Icons.Filled.Verified, contentDescription = "Vouch")
                        }
                    },
                )
            }
        }
    }

    val selected = state.selected
    if (selected != null) {
        VouchDialog(
            title = selected.title,
            canWatchVideo = selected.clipUrl != null,
            busy = state.busy,
            // §3: the same offer as the clip sheet's, for the same one person.
            canConfirmFilmed = canConfirmFilmed(state),
            onDismiss = { viewModel.select(null) },
            onVouch = { method, clean -> viewModel.submit(method, clean) },
            onFilmed = viewModel::confirmFilmed,
        )
    }
}
