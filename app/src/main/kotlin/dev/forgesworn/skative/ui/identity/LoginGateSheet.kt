@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.identity

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.identity.PairingState
import dev.forgesworn.skative.identity.SignInWithSignet
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.ui.common.QrCode
import kotlinx.coroutines.flow.first

/**
 * The one "Log in with My Signet" sheet every gated tap opens (login-gate
 * plan, part C).
 *
 * Hosted once, app-wide: see [LoginGateHost]. Plain copy on purpose -- no
 * npub, no key, nothing to teach before a rider has even started -- and the
 * pairing runs the same coordinator the Identity screen uses
 * ([SkativeContainer.signetPairing]), so a My Signet that has already seen
 * this phone once behaves exactly the same way here.
 */
@Composable
fun LoginGateHost(readyToContinue: Boolean) {
    val application = LocalContext.current.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }
    val pendingAction by container.loginGate.pendingAction.collectAsStateWithLifecycle()
    if (pendingAction == null) return

    val pairing by container.signetPairing.state.collectAsStateWithLifecycle()
    val activePubkey by container.signers.activePubkey.collectAsStateWithLifecycle()
    val bindingsVersion by container.loginGate.bindingsVersion.collectAsStateWithLifecycle()

    LaunchedEffect(activePubkey, readyToContinue, pendingAction, bindingsVersion) {
        container.loginGate.resumePending(readyToContinue)
    }
    // First run now owns the screen; retain its action until the live destination is ready.
    if (activePubkey != null) return

    val relays: suspend () -> List<String> = {
        runCatching { container.networkSettings.relays.first() }.getOrDefault(RelayPool.DEFAULT_RELAYS)
    }
    LoginGateSheet(
        pairing = pairing,
        onSignIn = { container.signetPairing.beginSignIn(relays) },
        onPairWithQr = { container.signetPairing.beginQrPairing(relays) },
        claimSignInLaunch = container.signetPairing::claimSignInLaunch,
        onCancel = { container.signetPairing.cancel() },
        onDismiss = { container.signetPairing.cancel(); container.loginGate.dismiss() },
    )
}

@Composable
internal fun LoginGateSheet(
    pairing: PairingState,
    onSignIn: () -> Unit,
    onPairWithQr: () -> Unit,
    claimSignInLaunch: (String) -> Boolean,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // Only a sign-in this sheet started opens My Signet by itself. One begun
    // elsewhere (the Identity screen, before the rider left it) must not
    // throw the rider into My Signet when this sheet happens to appear; for
    // that one the waiting row offers "Open My Signet" by hand.
    var signInStartedHere by remember { mutableStateOf(false) }
    val startSignIn = {
        signInStartedHere = true
        onSignIn()
    }
    LaunchedEffect(pairing is PairingState.Waiting) {
        if (pairing !is PairingState.Waiting) signInStartedHere = false
    }

    // Same-phone is the common case (the Identity screen's own pairing dialog
    // makes the same call): once the pairing has something to open My Signet
    // with, open it, rather than making the rider find their own way there.
    // A sign-in link is opened once per attempt, whichever screen gets there
    // first.
    LaunchedEffect(pairing) {
        val waiting = pairing as? PairingState.Waiting ?: return@LaunchedEffect
        val signInUrl = waiting.signInUrl ?: return@LaunchedEffect
        if (signInStartedHere && claimSignInLaunch(signInUrl)) {
            signInStartedHere = false
            launchMySignet(context, android.net.Uri.parse(signInUrl))
        }
    }

    // A QR request is for a second device. Keep the code visible here and
    // protect the sheet window from screenshots, including during dismissal.
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn, shouldDismissOnBackPress = true),
    ) {
        // A rider who scrolled to the QR option must see the code from
        // the top, independent of the previous step's scroll offset.
        val scroll = key(pairing::class) { rememberScrollState() }
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll)
                .padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Log in with My Signet", style = MaterialTheme.typography.titleMedium)
            when (pairing) {
                is PairingState.Waiting -> {
                    pairing.uri?.let { uri ->
                        Text("Scan this code with My Signet on your other device.")
                        QrCode(
                            contents = uri,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                                .semantics { contentDescription = "My Signet pairing QR code" },
                        )
                        TextButton(onClick = { openMySignet(context, uri) }) {
                            Text("Open My Signet on this phone")
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Text(
                            pairing.relayProgress?.takeIf { it.count > 1 && pairing.signInUrl == null }
                                ?.let { stringResource(R.string.sign_in_trying_relay, it.attempt, it.count) }
                                ?: stringResource(R.string.sign_in_waiting),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    pairing.signInUrl?.let { url ->
                        Button(
                            onClick = { launchMySignet(context, android.net.Uri.parse(url)) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Open My Signet") }
                        Text(stringResource(R.string.sign_in_come_back), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = onCancel) { Text("Cancel") }
                }
                is PairingState.Failed -> {
                    Text(
                        pairingFailureCopy(pairing.reason),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    relayFailureText(pairing.relayAttempts)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    // Try again the way that failed; a profile Sign in with
                    // Signet cannot serve is offered the QR pairing instead.
                    when {
                        pairing.reason == SignInWithSignet.NO_BUNKER ->
                            Button(onClick = onPairWithQr, modifier = Modifier.fillMaxWidth()) {
                                Text("Pair with a QR code instead")
                            }
                        pairing.signIn -> {
                            Button(onClick = startSignIn, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
                            TextButton(onClick = onPairWithQr, modifier = Modifier.fillMaxWidth()) {
                                Text("Pair with a QR code instead")
                            }
                        }
                        else -> Button(onClick = onPairWithQr, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Not now") }
                }
                else -> {
                    Text(
                        "My Signet is a separate app. Approve your login there, then return to Skative to continue.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = startSignIn, modifier = Modifier.fillMaxWidth()) {
                        Text("Sign in with My Signet")
                    }
                    TextButton(onClick = onPairWithQr, modifier = Modifier.fillMaxWidth()) {
                        Text("Pair with a QR code instead")
                    }
                    TextButton(onClick = { openMySignet(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Get My Signet")
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Browse without logging in") }
                }
            }
        }
    }
}
