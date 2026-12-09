@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.forgesworn.skative.ui.part

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.PartSourceChapter
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.data.db.PartEntity
import dev.forgesworn.skative.protocol.PartChapter
import dev.forgesworn.skative.protocol.Visibility
import dev.forgesworn.skative.ui.common.sendFile
import dev.forgesworn.skative.ui.import.formatDuration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File

@Composable
fun SavedPartsScreen(sport: Sport, onBack: () -> Unit, onOpen: (String) -> Unit, onNew: () -> Unit) {
    val container = SkativeContainer.get(LocalContext.current.applicationContext as Application)
    val flow = remember(container, sport) { container.signers.activePubkey.flatMapLatest { owner ->
        owner?.let { container.database.partDao().observeFor(it, sport.id) } ?: flowOf(emptyList())
    } }
    val parts by flow.collectAsState(initial = emptyList())
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.part_saved_list_title, sport.displayName)) },
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        actions = { TextButton(onClick = onNew) { Text(stringResource(R.string.part_saved_make)) } }) }) { padding ->
        LazyColumn(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (parts.isEmpty()) item { Text(stringResource(R.string.part_saved_list_empty), Modifier.padding(16.dp)) }
            items(parts, key = { it.id }) { part ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(part.id) }.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AsyncImage(model = part.posterPath, contentDescription = null, modifier = Modifier.size(88.dp))
                    Column {
                        Text(part.title, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.part_saved_duration_tier, formatDuration(part.durationMs), tierName(part.visibility)))
                    }
                }
            }
        }
    }
}

data class SavedPartUiState(val loading: Boolean = true, val part: PartEntity? = null, val jobs: List<OutboxEntity> = emptyList(),
    val publicAllowed: Boolean = false, val error: String? = null, val deleted: Boolean = false,
    /** A source clip is marked not for under-18s, so this part is too and the rider cannot clear it. */
    val u18Locked: Boolean = false)

private data class SavedPartSnapshot(val part: PartEntity?, val jobs: List<OutboxEntity>, val allowed: Boolean, val u18Locked: Boolean)

/** Which job the part screen shows and retries, and how a failure reads. Pure, so it is tested without a device. */
object SavedPartJobs {
    private val unfinished = setOf("PENDING", "RUNNING", "FAILED")

    /**
     * The oldest unfinished job. A failed withdrawal blocks the publish queued behind it, so it comes
     * first (a withdrawal wins a tie on time) and Retry reaches it instead of the publish it is holding up.
     */
    fun blocking(jobs: List<OutboxEntity>): OutboxEntity? =
        jobs.filter { it.state in unfinished }
            .minWithOrNull(compareBy<OutboxEntity>({ it.createdAt }, { if (it.type == "UNPUBLISH_PART") 0 else 1 }))

    /** Every failed job for the part, oldest first: Retry puts them all back so the withdrawal runs before the publish. */
    fun failed(jobs: List<OutboxEntity>): List<OutboxEntity> =
        jobs.filter { it.state == "FAILED" }.sortedWith(compareBy<OutboxEntity>({ it.createdAt }, { if (it.type == "UNPUBLISH_PART") 0 else 1 }))

    private val classNames = Regex("""\b(java|javax|kotlin|kotlinx|okhttp3|okio|android|androidx)\.\w""")

    /** [raw] when a rider could read it, else null: never an exception class name or a stack-shaped message. */
    fun plain(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > 200 || text.contains("Exception") || text.contains("Throwable") || classNames.containsMatchIn(text)) return null
        return text
    }
}

class SavedPartViewModel(application: Application, private val id: String) : AndroidViewModel(application) {
    private val container = SkativeContainer.get(application)
    val state = MutableStateFlow(SavedPartUiState())
    init {
        viewModelScope.launch {
            combine(container.database.partDao().observeOne(id), container.database.outboxDao().observeForClaim(id),
                container.signers.activePubkey, container.feedGate.publicSharing) { part, jobs, owner, allowed ->
                val mine = part?.takeIf { it.ownerPubkey == owner }
                SavedPartSnapshot(mine, jobs.filter { it.pubkey == owner && it.type in listOf("PUBLISH_PART", "UNPUBLISH_PART") }, allowed,
                    mine?.let { container.partPublisher.u18Locked(it) } ?: false)
            }.collect { snapshot -> state.update { it.copy(loading = false, part = snapshot.part, jobs = snapshot.jobs,
                publicAllowed = snapshot.allowed, u18Locked = snapshot.u18Locked) } }
        }
    }
    fun share(tier: Visibility, u18: Boolean) = action {
        container.partPublisher.share(id, tier, u18); container.outbox.kick()
    }
    fun delete() = action { container.partPublisher.delete(id); container.outbox.kick(); state.update { it.copy(deleted = true) } }
    /** Puts the shown job and every other failed job for this part back, so a failed withdrawal is not left blocking its publish. */
    fun retry(jobId: String) = action {
        val ids = (listOf(jobId) + SavedPartJobs.failed(state.value.jobs).map { it.id }).distinct()
        ids.forEach { container.outbox.retry(it) }
        container.outbox.kick()
    }
    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block(); state.update { it.copy(error = null) } }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val fallback = getApplication<Application>().getString(R.string.part_saved_change_failed)
                state.update { it.copy(error = SavedPartJobs.plain(failure.message) ?: fallback) }
            }
        }
    }
    companion object {
        fun factory(application: Application, id: String) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = SavedPartViewModel(application, id) as T
        }
    }
}

@Composable
fun SavedPartScreen(id: String, onBack: () -> Unit, onOpenClaim: (String) -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val model: SavedPartViewModel = viewModel(key = "saved-part-$id", factory = SavedPartViewModel.factory(application, id))
    val state by model.state.collectAsState()
    var share by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf<String?>(null) }
    val exportFailed = stringResource(R.string.part_saved_export_failed)
    LaunchedEffect(state.deleted) { if (state.deleted) onBack() }
    val part = state.part
    val chapters = remember(part?.chapters) { runCatching { Json.decodeFromString<List<PartSourceChapter>>(part?.chapters.orEmpty()) }.getOrDefault(emptyList()) }
    Scaffold(topBar = { TopAppBar(title = { Text(part?.title ?: stringResource(R.string.part_saved_default_title)) }, navigationIcon = {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
    }) }) { padding ->
        LazyColumn(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (part == null) item { Text(stringResource(if (state.loading) R.string.part_saved_loading else R.string.part_saved_not_here), Modifier.padding(16.dp)) }
            else {
                item {
                    if (File(part.filePath).isFile) SavedPartVideo(part) else Text(stringResource(R.string.part_saved_video_missing))
                    Text(stringResource(R.string.part_saved_duration_tier, formatDuration(part.durationMs), tierName(part.visibility)), Modifier.padding(horizontal = 16.dp))
                    if (part.publishedAt != null) Text(stringResource(R.string.part_saved_shared), Modifier.padding(horizontal = 16.dp))
                }
                val pending = SavedPartJobs.blocking(state.jobs)
                if (pending != null) item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(if (pending.type == "UNPUBLISH_PART") R.string.part_saved_withdrawing else R.string.part_saved_sharing))
                        if (pending.state != "FAILED") LinearProgressIndicator(progress = { pending.progress / 100f }, modifier = Modifier.fillMaxWidth())
                        if (pending.lastError != null || pending.state == "FAILED") Text(
                            SavedPartJobs.plain(pending.lastError) ?: stringResource(R.string.part_saved_send_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (pending.state == "FAILED") TextButton(onClick = { model.retry(pending.id) }) { Text(stringResource(R.string.part_saved_retry)) }
                    }
                }
                item {
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { share = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.part_saved_who)) }
                        OutlinedButton(onClick = { exportError = if (sendFile(context, File(part.filePath), "video/mp4")) null else exportFailed }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.part_saved_export)) }
                        OutlinedButton(onClick = { delete = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.part_saved_delete)) }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        exportError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        Text(stringResource(R.string.part_saved_chapters), style = MaterialTheme.typography.titleMedium)
                    }
                }
                items(chapters) { chapter -> TextButton(onClick = { onOpenClaim(chapter.claimId) }) {
                    Text(stringResource(R.string.part_saved_chapter, formatDuration(chapter.startMs), chapter.label))
                } }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    if (share && part != null) PartShareDialog(part, state.publicAllowed, state.u18Locked, onDismiss = { share = false }) { tier, u18 ->
        share = false; model.share(tier, u18)
    }
    if (delete) AlertDialog(onDismissRequest = { delete = false }, title = { Text(stringResource(R.string.part_saved_delete_title)) }, text = {
        Text(stringResource(R.string.part_saved_delete_body))
    }, confirmButton = { TextButton(onClick = { delete = false; model.delete() }) { Text(stringResource(R.string.part_saved_delete_confirm)) } },
        dismissButton = { TextButton(onClick = { delete = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun SavedPartVideo(part: PartEntity) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember(part.id, part.filePath) { ExoPlayer.Builder(context).build().apply {
        setMediaItem(MediaItem.fromUri(File(part.filePath).toUri())); prepare(); playWhenReady = false
    } }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); player.release() }
    }
    val screen = LocalConfiguration.current
    val ratio = (part.width.toFloat() / part.height.coerceAtLeast(1)).coerceIn(0.5f, 2.5f)
    val playerHeight = minOf(screen.screenWidthDp / ratio, screen.screenHeightDp * 0.55f).dp
    AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = true } },
        // A portrait part at full width is taller than the screen, and the player takes the drag that would scroll
        // to the buttons under it. So the player never takes more than about half the screen; it letterboxes itself.
        modifier = Modifier.fillMaxWidth().height(playerHeight))
}

@Composable
private fun PartShareDialog(part: PartEntity, allowed: Boolean, u18Locked: Boolean, onDismiss: () -> Unit, onShare: (Visibility, Boolean) -> Unit) {
    var tier by remember(part.id) { mutableStateOf(Visibility.valueOf(part.visibility)) }
    var u18 by remember(part.id) { mutableStateOf(part.notForU18) }
    // A flagged source decides it: shown ticked and disabled, whatever was chosen before.
    val u18Checked = u18Locked || u18
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.part_share_title)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (choice in Visibility.entries) Row(Modifier.fillMaxWidth().clickable(enabled = choice != Visibility.PUBLIC || allowed) { tier = choice }) {
                RadioButton(selected = tier == choice, onClick = { tier = choice }, enabled = choice != Visibility.PUBLIC || allowed)
                Text(tierName(choice.name), Modifier.padding(top = 12.dp))
            }
            Text(stringResource(when (tier) {
                Visibility.PRIVATE -> R.string.part_share_private_hint
                Visibility.FRIENDS -> R.string.part_share_friends_hint
                Visibility.PUBLIC -> R.string.part_share_public_hint
            }))
            if (!allowed) Text(stringResource(R.string.part_share_public_off))
            Text(stringResource(R.string.part_share_links))
            if (part.hasMusic) Text(stringResource(R.string.part_share_music))
            Row(Modifier.fillMaxWidth().toggleable(value = u18Checked, enabled = !u18Locked, role = Role.Checkbox, onValueChange = { u18 = it }),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = u18Checked, onCheckedChange = null, enabled = !u18Locked)
                Text(stringResource(R.string.part_share_u18), Modifier.padding(start = 8.dp))
            }
            if (u18Locked) Text(stringResource(R.string.part_share_u18_locked))
        }
    }, confirmButton = { TextButton(onClick = { onShare(tier, u18Checked) }, enabled = tier != Visibility.PUBLIC || allowed) {
        Text(stringResource(when (tier) {
            Visibility.PUBLIC -> R.string.part_share_confirm_public
            Visibility.PRIVATE -> R.string.part_share_confirm_private
            Visibility.FRIENDS -> R.string.part_share_confirm_friends
        }))
    } }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

/** One name per audience, in the list, the dialog and the status line. */
@Composable
private fun tierName(visibility: String): String = stringResource(when (visibility) {
    "FRIENDS" -> R.string.part_saved_tier_friends
    "PUBLIC" -> R.string.part_saved_tier_public
    else -> R.string.part_saved_tier_private
})

/** A part has chapters, not a vouch of its own. The original claim is the evidence. */
@Composable
fun PartChapterLinks(chapters: List<PartChapter>, onOpenClaim: (String) -> Unit, onOpenTrick: (String, String) -> Unit) {
    if (chapters.isEmpty()) return
    val application = LocalContext.current.applicationContext as Application
    val scope = rememberCoroutineScope()
    var missing by remember { mutableStateOf(false) }
    Text(stringResource(R.string.part_saved_chapters), style = MaterialTheme.typography.titleMedium)
    for (chapter in chapters) {
        TextButton(onClick = {
            val address = chapter.claimAddress
            if (address == null) onOpenTrick(chapter.sport, chapter.trickId)
            else scope.launch {
                if (chapter.claimPublic || SkativeContainer.get(application).database.remoteClaimDao().byAddress(address) != null)
                    onOpenClaim(address)
                else missing = true
            }
        }) {
            Text(stringResource(if (chapter.claimAddress != null) R.string.part_saved_chapter_linked else R.string.part_saved_chapter,
                formatDuration(chapter.startMs), chapter.label))
        }
    }
    if (missing) Text(stringResource(R.string.part_saved_clip_missing))
}
