@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.friends

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.forgesworn.skative.R
import dev.forgesworn.skative.protocol.ClaimQrPayload
import dev.forgesworn.skative.ui.common.toastNoAppCanOpen
import kotlinx.coroutines.launch

/**
 * Point the camera at a friend's code.
 *
 * There is a paste field underneath, and it is not a debug affordance: a code
 * can arrive in a message, a screenshot can be shared, and on a phone with no
 * camera permission it is the only way through. It is also what makes the
 * two-device acceptance check runnable from `adb shell input text`.
 */
@Composable
fun ScanFriendScreen(onDone: () -> Unit, onWitnessClaim: (String) -> Unit = {}) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: FriendsViewModel = viewModel(factory = FriendsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    // rememberSaveable (small opportunities, review round 6): a pasted code
    // is a long opaque string nobody wants to go and copy again after a
    // dark-mode or font-size change recreates the activity mid-paste.
    var pasted by rememberSaveable { mutableStateOf("") }
    var scanRequested by remember { mutableStateOf(false) }
    var cameraRefused by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // The same camera reads both codes. A claim code is not a friend code and
    // must not be fed to the friend parser: it opens the in-person vouch
    // instead (decisions v0.2 section 2, resolution 3).
    fun handleScanned(text: String) {
        if (ClaimQrPayload.looksLike(text)) onWitnessClaim(text)
        else {
            // Kept in the paste field, so a failed hand-over can be retried
            // with "Use pasted code" instead of by finding the friend again.
            pasted = text
            // My Signet opens once it holds the invite, never before: a bare
            // link opened up front left the invite behind whenever the
            // hand-over then failed.
            viewModel.addFromQrText(text) { scope.launch { dev.forgesworn.skative.ui.identity.openMySignet(context) } }
        }
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { handleScanned(it) }
    }

    fun launchScan() {
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Point at your friend's code")
                .setBeepEnabled(false)
                .setOrientationLocked(false),
        )
    }

    // A refusal is answered, not swallowed. The old else branch was nothing at
    // all: the rider tapped "Open the camera", said no to the system dialog,
    // and the screen sat there as though they had never tapped anything.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraRefused = !granted
        if (granted) launchScan()
    }

    LaunchedEffect(scanRequested) {
        if (!scanRequested) return@LaunchedEffect
        scanRequested = false
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) launchScan() else permission.launch(Manifest.permission.CAMERA)
    }


    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Scan a friend") },
                navigationIcon = {
                    IconButton(onClick = onDone) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // With a tall keyboard up, the button below the paste field is
                // otherwise off the bottom of the screen and unreachable --
                // which is exactly the moment the rider needs it.
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Scan an invite, then finish in My Signet and compare the three words together. " +
                    "You can also scan a claim code to vouch for something you just watched them land.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = { scanRequested = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Open the camera")
            }
            if (cameraRefused) {
                Text(
                    stringResource(R.string.scan_camera_needed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                // Android stops asking after a second refusal, so the only way
                // back to the camera is the app's own settings page. Saying
                // "allow the camera" without this leaves the rider hunting.
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null),
                                ),
                            )
                        }.onFailure { toastNoAppCanOpen(context) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.open_app_settings)) }
            }

            Text("Or paste a friend code", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it },
                label = { Text("Friend invite or claim code") },
                // A friend code is JSON, not prose: a keyboard that "corrects"
                // it silently makes it unparseable, and the rider has no way to
                // see what was changed.
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = { handleScanned(pasted) },
                enabled = pasted.isNotBlank() && !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Use pasted code") }

            val directory by dev.forgesworn.skative.data.SkativeContainer.get(application).contacts.state.collectAsStateWithLifecycle()
            (directory.error ?: directory.message)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (directory.busy) Text("Waiting for My Signet…")
            OutlinedButton(onClick = { dev.forgesworn.skative.ui.identity.openMySignet(context) }) { Text("Open My Signet") }
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

}
