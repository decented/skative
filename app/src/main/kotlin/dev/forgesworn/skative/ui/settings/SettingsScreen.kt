package dev.forgesworn.skative.ui.settings

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.SportWheel
import dev.forgesworn.skative.data.ProgressionPreferences
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.export.AutoBackupPreferences
import dev.forgesworn.skative.data.export.AutoBackupUiState
import dev.forgesworn.skative.data.export.BackupState
import dev.forgesworn.skative.data.export.ScrapbookBackupViewModel
import dev.forgesworn.skative.diagnostics.CrashRecord
import dev.forgesworn.skative.diagnostics.LogScrub
import dev.forgesworn.skative.ui.common.BrandHeader
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.notify.NotificationPreferences
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.net.blossomServerProblem
import dev.forgesworn.skative.protocol.release.Release
import dev.forgesworn.skative.ui.common.toastNoAppCanOpen
import dev.forgesworn.skative.update.ApkInstaller
import dev.forgesworn.skative.update.InstallState
import dev.forgesworn.skative.update.UpdateState
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    /** Back to the screen whose gear opened it; Settings is not a tab (navigation overhaul §5). */
    onBack: (() -> Unit)? = null,
    versionName: String,
    enabledSports: Set<Sport>,
    onToggleSport: (Sport, Boolean) -> Unit,
    onOpenIdentity: () -> Unit,
    onOpenSupport: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = androidx.compose.ui.res.stringResource(dev.forgesworn.skative.R.string.back),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item { SectionHeader("Sports") }
            items(Sport.entries.toList()) { sport ->
                ListItem(
                    headlineContent = { Text(sport.displayName) },
                    leadingContent = { SportWheel(sport) },
                    trailingContent = {
                        Switch(
                            checked = sport in enabledSports,
                            onCheckedChange = { checked -> onToggleSport(sport, checked) },
                        )
                    },
                )
            }

            item { HorizontalDivider() }
            item { SectionHeader("Progression") }
            item { InTheBagRow() }
            item { HiddenSuggestionsRow() }

            item { HorizontalDivider() }
            item { SectionHeader("Account") }
            item {
                IdentityRow(onOpenIdentity)
            }
            item { HorizontalDivider() }
            item { SectionHeader("Feed") }
            item { FeedSection() }

            item { HorizontalDivider() }
            item { SectionHeader(stringResource(R.string.tutorials_section)) }
            item { TutorialsSetting() }

            item { HorizontalDivider() }
            item { SectionHeader(stringResource(R.string.notifications)) }
            item { NotificationsSection() }

            item { HorizontalDivider() }
            item { SectionHeader(stringResource(R.string.export_restore)) }
            item { BackupSections(enabledSports = enabledSports, onToggleSport = onToggleSport, onOpenIdentity = onOpenIdentity) }

            item { HorizontalDivider() }
            item { SectionHeader("Network") }
            item { NetworkSection() }

            item { HorizontalDivider() }
            item { SectionHeader("Updates") }
            item {
                if (IN_APP_UPDATES) UpdatesSection(versionName = versionName) else ZapstoreUpdatesSection(versionName = versionName)
            }

            item { HorizontalDivider() }
            item { SectionHeader("About") }
            item {
                BrandHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp, horizontal = 16.dp),
                )
            }
            item { SupportRow(onOpenSupport) }
            item { SpotDataRow() }
            item { LastCrashRow() }
            item {
                ListItem(
                    headlineContent = { Text("Skative") },
                    supportingContent = { Text("Version $versionName") },
                )
            }
        }
    }
}

/**
 * The way in to value for value (decisions-v0.2 §13a).
 *
 * In About rather than in a section of its own, and worded as a fact rather
 * than a plea: §13 rules out advertising, and a nag screen for money is an
 * advert for money. A rider who wants to support it will look here.
 */
@Composable
private fun SupportRow(onOpenSupport: () -> Unit) {
    ListItem(
        headlineContent = { Text("Support Skative") },
        supportingContent = {
            Text(
                if (dev.forgesworn.skative.protocol.SkativeProject.isConfigured) {
                    "No adverts, no subscription, no paid features. Zap what you think it is worth."
                } else {
                    "Not set up yet in this build."
                },
            )
        },
        modifier = Modifier.clickable(onClick = onOpenSupport),
    )
}

/**
 * Where the spot directory came from, and how many of it there is
 * (decisions-v0.2 §12).
 *
 * The attribution is a licence condition, not a courtesy: the seed is
 * OpenStreetMap data under ODbL, and ODbL requires the attribution to travel
 * with the data. The count is here because it is also the fastest way to see
 * whether the seed actually loaded.
 */
@Composable
private fun SpotDataRow() {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val seeded by container.spots.observeSeededCount().collectAsState(initial = 0)
    val shops by container.spots.observeSeededShopCount().collectAsState(initial = 0)
    val businesses by container.spots.observeSeededBusinessCount().collectAsState(initial = 0)
    val brands by container.spots.observeSeededBrandCount().collectAsState(initial = 0)

    ListItem(
        headlineContent = { Text("Spot data") },
        supportingContent = {
            Column {
                Text(
                    "${seeded - shops - businesses - brands} parks and spots, $shops shops, " +
                        "$businesses builders and suppliers, $brands brands, from the shipped directory.",
                )
                Text(
                    "Spot data © OpenStreetMap contributors, ODbL. " +
                        "Builders and suppliers hand-curated from their own websites.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        modifier = Modifier.clickable {
            runCatching {
                context.startActivity(
                    android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://www.openstreetmap.org/copyright"),
                    ),
                )
            }.onFailure { toastNoAppCanOpen(context) }
        },
    )
}

/** Where `filesDir/crash/last-crash.txt` lives, shared by the row and its dialog. */
private fun lastCrashFile(context: android.content.Context): File =
    File(File(context.filesDir, "crash"), "last-crash.txt")

/**
 * The crash the owner has no other way to see: dogfooding now happens on a
 * phone that isn't on adb, and a crash with no trace reachable from a
 * computer is a bug nobody can act on. Nothing here leaves the device on its
 * own -- the whole point is the Copy button in the dialog underneath it.
 *
 * Hidden until [SkativeApplication][dev.forgesworn.skative.SkativeApplication]'s
 * uncaught-exception handler has actually written the file, and read off the
 * main thread since a crash file can be as large as the trace that caused it.
 */
@Composable
private fun LastCrashRow() {
    val context = LocalContext.current
    var text by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var showDialog by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(reloadKey) {
        loaded = false
        text = withContext(Dispatchers.IO) {
            val file = lastCrashFile(context)
            // Older builds recorded raw traces. Apply the same filter before display or copy.
            if (file.exists()) runCatching { LogScrub.scrub(file.readText()) }.getOrNull() else null
        }
        loaded = true
    }

    val crashText = text
    if (!loaded || crashText == null) return

    val summary = remember(crashText) { CrashRecord.parse(crashText) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.last_crash)) },
        supportingContent = {
            Text(
                stringResource(
                    R.string.last_crash_summary,
                    summary.time?.toString() ?: stringResource(R.string.last_crash_unknown_time),
                    summary.firstLine,
                ),
            )
        },
        trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
        modifier = Modifier.clickable { showDialog = true },
    )

    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && showDialog) {
        LastCrashDialog(
            text = crashText,
            onDismiss = { showDialog = false },
            onClear = {
                runCatching { lastCrashFile(context).delete() }
                showDialog = false
                reloadKey++
            },
        )
    }
}

/** The full trace, scrollable and monospace so a long one stays readable, plus Copy and Clear. */
@Composable
private fun LastCrashDialog(text: String, onDismiss: () -> Unit, onClear: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.last_crash)) },
        text = {
            Column {
                Box(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (copied) {
                    Text(
                        stringResource(R.string.last_crash_copied),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    clipboard.setText(AnnotatedString(text))
                    copied = true
                },
            ) { Text(stringResource(R.string.last_crash_copy)) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onClear) { Text(stringResource(R.string.last_crash_clear)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) }
            }
        },
    )
}

/**
 * How many distinct landed clips put a trick in the bag (decisions-v0.2 §3).
 *
 * Three is a judgement call, not a law, and §3 says so: a rider filming once
 * a week and one filming every night do not agree about what "got it" means.
 * The choice is chips rather than a slider because there are only four of
 * them and a rider should be able to see the whole range at once.
 */
@Composable
private fun InTheBagRow() {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val count by container.progressionPreferences.inTheBagCount
        .collectAsState(initial = dev.forgesworn.skative.core.ProgressionSettings.DEFAULT_IN_THE_BAG_COUNT)

    ListItem(
        headlineContent = { Text("Clips for in the bag") },
        supportingContent = {
            Column {
                Text("$count distinct landed clips of a trick put it in the bag.")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    ProgressionPreferences.CHOICES.forEach { choice ->
                        FilterChip(
                            selected = choice == count,
                            onClick = {
                                scope.launch { container.progressionPreferences.setInTheBagCount(choice) }
                            },
                            label = { Text("$choice") },
                        )
                    }
                }
            }
        },
    )
}

/**
 * What "not for me" hid from the Bag's suggestions, and the riders muted for
 * suggestions, each with the way back (§41, §36b). Not drawn when there is
 * neither.
 */
@Composable
private fun HiddenSuggestionsRow() {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val hidden by container.suggestionPreferences.hiddenCount.collectAsState(initial = 0)
    // Remembered: a new Flow each recomposition would restart the collection each time.
    val mutedFlow = remember(container) { container.suggestions.observeMuted() }
    val friendsFlow = remember(container) { container.friends.observeFriends() }
    val mutedPubkeys by mutedFlow.collectAsState(initial = emptySet())
    val friends by friendsFlow.collectAsState(initial = emptyList())
    val muted = remember(mutedPubkeys, friends) { MutedSuggesters.rows(mutedPubkeys, friends) }
    if (hidden == 0 && muted.isEmpty()) return

    ListItem(
        headlineContent = { Text(stringResource(R.string.suggestions_hidden_title)) },
        supportingContent = {
            Column {
                if (hidden > 0) {
                    Text(pluralStringResource(R.plurals.suggestions_hidden_count, hidden, hidden))
                    OutlinedButton(
                        onClick = { scope.launch { container.suggestionPreferences.clearAll() } },
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text(stringResource(R.string.suggestions_show_again)) }
                }
                if (muted.isNotEmpty()) {
                    Text(
                        stringResource(R.string.suggestions_muted_title),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(top = if (hidden > 0) 16.dp else 0.dp),
                    )
                    muted.forEach { rider ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(rider.name, modifier = Modifier.weight(1f))
                            TextButton(onClick = { scope.launch { container.suggestions.unmute(rider.pubkey) } }) {
                                Text(stringResource(R.string.suggestions_unmute))
                            }
                        }
                    }
                }
            }
        },
    )
}

/**
 * Releases ship through Zapstore and GitHub Releases for now. The Nostr
 * update check ([UpdatesSection], kind-30063 events signed by the key in
 * ReleaseTrust) stays in the build for when releases are announced that way
 * again; with this false, Settings neither shows it nor runs a check.
 */
private const val IN_APP_UPDATES = false

/** What Settings says about updates while [IN_APP_UPDATES] is false. */
@Composable
private fun ZapstoreUpdatesSection(versionName: String) {
    val context = LocalContext.current
    val versionCode = remember { currentVersionCode(context) }
    ListItem(
        leadingContent = { Icon(Icons.Filled.CloudSync, contentDescription = null) },
        headlineContent = { Text("Updates come through Zapstore") },
        supportingContent = {
            Text(
                "Installed: version $versionName ($versionCode). Zapstore offers new versions " +
                    "when they're published. Each release's APK is also on skative.com.",
            )
        },
        modifier = Modifier.clickable {
            runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://skative.com")),
                )
            }.onFailure { toastNoAppCanOpen(context) }
        },
    )
}

@Composable
private fun UpdatesSection(versionName: String) {
    val context = LocalContext.current
    // Both live in the container, not in this item: see AppContainer.updates.
    // A `remember` here is a `remember` inside a LazyColumn item, and the
    // rider scrolling past the section is enough to dispose it.
    val container = remember { SkativeContainer.get(context) }
    val updateChecker = container.updateChecker
    val apkInstaller = container.updates

    val updateState by updateChecker.state.collectAsState()
    val installState by apkInstaller.state.collectAsState()
    val versionCode = remember { currentVersionCode(context) }

    // Read once per composition of the section, not cached across it: the
    // rider can leave Settings, flip the system switch, and come straight
    // back, and the wording below (readyToLeaveMessage) is wrong the moment
    // it is stale.
    val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()

    // The permission is asked for once, at the tap that starts the install --
    // not at screen-open, which would ask a rider who has not even found the
    // update yet. Whatever the rider answers, the install proceeds either
    // way: a "no" here just means the notification below is silently skipped
    // later, not that the update is blocked on it.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> apkInstaller.installDownloaded() }

    val installTapped: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            apkInstaller.installDownloaded()
        }
    }

    // Android's confirm screen, launched for a result so its answer is known
    // rather than guessed at: a cancelled update used to be indistinguishable
    // from one still running.
    val confirmLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        apkInstaller.onConfirmDialogResult(result.resultCode == android.app.Activity.RESULT_OK)
    }
    val awaitingConfirmation = installState is InstallState.AwaitingUserConfirmation
    LaunchedEffect(awaitingConfirmation) {
        if (awaitingConfirmation) apkInstaller.takeConfirmIntent()?.let { confirmLauncher.launch(it) }
    }

    // The rider said yes, so this process has milliseconds to live: the package
    // manager force-stops it the moment the replacement starts, and it does
    // that to a foreground task, which is force-removed "app died, no saved
    // state" and leaves a dead entry the launcher's icon resumes into. Leaving
    // on our own terms is the difference between the app closing and the app
    // being torn out.
    //
    // Immediately, with nothing waited on in between. This used to sleep 1.2 s
    // first so the sentence below could be read, which made the whole thing a
    // race against `installPackageLI` -- a race whose outcome is decided by
    // whether Play Protect happens to stop and ask this rider a question, and
    // the phone that reported this bug lost it. The sentence has moved to the
    // state above, where it is on screen the whole time Android's dialog is
    // up and can actually be read.
    val leaving = ApkInstaller.mustLeaveNow(installState)
    LaunchedEffect(leaving) {
        if (leaving) context.findActivity()?.finishAndRemoveTask()
    }

    // A remembered block outlived the process that hit it; the release it was
    // about did not. That check ran hours ago by the clock the six-hour
    // throttle reads, so `checkIfDue` would leave the rider looking at "You're
    // on the latest version" directly above "Couldn't install the update" --
    // and with no release, nothing to press Retry on. An install that ended
    // badly is itself a reason to ask the relays again.
    val failedInstall = installState is InstallState.Failed
    LaunchedEffect(failedInstall) {
        if (failedInstall) updateChecker.checkNow(container.updateScope) else updateChecker.checkIfDue(container.updateScope)
    }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        ListItem(
            leadingContent = { Icon(Icons.Filled.CloudSync, contentDescription = null) },
            headlineContent = { Text("Checked over Nostr") },
            supportingContent = { Text("Installed: version $versionName ($versionCode)") },
        )

        Text(
            text = statusText(updateState),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )

        // Here rather than only inside [ReleaseCard]: the card is drawn from
        // the *check*, and the check is the thing that does not survive the
        // process the install killed. The rider must be told what happened
        // even in the seconds before the relays have answered again -- or, if
        // they never do, instead of it.
        (installState as? InstallState.Failed)?.let { failed ->
            Text(
                text = "Couldn't install the update: ${failed.reason}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        Row {
            Button(
                onClick = { updateChecker.checkNow(container.updateScope) },
                enabled = updateState != UpdateState.Checking,
            ) {
                Text("Check for updates")
            }
        }

        val behind = updateState as? UpdateState.Behind
        if (behind != null) {
            Spacer(modifier = Modifier.padding(top = 8.dp))
            ReleaseCard(
                release = behind.release,
                installState = installState,
                notificationsEnabled = notificationsEnabled,
                onInstallPermissionNeeded = {
                    runCatching { context.startActivity(apkInstaller.requestInstallPermissionIntent()) }
                        .onFailure { toastNoAppCanOpen(context) }
                },
                onDownloadAndInstall = { apkInstaller.start(behind.release) },
                onInstallDownloaded = installTapped,
            )
        }
    }
}

/** A recent successful run may have skipped a write because nothing changed. */
@androidx.annotation.StringRes
internal fun AutoBackupUiState.statusLabel(): Int = when {
    !enabled -> R.string.automatic_backup_off
    failing && failureReason != null -> R.string.automatic_backup_failed
    failing -> R.string.automatic_backup_overdue
    lastBackupAt == null -> R.string.automatic_backup_waiting
    else -> R.string.automatic_backup_on_schedule
}

@Composable
private fun AutomaticBackupSection() {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: dev.forgesworn.skative.data.export.AutoBackupViewModel =
        viewModel(factory = dev.forgesworn.skative.data.export.AutoBackupViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()

    // The permission dance -- taking it, and releasing the previous folder's
    // -- lives in the ViewModel now, wrapped in a try (review round 1, P3):
    // this launcher just hands over what the picker returned.
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.setFolder(uri)
    }
    val folderPickError by viewModel.folderPickError.collectAsStateWithLifecycle()

    Column {
        ListItem(
            headlineContent = { Text(stringResource(R.string.automatic_backup)) },
            supportingContent = { Text(stringResource(R.string.automatic_backup_summary)) },
        )
        ListItem(
            leadingContent = { Icon(Icons.Filled.CloudSync, contentDescription = null) },
            headlineContent = {
                Text(
                    if (state.folderName != null) {
                        stringResource(R.string.automatic_backup_change_folder, state.folderName!!)
                    } else {
                        stringResource(R.string.automatic_backup_no_folder)
                    },
                )
            },
            trailingContent = {
                TextButton(onClick = { folderLauncher.launch(null) }) {
                    Text(stringResource(R.string.automatic_backup_choose_folder))
                }
            },
        )
        if (folderPickError != null) {
            ResultRow(
                text = stringResource(R.string.automatic_backup_folder_error, folderPickError.orEmpty()),
                isError = true,
                onDismiss = viewModel::dismissFolderPickError,
            )
        }
        ListItem(
            headlineContent = { Text(stringResource(R.string.automatic_backup)) },
            supportingContent = {
                Text(
                    stringResource(state.statusLabel()),
                    color = if (state.failing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingContent = {
                Switch(
                    checked = state.enabled,
                    enabled = state.folderName != null,
                    onCheckedChange = viewModel::setEnabled,
                )
            },
        )
        if (state.enabled) {
            Row(
                modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = state.intervalDays == AutoBackupPreferences.DEFAULT_INTERVAL_DAYS,
                    onClick = { viewModel.setIntervalDays(AutoBackupPreferences.DEFAULT_INTERVAL_DAYS) },
                    label = { Text(stringResource(R.string.automatic_backup_interval_weekly)) },
                )
                FilterChip(
                    selected = state.intervalDays == AutoBackupPreferences.DAILY_INTERVAL_DAYS,
                    onClick = { viewModel.setIntervalDays(AutoBackupPreferences.DAILY_INTERVAL_DAYS) },
                    label = { Text(stringResource(R.string.automatic_backup_interval_daily)) },
                )
            }
            ListItem(
                headlineContent = {
                    // Keep the last successful write visible during a failure.
                    // The selected folder may have changed since that write.
                    val date = state.lastBackupAt?.let {
                        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm"))
                    }
                    Text(
                        text = if (date == null) stringResource(R.string.automatic_backup_never)
                            else stringResource(R.string.automatic_backup_last, date),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                supportingContent = if (state.failing) {
                    {
                        Text(
                            state.failureReason?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.automatic_backup_failing_generic),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else null,
                trailingContent = {
                    TextButton(onClick = viewModel::backUpNow) {
                        Text(stringResource(R.string.automatic_backup_now))
                    }
                },
            )
        }
    }
}

/**
 * "Notifications" (§25d): a periodic check of the relays that posts a local
 * notification when something is waiting. Off until the rider switches it on,
 * which is also when Android's permission is asked for (API 33+).
 */
@Composable
private fun NotificationsSection() {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: NotificationsViewModel = viewModel(factory = NotificationsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Read once per composition, as the Updates section does: the rider can
    // flip Android's own switch and come straight back.
    // Re-read when the screen comes back from Android's own settings.
    var resumes by remember { mutableStateOf(0) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val systemEnabled = remember(resumes) { NotificationManagerCompat.from(context).areNotificationsEnabled() }
    var refused by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            refused = false
            viewModel.enable()
        } else {
            refused = true
        }
    }

    val switchedOn: (Boolean) -> Unit = { on ->
        if (!on) {
            refused = false
            viewModel.disable()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            refused = true
        } else {
            refused = false
            viewModel.enable()
        }
    }

    Column {
        ListItem(
            headlineContent = { Text(stringResource(R.string.notifications_switch)) },
            trailingContent = { Switch(checked = state.enabled, onCheckedChange = switchedOn) },
        )
        if (refused || (state.enabled && !systemEnabled)) {
            ListItem(
                headlineContent = {
                    Text(
                        text = stringResource(R.string.notifications_denied),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                trailingContent = {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure { toastNoAppCanOpen(context) }
                        },
                    ) { Text(stringResource(R.string.notifications_open_settings)) }
                },
            )
        }
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NotificationPreferences.INTERVAL_CHOICES.forEach { hours ->
                FilterChip(
                    selected = state.intervalHours == hours,
                    onClick = { viewModel.setIntervalHours(hours) },
                    label = {
                        Text(
                            when (hours) {
                                1 -> stringResource(R.string.notifications_every_hour)
                                else -> stringResource(R.string.notifications_every_hours, hours)
                            },
                        )
                    },
                )
            }
        }
        ListItem(
            headlineContent = { Text(stringResource(R.string.notifications_wifi_only)) },
            trailingContent = { Switch(checked = state.wifiOnly, onCheckedChange = viewModel::setWifiOnly) },
        )
        Text(
            text = stringResource(R.string.notifications_explainer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/**
 * Backups belong to an account. Logged out, the scrapbook is the "guest" one,
 * which nothing carries over at login, so a restore would vanish and an export
 * would hold nothing of the rider's: both wait for a login instead.
 */
@Composable
private fun BackupSections(
    enabledSports: Set<Sport>,
    onToggleSport: (Sport, Boolean) -> Unit,
    onOpenIdentity: () -> Unit,
) {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context) }
    if (container.storage.owner == null) {
        ListItem(
            leadingContent = { Icon(Icons.Filled.VpnKey, contentDescription = null) },
            headlineContent = { Text("Log in to back up or restore") },
            supportingContent = { Text("Backups belong to your account. Log in with My Signet first.") },
            trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
            modifier = Modifier.clickable(onClick = onOpenIdentity),
        )
        return
    }
    Column {
        AutomaticBackupSection()
        ExportRestoreSection(enabledSports = enabledSports, onToggleSport = onToggleSport)
    }
}

/** "Export scrapbook" / "Restore from zip" (spec §28, decisions-v0.2 §7). */
@Composable
private fun ExportRestoreSection(
    enabledSports: Set<Sport>,
    onToggleSport: (Sport, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: ScrapbookBackupViewModel = viewModel(factory = ScrapbookBackupViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val lastExport by viewModel.lastExport.collectAsStateWithLifecycle()
    // §35 session 4: the automatic-backup line below replaces this one while
    // automatic backup is on -- two "when was this last backed up" answers on
    // the same screen would just be confusing.
    val autoBackupViewModel: dev.forgesworn.skative.data.export.AutoBackupViewModel =
        viewModel(factory = dev.forgesworn.skative.data.export.AutoBackupViewModel.factory(application))
    val autoBackupState by autoBackupViewModel.state.collectAsStateWithLifecycle()

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) viewModel.export(uri, enabledSports)
    }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.restore(uri)
    }

    val archiveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) viewModel.exportArchive(uri)
    }
    var archiveDialog by rememberSaveable { mutableStateOf(false) }
    if (archiveDialog) {
        AlertDialog(
            onDismissRequest = { archiveDialog = false },
            title = { Text("Earlier scrapbook on this phone") },
            text = {
                Text(
                    if (viewModel.canClaimArchive) {
                        "This archive may contain several riders’ private clips, friends and notes. Claim it only if it belongs in your account. Claiming copies the scrapbook into this account and reserves the archive for you. Anything another account published comes in private. Exporting saves an unencrypted ZIP. Keep it private."
                    } else {
                        "You have already claimed this archive into your account. Exporting saves an unencrypted ZIP. Keep it private."
                    },
                )
            },
            confirmButton = {
                if (viewModel.canClaimArchive) {
                    TextButton(onClick = {
                        archiveDialog = false
                        viewModel.claimArchive()
                    }) { Text("Claim for this account") }
                } else {
                    TextButton(onClick = { archiveDialog = false }) { Text("Close") }
                }
            },
            dismissButton = { TextButton(onClick = {
                archiveDialog = false
                archiveLauncher.launch("skative-earlier-scrapbook.zip")
            }) { Text("Export archive") } },
        )
    }

    Column {
        if (viewModel.hasArchive) {
            ListItem(
                headlineContent = { Text("Earlier scrapbook") },
                supportingContent = { Text("Claim or export the shared archive from an older version.") },
                modifier = Modifier.clickableIfIdle(state) { archiveDialog = true },
            )
        }
        ListItem(
            leadingContent = { Icon(Icons.Filled.FileDownload, contentDescription = null) },
            headlineContent = { Text(stringResource(R.string.export_scrapbook)) },
            supportingContent = { Text(stringResource(R.string.export_scrapbook_summary)) },
            trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
            modifier = Modifier.clickableIfIdle(state) {
                exportLauncher.launch("skative-${LocalDate.now()}.zip")
            },
        )
        Column(modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 4.dp)) {
            // §35 session 1: "Settings shows where and when the last export
            // went" -- the file name and folder the document picker
            // returned, plus the date. §35 session 4: replaced by the
            // automatic backup's own quiet line while that is switched on
            // (AutomaticBackupSection, above), so a rider is not shown two
            // different backup clocks at once.
            if (!autoBackupState.enabled) {
                val currentExport = lastExport
                Text(
                    text = if (currentExport != null) {
                        val date = Instant.ofEpochMilli(currentExport.at)
                            .atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("d MMM yyyy"))
                        stringResource(
                            R.string.last_export_summary,
                            currentExport.fileName ?: stringResource(R.string.export_scrapbook),
                            currentExport.folder ?: "/",
                            date,
                        )
                    } else {
                        stringResource(R.string.last_export_none)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ListItem(
            leadingContent = { Icon(Icons.Filled.FileUpload, contentDescription = null) },
            headlineContent = { Text(stringResource(R.string.restore_from_zip)) },
            supportingContent = { Text(stringResource(R.string.restore_from_zip_summary)) },
            trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
            modifier = Modifier.clickableIfIdle(state) {
                restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
            },
        )

        when (val current = state) {
            is BackupState.Exporting -> ProgressRow(stringResource(R.string.export_in_progress))
            is BackupState.Restoring -> ProgressRow(stringResource(R.string.restore_in_progress))
            is BackupState.ExportDone -> ResultRow(
                text = stringResource(R.string.export_done, current.claims) +
                    (if (current.parts > 0) " ${current.parts} parts included." else "") +
                    if (current.missingClips > 0) " ${current.missingClips} clips had no video on this phone, so their videos are not in it." else "",
                onDismiss = viewModel::resetState,
            )
            is BackupState.RestoreDone -> {
                // onToggleSport reads the *current* enabledSports snapshot to
                // compute its next set, so firing it for several sports in
                // one synchronous pass races: both reads see the same stale
                // set and the second write clobbers the first. Toggling one
                // sport per recomposition (re-keyed on the next missing one)
                // serialises it through Compose instead.
                val nextMissingSport = current.summary.enabledSports
                    .mapNotNull { id -> Sport.entries.firstOrNull { it.id == id } }
                    .firstOrNull { it !in enabledSports }
                LaunchedEffect(current, nextMissingSport) {
                    nextMissingSport?.let { sport -> onToggleSport(sport, true) }
                }
                val summary = current.summary
                val details = buildString {
                    append(stringResource(R.string.restore_done, summary.claims))
                    if (summary.parts > 0) append(" ${summary.parts} parts restored.")
                    if (summary.skippedParts > 0) append(" ${summary.skippedParts} parts skipped: invalid or missing video.")
                    if (summary.skippedClips > 0) {
                        append(' ')
                        append(stringResource(R.string.restore_skipped_clips, summary.skippedClips))
                    }
                    if (summary.skippedClaims > 0) {
                        append(' ')
                        append(stringResource(R.string.restore_skipped_claims, summary.skippedClaims))
                    }
                    if (summary.skippedDeletedClaims > 0) {
                        append(' ')
                        append(stringResource(R.string.restore_skipped_deleted_claims, summary.skippedDeletedClaims))
                    }
                }
                ResultRow(text = details, onDismiss = viewModel::resetState)
            }
            is BackupState.Failed -> ResultRow(
                // Which of the two failed, in the rider's words: a restore
                // that fell over is not "export failed", and being told the
                // wrong one is being told nothing.
                text = if (current.duringRestore) {
                    stringResource(R.string.restore_failed, current.message)
                } else {
                    stringResource(R.string.export_failed, current.message)
                },
                isError = true,
                onDismiss = viewModel::resetState,
            )
            BackupState.Idle -> Unit
        }
    }
}

/**
 * Relays and the Blossom server, both of which decisions v0.2 §7/§8 make
 * user-configurable but which, until now, only [NetworkSettings] itself could
 * change (defaults baked in at construction time). Reads and writes go
 * straight through [NetworkSettings] -- [dev.forgesworn.skative.data.AppContainer]
 * already wires a relay-list collector that pushes any change here into the
 * live [RelayPool].
 */
/**
 * The Everyone feed's switch (decisions-v0.2 §14).
 *
 * Off until the rider turns it on, and the warning is stated plainly above the
 * switch rather than hidden in a dialog they would tap through: what is on the
 * other side is every video anybody has tagged, and nobody has looked at it.
 *
 * A dependant whose guardian has not granted full autonomy gets the row greyed
 * with "Managed by My Signet". It stays *visible* rather than disappearing --
 * a control that vanishes teaches a child that the app is lying to them, and
 * the honest thing is to say who decided.
 */
@Composable
private fun FeedSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val container = remember { SkativeContainer.get(context) }
    val feedAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Boolean>(container.loginGate, "settings:feed", dev.forgesworn.skative.ui.nav.SkativeDestinations.SETTINGS) { checked ->
        container.signers.activePubkey.value?.let { me ->
            scope.launch { container.feedPreferences.setFeedEnabled(me, checked) }
        }
    }

    val access by container.feedGate.access.collectAsState(
        initial = dev.forgesworn.skative.protocol.FeedAccess.DisabledByUser,
    )
    val guardianName by container.feedPreferences.guardianName.collectAsState(initial = null)
    val managed = access as? dev.forgesworn.skative.protocol.FeedAccess.ManagedBySignet

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Show the Everyone feed", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (managed != null) {
                        "Managed by My Signet" +
                            (guardianName?.let { " · set by $it" } ?: "")
                    } else {
                        "A second segment in the Feed tab."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = access.isOpen,
                enabled = managed == null,
                onCheckedChange = { checked ->
                    // Per rider, so it needs somebody logged in to belong to;
                    // logged out this opens the sheet rather than doing
                    // nothing (part C decisions).
                    feedAfterLogin(checked)
                },
            )
        }
        Text(
            FEED_WARNING,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )

        WhatYouSee()

        // A mute with no way back is a trap. It also has to live somewhere
        // other than the feed, because the whole point of muting somebody is
        // that you stop coming across them.
        val muted by container.mutes.observeMuted().collectAsState(initial = emptySet())
        if (muted.isNotEmpty()) {
            Text(
                "Muted accounts",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 16.dp),
            )
            muted.sorted().forEach { pubkey ->
                Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Text(
                        text = runCatching {
                            dev.forgesworn.skative.protocol.Nip19.encodeNpub(pubkey).take(20) + "…"
                        }.getOrDefault(pubkey.take(16) + "…"),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            scope.launch {
                                container.mutes.unmute(pubkey)
                                container.outbox.kick()
                            }
                        },
                    ) { Text("Unmute") }
                }
            }
            Text(
                "Unmuting republishes your mute list. Their old clips do not come back until the " +
                    "feed next reaches that far.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        YourReports()
    }
}

/** What the "What you see" rows offer, pure so the dependant lock can be tested. */
internal object TierChoices {
    /**
     * Whether [action] may be picked for [tier]. An adult may pick any. A
     * dependant can only tighten: nothing looser than the child default for the
     * tier (decision 2), which is the same floor [dev.forgesworn.skative.protocol.TierSettings.clampFor] applies.
     */
    fun enabled(
        tier: dev.forgesworn.skative.protocol.ReportTier,
        action: dev.forgesworn.skative.protocol.TierAction,
        dependant: Boolean,
    ): Boolean = !dependant ||
        action.ordinal >= dev.forgesworn.skative.protocol.TierSettings.DEPENDANT[tier].ordinal

    /** True when at least one option for [tier] is locked, so the row says who set it. */
    fun locked(tier: dev.forgesworn.skative.protocol.ReportTier, dependant: Boolean): Boolean =
        dev.forgesworn.skative.protocol.TierAction.entries.any { !enabled(tier, it, dependant) }
}

/**
 * Settings > Feed > "What you see" (report abuse v1a): Never OK, Harmful and
 * Unpleasant, each Show, Blur or Hide. A dependant's looser options are
 * greyed with who set them, like the Everyone switch: the control stays
 * visible rather than vanishing, because the honest thing is to say who
 * decided. Below: "Use the stricter settings", and the reporters the rider
 * has overruled, each with Reset.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhatYouSee() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val container = remember { SkativeContainer.get(context) }
    val filter = container.reportFilter
    val effective by filter.settings.collectAsState(initial = dev.forgesworn.skative.protocol.TierSettings.ADULT)
    val dependant by filter.dependant.collectAsState(initial = false)
    val strikes by filter.strikes.collectAsState(initial = emptyMap())
    val guardianName by container.feedPreferences.guardianName.collectAsState(initial = null)
    val friends by remember { container.friends.observeFriends() }.collectAsState(initial = emptyList())
    val profiles by remember {
        container.database.profileDao().observeAll().map { rows ->
            rows.mapNotNull { row -> row.displayName?.takeIf { it.isNotBlank() }?.let { row.pubkey to it } }.toMap()
        }
    }.collectAsState(initial = emptyMap())

    Column(Modifier.padding(top = 16.dp)) {
        Text(stringResource(R.string.see_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.see_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        dev.forgesworn.skative.protocol.ReportTier.entries.forEach { tier ->
            Column(Modifier.padding(top = 8.dp)) {
                Text(
                    stringResource(dev.forgesworn.skative.ui.feed.ReportSheetRules.tierLabelRes(tier)),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (TierChoices.locked(tier, dependant)) {
                    Text(
                        guardianName?.let { stringResource(R.string.see_set_by_signet, it) }
                            ?: stringResource(R.string.see_set_by_signet_nameless),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    dev.forgesworn.skative.protocol.TierAction.entries.forEach { action ->
                        FilterChip(
                            selected = effective[tier] == action,
                            enabled = TierChoices.enabled(tier, action, dependant),
                            onClick = { scope.launch { filter.setTierAction(tier, action) } },
                            label = {
                                Text(
                                    stringResource(
                                        when (action) {
                                            dev.forgesworn.skative.protocol.TierAction.SHOW -> R.string.see_show
                                            dev.forgesworn.skative.protocol.TierAction.BLUR -> R.string.see_blur
                                            dev.forgesworn.skative.protocol.TierAction.HIDE -> R.string.see_hide
                                        },
                                    ),
                                )
                            },
                        )
                    }
                }
            }
        }
        if (effective != dev.forgesworn.skative.protocol.TierSettings.DEPENDANT) {
            TextButton(onClick = { scope.launch { filter.useStricterSettings() } }) {
                Text(stringResource(R.string.see_stricter))
            }
        }
        if (strikes.isNotEmpty()) {
            Text(
                stringResource(R.string.see_overruled_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 12.dp),
            )
            strikes.entries.sortedBy { it.key }.forEach { (pubkey, count) ->
                Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = friends.firstOrNull { it.pubkey.equals(pubkey, ignoreCase = true) }?.displayName
                                ?: profiles[pubkey]
                                ?: runCatching {
                                    dev.forgesworn.skative.protocol.Nip19.encodeNpub(pubkey).take(20) + "…"
                                }.getOrDefault(pubkey.take(16) + "…"),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(
                                if (count >= dev.forgesworn.skative.protocol.ContentFilter.STRIKES_TO_IGNORE) R.string.see_overruled_ignored
                                else R.string.see_overruled_stranger,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { scope.launch { filter.resetStrikes(pubkey) } }) {
                        Text(stringResource(R.string.see_overruled_reset))
                    }
                }
            }
        }
    }
}

/**
 * The reports the rider has made, each with a way to take it back (§35 session 7).
 *
 * Withdrawing asks the relays to drop the report; it cannot promise anyone has
 * forgotten it, so the copy says "asks" and never "deleted". It does not undo a
 * mute, and it changes nothing about what a report does (§29e is session 13's).
 */
@Composable
private fun YourReports() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val container = remember { SkativeContainer.get(context) }
    val reports by remember { container.reports.observeMine() }.collectAsState(initial = emptyList())
    if (reports.isEmpty()) return

    // Private contact labels win on this phone and update immediately after a rename.
    val names by remember {
        combine(container.database.profileDao().observeAll(), container.friends.observeFriends()) { profiles, friends ->
            profiles.mapNotNull { row -> row.displayName?.takeIf { it.isNotBlank() }?.let { row.pubkey.lowercase() to it } }.toMap() +
                friends.associate { it.pubkey.lowercase() to it.displayName }
        }
    }.collectAsState(initial = emptyMap())
    var withdrawing by remember { mutableStateOf<String?>(null) }
    val dateFormat = remember { android.text.format.DateFormat.getMediumDateFormat(context) }

    Text(
        "Your reports",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 16.dp),
    )
    reports.forEach { report ->
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = names[report.targetPubkey.lowercase()] ?: dev.forgesworn.skative.social.shortIdentifier(report.targetPubkey),
                    style = MaterialTheme.typography.bodyMedium,
                )
                // A private report has no event id to be "sent" by, so only a public one can be "not sent yet".
                val what = listOf(
                    dev.forgesworn.skative.ui.common.reportLabel(
                        dev.forgesworn.skative.protocol.ReportType.fromTag(report.type)
                            ?: dev.forgesworn.skative.protocol.ReportType.OTHER,
                    ),
                    dateFormat.format(java.util.Date(report.createdAt)),
                ) + listOfNotNull(
                    stringResource(R.string.reports_private).takeIf { report.isPrivate },
                    "Not sent yet".takeIf { !report.isPrivate && report.eventId == null },
                )
                Text(
                    text = what.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // The reported rider asked for a second look: Withdraw sits beside this line.
                if (report.secondLookAt != null) {
                    Text(
                        text = stringResource(
                            R.string.reports_second_look,
                            names[report.targetPubkey.lowercase()] ?: dev.forgesworn.skative.social.shortIdentifier(report.targetPubkey),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (report.note.isNotBlank()) {
                    Text(
                        text = report.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = { withdrawing = report.id }) { Text("Withdraw") }
        }
    }
    withdrawing?.let { reportId ->
        AlertDialog(
            onDismissRequest = { withdrawing = null },
            title = { Text("Withdraw this report?") },
            text = {
                val private = reports.firstOrNull { it.id == reportId }?.takeIf { it.isPrivate }
                Text(
                    if (private != null) {
                        stringResource(
                            R.string.reports_withdraw_private_body,
                            names[private.targetPubkey.lowercase()] ?: dev.forgesworn.skative.social.shortIdentifier(private.targetPubkey),
                        )
                    } else {
                        "Skative asks the relays to drop it. Anyone who has already seen it may keep a copy."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        withdrawing = null
                        scope.launch {
                            // Logged out between the list and the tap: nothing to withdraw as.
                            val done = runCatching { container.reports.withdraw(reportId) }.isSuccess
                            container.outbox.kick()
                            if (done) {
                                android.widget.Toast.makeText(
                                    context,
                                    context.getString(R.string.report_withdraw_queued),
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                ) { Text("Withdraw") }
            },
            dismissButton = { TextButton(onClick = { withdrawing = null }) { Text("Keep it") } },
        )
    }
}

/**
 * The plain warning §14 asks for, in one place so the Settings switch and the
 * Friends tab's first-run notice cannot drift apart.
 */
internal const val FEED_WARNING: String =
    "The Everyone feed shows clips from anyone on Nostr who tagged them skate, scooter or BMX. " +
        "Nobody moderates it — not Skative, not anyone — so you may see things you would rather not. " +
        "You can mute an account or report it from any clip, and you can turn this off again here."

@Composable
private fun NetworkSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val networkSettings = remember { SkativeContainer.get(context).networkSettings }

    val relays by networkSettings.relays.collectAsState(initial = RelayPool.DEFAULT_RELAYS)
    val blossomServer by networkSettings.blossomServer.collectAsState(initial = NetworkSettings.DEFAULT_BLOSSOM_SERVER)
    val mapStyle by networkSettings.mapStyleUrl.collectAsState(initial = NetworkSettings.DEFAULT_MAP_STYLE_URL)

    // rememberSaveable (small opportunities, review round 6): a dark-mode,
    // font-size or locale change recreates the activity and would otherwise
    // empty a relay URL the rider was mid-typing.
    var newRelay by rememberSaveable { mutableStateOf("") }
    // Keyed on the committed value, not on every keystroke: this only resets
    // while the rider is not mid-edit -- on first load, and after a save (be
    // it theirs or "Reset to defaults") lands back through the flow.
    var blossomText by remember(blossomServer) { mutableStateOf(blossomServer) }
    var mapStyleText by remember(mapStyle) { mutableStateOf(mapStyle) }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text("Relays", style = MaterialTheme.typography.titleSmall)
        Text(
            "Skative talks to all of these at once and merges what comes back.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
        )
        relays.forEach { relay ->
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            ) {
                Text(relay, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                IconButton(
                    onClick = { scope.launch { networkSettings.setRelays(relays - relay) } },
                    // Deleting the last relay used to leave the datastore key
                    // empty, which the relays flow read back as "unset" and
                    // put the three defaults straight back -- silently
                    // reconnecting a rider to relays they had just removed
                    // (review round 6, P2). Refusing the tap here is simpler
                    // and more honest than the fix landing one screen away.
                    enabled = relays.size > 1,
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = "Remove relay")
                }
            }
        }
        if (relays.size <= 1) {
            Text(
                "Skative needs at least one relay.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            OutlinedTextField(
                value = newRelay,
                onValueChange = { newRelay = it },
                label = { Text("wss://relay.example.com") },
                singleLine = true,
                isError = newRelay.isNotBlank() && !isValidRelayUrl(newRelay),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    val toAdd = newRelay.trim()
                    scope.launch { networkSettings.setRelays(relays + toAdd) }
                    newRelay = ""
                },
                enabled = isValidRelayUrl(newRelay),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add relay")
            }
        }
        relayUrlProblem(newRelay)?.let { problem ->
            Text(
                problem,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(modifier = Modifier.padding(top = 12.dp))
        Text("Blossom server", style = MaterialTheme.typography.titleSmall)
        val blossomProblem = blossomText.takeIf { it.isNotBlank() }?.let { blossomServerProblem(it) }
        OutlinedTextField(
            value = blossomText,
            onValueChange = { blossomText = it },
            singleLine = true,
            isError = blossomProblem != null,
            supportingText = {
                // Why the address cannot be saved, in place of the help line,
                // so a refused http:// server is never a silent no-op.
                Text(
                    blossomProblem ?: ("Where clip and sticker blobs are uploaded. Default: " +
                        "${NetworkSettings.DEFAULT_BLOSSOM_SERVER} -- blossom.primal.net rejects encrypted blobs."),
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        Row(modifier = Modifier.padding(top = 4.dp)) {
            Button(
                onClick = { scope.launch { networkSettings.setBlossomServer(blossomText.trim()) } },
                enabled = blossomText.isNotBlank() && blossomProblem == null && blossomText.trim() != blossomServer,
            ) { Text("Save") }
        }

        // §18d: the tile server is the one third party the app talks to that
        // is not a relay or a blob store, and the sentence under it says
        // plainly what opening the map tells it. It is a row here rather than
        // a constant because a rider who would rather that were somebody else
        // -- or their own machine -- has to be able to say so.
        Spacer(modifier = Modifier.padding(top = 12.dp))
        Text("Map tiles", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = mapStyleText,
            onValueChange = { mapStyleText = it },
            singleLine = true,
            isError = mapStyleText.isNotBlank() && !isValidHttpsUrl(mapStyleText),
            supportingText = {
                Text(
                    "Opening the map fetches tiles from this server, which tells it roughly where you " +
                        "are looking. Nothing else uses it. Default: ${NetworkSettings.DEFAULT_MAP_STYLE_URL}",
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        Row(modifier = Modifier.padding(top = 4.dp)) {
            Button(
                onClick = { scope.launch { networkSettings.setMapStyleUrl(mapStyleText.trim()) } },
                enabled = isValidHttpsUrl(mapStyleText) && mapStyleText.trim() != mapStyle,
            ) { Text("Save") }
        }

        Spacer(modifier = Modifier.padding(top = 12.dp))
        Row {
            TextButton(
                onClick = {
                    scope.launch {
                        networkSettings.setRelays(RelayPool.DEFAULT_RELAYS)
                        networkSettings.setBlossomServer(NetworkSettings.DEFAULT_BLOSSOM_SERVER)
                        networkSettings.setMapStyleUrl(NetworkSettings.DEFAULT_MAP_STYLE_URL)
                    }
                },
            ) { Text("Reset to defaults") }
        }
    }
}

/**
 * Whether this is a relay address Skative can actually reach.
 *
 * `ws://` is refused rather than accepted and then quietly dropped: the
 * platform's cleartext policy blocks a plain WebSocket, so a rider who typed
 * one would get a relay in their list that never connects and never says why.
 */
internal fun isValidRelayUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("wss://") && trimmed.length > "wss://".length
}

/** The reason a typed relay was refused, or null while it is fine. */
internal fun relayUrlProblem(url: String): String? {
    val trimmed = url.trim()
    return when {
        trimmed.isBlank() || isValidRelayUrl(trimmed) -> null
        trimmed.startsWith("ws://") ->
            "Android blocks plain ws:// connections. Ask the relay for its wss:// address."
        else -> "Relay addresses start with wss://"
    }
}

/**
 * Every server this screen configures is reached over TLS or not at all.
 *
 * Android's cleartext policy would block a plain `http://` anyway, so
 * accepting one here would only give a rider a setting that never works and
 * never says why -- the same reasoning [isValidRelayUrl] refuses `ws://` on.
 */
private fun isValidHttpsUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("https://") && trimmed.length > "https://".length
}

private fun Modifier.clickableIfIdle(state: BackupState, onClick: () -> Unit): Modifier =
    if (state == BackupState.Idle) this.clickable(onClick = onClick) else this

@Composable
private fun ProgressRow(text: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

@Composable
private fun ResultRow(text: String, isError: Boolean = false, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) }
    }
}

@Composable
private fun ReleaseCard(
    release: Release,
    installState: InstallState,
    notificationsEnabled: Boolean,
    onInstallPermissionNeeded: () -> Unit,
    onDownloadAndInstall: () -> Unit,
    onInstallDownloaded: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text(
            text = "Version ${release.version} available (${formatBytes(release.size)})",
            style = MaterialTheme.typography.titleSmall,
        )
        if (release.notes.isNotBlank()) {
            Text(
                text = release.notes,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
            )
        }

        when (installState) {
            is InstallState.Idle -> {
                // "Download", not "Download and install": the two are
                // separate steps now (installViaPackageInstaller no longer
                // runs the moment the bytes land), so the button says what it
                // is actually about to do.
                Button(onClick = onDownloadAndInstall) { Text("Download") }
            }
            is InstallState.NeedsInstallPermission -> {
                Column {
                    Text(
                        text = "Allow Skative to install updates first.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Row {
                        OutlinedButton(onClick = onInstallPermissionNeeded) { Text("Grant permission") }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = onDownloadAndInstall) { Text("Retry") }
                    }
                }
            }
            is InstallState.Downloading -> {
                val progress = if (installState.totalBytes > 0) {
                    (installState.bytesRead.toFloat() / installState.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Text(
                    text = "Downloading… ${formatBytes(installState.bytesRead)} / ${formatBytes(installState.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
                )
            }
            is InstallState.Verifying -> {
                Text("Verifying download…", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp))
            }
            // Downloaded and verified, and deliberately waiting for the
            // rider's own tap: installing is what costs the ~20 s close, and
            // that should happen when the rider is ready for it, not the
            // instant the last byte lands -- they may have started the
            // download and put the phone down.
            is InstallState.Downloaded -> {
                Column {
                    Text(
                        text = "Downloaded. Tap Install when you're ready: Skative will close for about " +
                            "20 seconds while Android installs it.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Button(onClick = onInstallDownloaded) { Text("Install") }
                }
            }
            // The warning lives here, not only on Replacing, because this is
            // the state that is on screen for as long as the rider takes to
            // answer Android's dialog. Once they have answered there is no
            // time left to read anything: the app leaves that instant, on
            // purpose -- so the same sentence (ApkInstaller.readyToLeaveMessage)
            // covers both states, said as early and for as long as possible.
            is InstallState.AwaitingUserConfirmation -> {
                Text(
                    text = ApkInstaller.readyToLeaveMessage(notificationsEnabled),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            // No spinner and no Retry: the process that would have to update
            // either one is being force-stopped by the replacement it just
            // asked for. This is the last frame Skative gets to draw, and it
            // is not drawn for long -- the task is removed in the same frame.
            is InstallState.Replacing -> {
                Text(
                    text = ApkInstaller.readyToLeaveMessage(notificationsEnabled),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            is InstallState.Installed -> {
                Text("Version ${release.version} is installed.", style = MaterialTheme.typography.bodySmall)
            }
            // The reason is said once, by the section above: it has to be
            // there whether or not the relays have found the release again.
            // What belongs here is the thing that needs a release to exist --
            // the button that tries it a second time.
            is InstallState.Failed -> {
                Button(onClick = onDownloadAndInstall) { Text("Retry") }
            }
        }
    }
}

/**
 * The Activity behind a composable's Context, or null.
 *
 * Only [android.app.Activity.finishAndRemoveTask] takes the task out of
 * recents with it, and the application context cannot do that.
 */
private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun statusText(state: UpdateState): String = when (state) {
    is UpdateState.NotConfigured -> "Update checking is not configured yet."
    is UpdateState.Checking -> "Checking for updates…"
    is UpdateState.Current -> "You're on the latest version."
    is UpdateState.Unreachable -> "Couldn't reach the update relays. Try again later."
    is UpdateState.Behind -> "A new version is available."
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

private fun currentVersionCode(context: android.content.Context): Long = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    PackageInfoCompat.getLongVersionCode(info)
} catch (_: Exception) {
    0L
}

/** §32c: "Play tutorials inside Skative". Off by default; the U18 build will force it off. */
@Composable
private fun TutorialsSetting() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val container = remember { SkativeContainer.get(context) }
    val settings by container.tutorialPreferences.settings.collectAsState(initial = dev.forgesworn.skative.core.TutorialSettings())
    ListItem(
        headlineContent = { Text(stringResource(R.string.tutorial_setting_title)) },
        supportingContent = { Text(stringResource(R.string.tutorial_setting_summary)) },
        trailingContent = {
            Switch(
                checked = settings.playInApp,
                onCheckedChange = { checked -> scope.launch { container.tutorialPreferences.setPlayInApp(checked) } },
            )
        },
    )
}

@Composable
private fun SectionHeader(text: String) {
    Column(modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp)) {
        Text(text = text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

/**
 * The Identity row.
 *
 * The subtitle says whether the phone is logged in, and whether My Signet is
 * answering right now -- the truth about whether the next publish goes out.
 */
@Composable
private fun IdentityRow(onOpenIdentity: () -> Unit) {
    val context = LocalContext.current
    val container = remember { dev.forgesworn.skative.data.SkativeContainer.get(context) }
    val pubkey by container.signers.activePubkey.collectAsState()
    val reachable by container.signers.signetReachable.collectAsState()

    ListItem(
        leadingContent = { Icon(Icons.Filled.VpnKey, contentDescription = null) },
        headlineContent = { Text("Identity") },
        supportingContent = {
            Text(
                when {
                    pubkey == null -> "Not logged in"
                    reachable -> "Signing with My Signet"
                    else -> "Logged in with My Signet · not answering right now"
                },
            )
        },
        trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
        modifier = Modifier.clickable(onClick = onOpenIdentity),
    )
}
