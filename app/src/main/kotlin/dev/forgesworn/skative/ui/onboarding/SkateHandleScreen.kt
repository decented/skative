package dev.forgesworn.skative.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.identity.handleAfterSuggestion

/** Confirms a new login's skate handle, prefilling its public name when available. */
@Composable
fun SkateHandleScreen(initialHandle: String? = null, onSaved: (String) -> Unit) {
    var handle by rememberSaveable { mutableStateOf(initialHandle.orEmpty()) }
    // A name can arrive after the screen has shown. It fills the box only if
    // the rider has not typed: never over their own words.
    var typed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(initialHandle) { handle = handleAfterSuggestion(handle, typed, initialHandle) }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "What should we call you?",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = if (initialHandle.isNullOrBlank()) {
                    "Pick a skate handle. You can change it any time in Identity."
                } else {
                    "This name comes from your My Signet identity. Keep it or choose a skate handle. " +
                        "You can change it any time in Identity."
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
            )
            OutlinedTextField(
                value = handle,
                onValueChange = { handle = it; typed = true },
                label = { Text("Skate handle") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            )
            Button(
                onClick = { onSaved(handle.trim()) },
                enabled = handle.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Continue")
            }
        }
    }
}
