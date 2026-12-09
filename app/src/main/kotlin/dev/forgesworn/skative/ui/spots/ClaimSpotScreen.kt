@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.data.SkativeContainer

/**
 * "This park is mine": the claim flow of decisions-v0.2 §12.
 *
 * The screen is mostly instructions, on purpose. What it is asking a business
 * to do -- put a small JSON file at a fixed path on the website they already
 * own -- is the entire proof, and a page that hid it behind a wizard would
 * leave the person doing it unable to tell whether they had done it.
 *
 * The domain is never typed here. It is whatever website the spot already
 * carried, from the shipped seed or from a record older than the claim, which
 * is what stops a stranger naming a domain of their own and verifying against
 * it.
 */
@Composable
fun ClaimSpotScreen(
    spotId: String,
    onBack: () -> Unit,
    onEditAsOwner: (String) -> Unit,
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val container = androidx.compose.runtime.remember { SkativeContainer.get(application) }
    val viewModel: ClaimSpotViewModel = viewModel(
        key = "claim-$spotId",
        factory = ClaimSpotViewModel.factory(application, spotId),
    )
    val refreshAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Unit>(container.loginGate, "spot:$spotId:claim", dev.forgesworn.skative.ui.nav.SkativeDestinations.spotClaim(spotId)) { viewModel.refresh() }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current

    // Coming back from the identity screen may have attached a Signet, and the
    // screen has to notice without the rider backing out and starting again.
    LaunchedEffect(Unit) { viewModel.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Claim this spot") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(state.spotName, style = MaterialTheme.typography.headlineSmall)

            if (state.verified) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Verified owner", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "This spot is yours. Your record is now the one Skative shows, and you can answer " +
                                "flags people raise on it.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(onClick = { onEditAsOwner(spotId) }) { Text("Edit as the owner") }
                    }
                }
                return@Column
            }

            // "Claim this spot" is gated on the way in (part C decisions), so
            // this only shows if the rider logged out while the screen was
            // still open. The sheet, not a trip to the Identity screen, is
            // the one way back in.
            if (!state.usingSignet) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Log in with My Signet first", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "A business identity should not live in one phone's keystore. Log in with My " +
                                "Signet so the claim is signed by the key you actually keep.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(onClick = { refreshAfterLogin(Unit) }) {
                            Text("Log in with My Signet")
                        }
                    }
                }
            }

            val instructions = state.instructions
            if (instructions == null) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Ask a Skative verifier", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "This spot has no website on record, so there is no domain to check a claim " +
                                "against. A Skative verifier can check who you are out of band and vouch for " +
                                "you instead.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            if (state.verifierConfigured) {
                                "Get in touch: ${state.verifierContact}"
                            } else {
                                "No verifier key is pinned into this build yet, so nobody can issue that " +
                                    "attestation at the moment. Contact: ${state.verifierContact}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                return@Column
            }

            Text(
                "1. Put this file on ${instructions.domain}",
                style = MaterialTheme.typography.titleSmall,
            )
            CopyBlock(
                text = instructions.json,
                label = "Copy the file",
                onCopy = { clipboard.setText(AnnotatedString(instructions.json)) },
            )

            Text("2. At exactly this address", style = MaterialTheme.typography.titleSmall)
            CopyBlock(
                text = instructions.url,
                label = "Copy the address",
                onCopy = { clipboard.setText(AnnotatedString(instructions.url)) },
            )
            Text(
                "It must be served over https, and the path must be exactly /.well-known/skative.json.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text("3. Then check it", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = viewModel::verify, enabled = !state.verifying) { Text("Verify") }
                if (state.verifying) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }

            state.message?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = viewModel::dismissMessage) { Text("OK") }
                }
            }

            Text(
                "Nothing is published until the check passes. Skative reads the file, finds your key in it, " +
                    "and only then puts your claim on the relays — where everybody else's app checks it again " +
                    "for themselves.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 32.dp),
            )
        }
    }
}

@Composable
private fun CopyBlock(text: String, label: String, onCopy: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            OutlinedButton(onClick = onCopy) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(" $label")
            }
        }
    }
}
