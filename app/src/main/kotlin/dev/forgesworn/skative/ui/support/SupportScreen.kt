@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.support

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.common.QrCode
import kotlinx.coroutines.launch

/**
 * Support Skative (decisions-v0.2 §13a).
 *
 * Value for value: no freemium, no advertising, no paid features, and no
 * server in the middle. What is on the screen is a Lightning address, a QR of
 * it, and a button that does the LNURL round trip so a wallet gets an invoice
 * with one tap instead of five.
 *
 * The address is the load-bearing part and everything else is a convenience on
 * top of it. That is why it stays visible whatever happens: a rider whose
 * provider is down, or who has no wallet that answers a `lightning:` intent,
 * can copy `name@domain` and pay it from anything.
 */
@Composable
fun SupportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }
    val viewModel: SupportViewModel = viewModel(factory = SupportViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val zapAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Unit>(container.loginGate, "support:zap", dev.forgesworn.skative.ui.nav.SkativeDestinations.SUPPORT) {
        scope.launch {
            val uri = viewModel.zap()
            // Any wallet. The app does not care which, and does not
            // ask -- §13a's "deep-links to whatever wallet the payer
            // has" is the whole of the integration.
            uri?.let {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
                    .onFailure { viewModel.onNoWallet() }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Support Skative") },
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "No adverts, no subscription, no paid features. If Skative is worth something to you, " +
                    "send what you think it is worth.",
                style = MaterialTheme.typography.bodyMedium,
            )

            if (!state.configured) {
                // Fails quiet and explains: an unconfigured build has no key to
                // bind a receipt to, so a QR here would be a QR to nowhere.
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(SupportViewModel.NOT_SET_UP, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "This build ships without a project key or a Lightning address, so there is " +
                                "nothing to pay and no badge to earn yet. Nothing is broken.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                return@Column
            }

            QrCode(contents = state.lightningUri, modifier = Modifier.align(Alignment.CenterHorizontally))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.lightningAddress,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { clipboard.setText(AnnotatedString(state.lightningAddress)) }) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy the address")
                }
            }
            Text(
                "Scan it, or copy it into any Lightning wallet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text("How much?", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SupportViewModel.PRESETS.forEach { preset ->
                    FilterChip(
                        selected = state.amountSats == preset && state.customSats.isEmpty(),
                        onClick = { viewModel.onAmount(preset) },
                        label = { Text(sats(preset)) },
                    )
                }
            }
            OutlinedTextField(
                value = state.customSats,
                onValueChange = viewModel::onCustomAmount,
                label = { Text("Or your own amount, in sats") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    // A zap is signed at the tap, not queued (part C
                    // decisions): logged out, this opens the login sheet
                    // instead of sending an anonymous payment nobody gets a
                    // badge for.
                    zapAfterLogin(Unit)
                },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Filled.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(" Zap ${sats(state.amountSats)}")
                }
            }

            state.invoice?.let { invoice ->
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(invoice)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(" Copy the invoice")
                }
            }

            state.message?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = viewModel::dismissMessage) { Text("OK") }
                }
            }

            val status = state.myStatus
            if (status?.isSupporter == true) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("You're a supporter. Thank you.", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${sats(status.totalSats)} so far, from ${status.receiptCount} " +
                                if (status.receiptCount == 1) "receipt." else "receipts.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (state.watchingForReceipt) {
                Text(
                    "After a payment, the badge appears as soon as your provider publishes the receipt. " +
                        "That is usually seconds, sometimes minutes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = viewModel::refresh) { Text("Check again") }
            }

            Text(
                "The receipt is signed by your Lightning provider, not by us — anybody can check the badge " +
                    "without trusting Skative.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "21,000 sats", which is how an amount is read aloud. */
internal fun sats(amount: Long): String =
    String.format(java.util.Locale.UK, "%,d sats", amount)
