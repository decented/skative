@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.identity

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.common.QrCode
import dev.forgesworn.skative.ui.brands.RidesForRow
import dev.forgesworn.skative.ui.brands.rememberSponsorships
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters

/**
 * Who the rider is on Nostr, and which signer speaks for them.
 *
 * The copy is deliberate about one thing: connecting My Signet changes what
 * *new* publishes are signed by and leaves everything already saved alone.
 */
@Composable
fun IdentityScreen(onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: IdentityViewModel = viewModel(factory = IdentityViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val reconnecting by viewModel.signetReconnecting.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbars = remember { SnackbarHostState() }
    var confirmDisconnect by remember { mutableStateOf(false) }
    // Part C.5: collapsed by default, so the screen leads with the rider's
    // name and badge rather than a key.
    var npubShown by remember { mutableStateOf(false) }

    // See the launch effect below: whether a sign-in was started from this screen instance.
    var signInStartedHere by remember { mutableStateOf(false) }

    // The failed sign-in's relays, each with why it failed, go under its message.
    val relayDetail = relayFailureText(state.failedRelayAttempts)
    LaunchedEffect(state.message, state.error) {
        val text = state.error?.let { error -> relayDetail?.let { "$error\n$it" } ?: error } ?: state.message
        if (text != null) {
            // A failed login that can be retried gets a one-tap retry on the
            // snackbar itself, rather than making the rider find the button
            // again -- and it retries the way that failed (or offers the QR
            // pairing, for a profile Sign in with Signet cannot serve).
            val retry = state.pairingRetry
            val result = if (retry != null) {
                snackbars.showSnackbar(text, actionLabel = retry.label)
            } else {
                snackbars.showSnackbar(text)
            }
            if (retry != null && result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                if (retry == PairingRetry.SIGN_IN) signInStartedHere = true
                viewModel.retryPairing(retry)
            }
            viewModel.dismissMessage()
        }
    }

    // Sign in with Signet: once the answer is being listened for, open My
    // Signet on its approval screen -- but only for an attempt the rider
    // started from *this* screen instance. The link arrives a moment after
    // the tap; a rider who left before then used to leave it unclaimed, and
    // coming back to Identity within the 180 s wait claimed it and threw them
    // into My Signet unasked. This flag lives in the composition, so it dies
    // with the screen: a new instance never has it, never claims, and the
    // waiting row below offers "Open My Signet" for the rider to do by hand.
    LaunchedEffect(state.pairingWaiting) {
        // The attempt is over, so a later one from elsewhere is not this one's.
        if (!state.pairingWaiting) signInStartedHere = false
    }
    LaunchedEffect(state.pairingSignInUrl) {
        val url = state.pairingSignInUrl
        if (url != null && signInStartedHere) {
            signInStartedHere = false
            // Claimed once per attempt still: the login sheet may get there first.
            if (viewModel.claimSignInLaunch(url)) launchMySignet(context, android.net.Uri.parse(url))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Identity") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Logged out there is nobody to show; the My Signet section below
            // is the way in. Part C of the login plan gives this its own gate.
            if (state.connected) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    // §14: the rider's own badge, on their own profile. Nothing is
                    // shown on a build with no project key, and never a
                    // "Cheapskate" -- that label is business-only.
                    SupporterBadge(rememberSupporters()[state.pubkeyHex.lowercase()], showAmount = true)
                    // §17: the brands that have said this rider rides for them.
                    // The rider's own "I ride for..." never appears here -- only a
                    // brand's word does, so this row is empty until one arrives.
                    RidesForRow(rememberSponsorships(state.pubkeyHex))
                    val line = signetLine(state.signetReachable, state.signetAwaitingReply, reconnecting)
                    Text(
                        text = when (line) {
                            SignetLine.SIGNING -> "Signing with My Signet."
                            SignetLine.WAITING_FOR_APPROVAL -> "Waiting for you to approve in My Signet."
                            SignetLine.NOT_ANSWERING -> "Logged in with My Signet. It isn't answering right now."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (line == SignetLine.WAITING_FOR_APPROVAL) {
                        TextButton(onClick = { openMySignet(context) }) { Text("Open My Signet") }
                    } else if (line == SignetLine.NOT_ANSWERING) {
                        if (reconnecting) {
                            // My Signet only answers while it is unlocked and
                            // serving (Bunker: Always on, or a few minutes);
                            // say so, or a silent My Signet looks like a dead
                            // button here.
                            Text(
                                text = "Asking My Signet… If it doesn't answer, open it, unlock it and turn on Bunker → Always on.",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                            )
                            TextButton(onClick = { openMySignet(context) }) { Text("Open My Signet") }
                        } else {
                            TextButton(onClick = viewModel::reconnectSignet) { Text("Reconnect") }
                        }
                        signetLineHint(line)?.let { hint ->
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                            )
                            TextButton(onClick = { confirmDisconnect = true }) { Text("Log out") }
                        }
                    }
                    // Part C.5: nothing here leads with a key. The npub is one
                    // tap further in, for the rider who has gone looking for it.
                    if (npubShown) {
                        Spacer(Modifier.height(8.dp))
                        QrCode(contents = state.npub)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = state.npub,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = { copy(context, "npub", state.npub) }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Copy npub")
                        }
                    } else {
                        TextButton(onClick = { npubShown = true }) { Text("Show npub") }
                    }
                }
            }

            HorizontalDivider()
            SectionTitle("Brands")
            // §17. Not a claim the rider gets to make about themselves: the
            // button asks a brand, and the copy under it says what that is
            // worth before they tap it.
            Text(
                "Only a brand can say who rides for it. Ask one, and it shows on your profile " +
                    "when they answer — never before.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = viewModel::openRidingFor, modifier = Modifier.fillMaxWidth()) {
                Text("I ride for…")
            }

            HorizontalDivider()
            SectionTitle("Profile")
            OutlinedTextField(
                value = state.displayName,
                onValueChange = viewModel::onDisplayNameChanged,
                label = { Text("Display name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.nip05,
                onValueChange = viewModel::onNip05Changed,
                label = { Text("NIP-05 (optional)") },
                placeholder = { Text("rider@example.com") },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    autoCorrectEnabled = false,
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = viewModel::saveProfile,
                    enabled = state.profileDirty && !state.busy,
                ) { Text("Save on this phone") }
                Button(
                    onClick = viewModel::publishProfile,
                    enabled = (state.profileDirty || state.profilePending) && !state.busy,
                ) { Text("Publish profile") }
            }
            state.profileWaitReason?.let { reason ->
                // A dead relay can hold an edit for good; naming it lets the
                // rider remove it in network settings.
                Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Text(
                "Publishing writes a kind 0 to your relays so other apps can show your name.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()
            SectionTitle("My Signet")
            if (state.connected) {
                Text(
                    "Logged in. Your claims and vouches are signed by My Signet.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { confirmDisconnect = true }) { Text("Log out") }
            } else {
                Text(
                    "Log in with My Signet to save and share what you land. Clips already on this phone stay here.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                // Sign in with Signet first: one approval in My Signet, and
                // the persona's name comes with it. The QR pairing and the
                // bunker paste below are the way in for anything else.
                Button(
                    onClick = {
                        signInStartedHere = true
                        viewModel.beginSignIn()
                    },
                    enabled = !state.busy && !state.pairingWaiting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Sign in with My Signet")
                }
                if (state.pairingWaiting && state.pairingUri == null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            state.pairingRelayProgress?.takeIf { it.count > 1 && state.pairingSignInUrl == null }
                                ?.let { stringResource(R.string.sign_in_trying_relay, it.attempt, it.count) }
                                ?: stringResource(R.string.sign_in_waiting),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = viewModel::cancelPairing) { Text("Cancel") }
                    }
                    // A sign-in this screen did not open My Signet for (the
                    // rider left and came back) is finished by hand.
                    state.pairingSignInUrl?.let { url ->
                        OutlinedButton(onClick = { launchMySignet(context, android.net.Uri.parse(url)) }) {
                            Text("Open My Signet")
                        }
                        Text(stringResource(R.string.sign_in_come_back), style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton(
                    onClick = viewModel::beginSignetPairing,
                    enabled = !state.busy && !state.pairingWaiting,
                ) {
                    Text("Pair with a QR code instead")
                }
                OutlinedTextField(
                    value = state.bunkerUriDraft,
                    onValueChange = viewModel::onBunkerUriChanged,
                    label = { Text("…or paste a bunker:// URI") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = viewModel::connectBunker,
                    enabled = !state.busy && !state.pairingWaiting && state.bunkerUriDraft.isNotBlank(),
                ) {
                    Text("Connect with that URI")
                }
            }
            state.pairingAuthUrl?.let {
                Text(
                    "Your signer wants you to approve this in a browser first: $it",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    val pairingUri = state.pairingUri
    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && pairingUri != null) {
        // The QR *is* the secret: it carries the one-time pairing key, and
        // anyone who photographs it off the screen can answer it first.
        SecureWhileShown()
        AlertDialog(
            onDismissRequest = viewModel::cancelPairing,
            title = { Text("Connect My Signet") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // Same-phone is the common case, so opening My Signet
                    // directly is the primary action; the QR (for a second
                    // device) and the raw link stay here as fallbacks.
                    Text("On this phone? Tap below.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(12.dp))
                    QrCode(contents = pairingUri)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Scanning from another device, or copying the link:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { copy(context, "nostrconnect", pairingUri, sensitive = true) }) {
                        Text("Copy link")
                    }
                    Spacer(Modifier.height(8.dp))
                    CircularProgressIndicator()
                    Spacer(Modifier.height(8.dp))
                    Text("Waiting for My Signet…", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = { openMySignet(context, pairingUri) }) { Text("Open My Signet") }
            },
            dismissButton = { TextButton(onClick = viewModel::cancelPairing) { Text("Cancel") } },
        )
    }

    // Logging out is not destructive -- the phone keeps its clips -- but a
    // mistaken tap next to "Copy npub" would stop anything being sent until
    // the rider pairs again, so it asks.
    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text("Log out of My Signet?") },
            text = {
                Text(
                    "Your scrapbook stays on this phone. Sign back in with this account to see it again.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDisconnect = false
                        viewModel.disconnect()
                    },
                ) { Text("Log out") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) { Text("Stay logged in") }
            },
        )
    }

    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && state.ridingForOpen) RidingForSheet(state, viewModel)
}

@Composable
private fun SectionTitle(text: String) {
    Text(text = text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

/**
 * The "I ride for…" sheet (decisions-v0.2 §17).
 *
 * Two screens in one, and which one the rider gets is decided by whether the
 * brand has claimed its listing rather than by anything they choose. A claimed
 * brand has a key, so the ask is a gift-wrapped kind 30586. An unclaimed one
 * has none, so the only honest offer is the line they can send the brand for
 * its own `/.well-known/skative.json`, together with the website to send it
 * to.
 *
 * Both endings publish the rider's own kind 31000, and the sheet says plainly
 * what that is and is not: findable by other clients, and shown by Skative
 * only once the brand has said the same thing.
 */
@Composable
private fun RidingForSheet(state: IdentityUiState, viewModel: IdentityViewModel) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = viewModel::closeRidingFor) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val target = state.ridingFor
            if (target == null) {
                Text("Which brand?", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = state.brandQuery,
                    onValueChange = viewModel::onBrandQuery,
                    label = { Text("Search brands") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.brandListings.isEmpty()) {
                    Text(
                        "No brands on this device yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.brandSuggestions.forEach { brand ->
                    TextButton(
                        onClick = { viewModel.pickBrand(brand.id) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(brand.name) }
                }
                return@Column
            }

            Text(target.brandName, style = MaterialTheme.typography.titleMedium)
            if (target.canAsk) {
                Text(
                    "This brand has claimed its listing, so Skative can ask it directly. " +
                        "The request is encrypted to them and nobody else sees it.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text(
                    "Nobody has claimed this brand's listing, so there is no key to ask. " +
                        "Send them this line for their own /.well-known/skative.json — " +
                        "their site saying it is what Skative believes.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    target.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { copy(context, "sponsored", target.snippet) }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Copy the line")
                    }
                    target.website?.let { url ->
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.content.Intent.ACTION_VIEW,
                                            android.net.Uri.parse(url),
                                        ),
                                    )
                                }
                            },
                        ) { Text("Open their site") }
                    }
                }
            }

            Text(
                "Publishing your own \"I ride for\" puts a public note on the relays so other " +
                    "clients can look for the brand's answer. Skative will not show it until " +
                    "the brand says the same thing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (target.sent) {
                Text("Queued. It goes out next time you have signal.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = viewModel::closeRidingFor, modifier = Modifier.fillMaxWidth()) { Text("Done") }
            } else {
                Button(
                    onClick = { viewModel.sendRidingFor() },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (target.canAsk) "Ask them, and publish my claim" else "Publish my claim")
                }
                TextButton(onClick = viewModel::closeRidingFor, modifier = Modifier.fillMaxWidth()) {
                    Text("Not now")
                }
            }
        }
    }
}

/**
 * Puts something on the clipboard.
 *
 * [sensitive] marks the clip so the system's clipboard toast shows "•••"
 * instead of the value, and so a clipboard manager knows not to keep it in
 * history. It costs nothing and it is the difference between a screenshot of
 * an nsec and a screenshot of nothing.
 */
private fun copy(context: Context, label: String, value: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText(label, value)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(clip)
}

/**
 * Opens My Signet with this pairing, for the common case where it is
 * installed on the same phone.
 *
 * Always uses `https://mysignet.app/?nostrconnect=<uri>`: My Signet claims
 * that link (path "/") but registers no `nostrconnect://` handler, and a raw
 * `nostrconnect://` intent resolves to other clients (Skative itself, Fathom)
 * instead. The intent is pinned to the My Signet app when it is installed, so
 * no chooser or browser appears; otherwise the link opens mysignet.app on the web.
 */
internal fun openMySignet(context: Context, nostrConnectUri: String) {
    launchMySignet(
        context,
        android.net.Uri.parse("https://mysignet.app/?nostrconnect=" + android.net.Uri.encode(nostrConnectUri)),
    )
}

/**
 * Opens My Signet with nothing to pair: for a rider who is logged in and
 * whose My Signet has gone quiet, or to finish an invite there. Uses the app's
 * own launch intent when it is installed: My Signet 0.15.1 answers a bare
 * mysignet.app link with "That link didn't contain a request". Without the
 * app, the bare link opens mysignet.app on the web.
 */
internal fun openMySignet(context: Context) {
    val launch = runCatching { context.packageManager.getLaunchIntentForPackage(MY_SIGNET_PACKAGE) }.getOrNull()
    if (launch != null && runCatching { context.startActivity(launch) }.isSuccess) {
        runCatching { android.util.Log.i("MySignet", "opened My Signet") }
        return
    }
    launchMySignet(context, android.net.Uri.Builder().scheme("https").authority("mysignet.app").path("/").build())
}

internal fun launchMySignet(context: Context, uri: android.net.Uri) {
    val link = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
    val pinned = android.content.Intent(link).setPackage(MY_SIGNET_PACKAGE)
    val installed = runCatching {
        context.packageManager.resolveActivity(pinned, 0) != null
    }.getOrDefault(false)
    // Logged either way: a tap that opened nothing used to leave no trace at
    // all. Class name only, as everywhere else.
    runCatching { context.startActivity(if (installed) pinned else link) }
        .onSuccess { runCatching { android.util.Log.i("MySignet", if (installed) "opened My Signet" else "opened the web link") } }
        .onFailure { runCatching { android.util.Log.w("MySignet", "couldn't open: ${it.javaClass.simpleName}") } }
}

private const val MY_SIGNET_PACKAGE = "app.mysignet"

/**
 * Keeps the screen out of screenshots, screen recordings and the recents
 * thumbnail while it is composed.
 *
 * Used around the pairing QR, which is a one-time secret a bystander's camera
 * can take across the room. FLAG_SECURE is per-window, so it goes on
 * when the dialog appears and comes off when it is dismissed -- leaving it on
 * for the whole screen would break a rider's ability to screenshot their own
 * npub to send to a friend.
 */
@Composable
internal fun SecureWhileShown() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
