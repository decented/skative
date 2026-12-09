@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.search

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.SearchResult
import dev.forgesworn.skative.core.SearchResultKind
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipCardWidth
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.player.PlayerDeck
import java.io.File

/** A full-screen search across tricks, contexts, spots and the rider's own clips (spec §34). */
@Composable
fun SearchScreen(
    enabledSports: List<Sport>,
    onBack: () -> Unit,
    onOpenTrick: (Sport, String) -> Unit,
    /** A clip in "Your clips" opens the player on the row of matching clips; the host gates it behind login. */
    onOpenDeck: (PlayerDeck) -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: SearchViewModel = viewModel(factory = SearchViewModel.factory(application, enabledSports))
    val query by viewModel.query.collectAsStateWithLifecycle()
    val shown by viewModel.results.collectAsStateWithLifecycle()
    val results = shown.results
    val clips by viewModel.clips.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    OutlinedTextField(
                        value = query,
                        onValueChange = viewModel::setQuery,
                        placeholder = { Text(stringResource(R.string.search_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { viewModel.setQuery("") }) {
                                    Icon(Icons.Filled.Clear, contentDescription = stringResource(R.string.dismiss))
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        LaunchedEffect(Unit) { focusRequester.requestFocus() }

        if (query.isBlank()) {
            Column(Modifier.fillMaxSize().padding(padding).padding(32.dp)) {
                Icon(Icons.Filled.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }

        if (results.isEmpty) {
            Column(Modifier.fillMaxSize().padding(padding).padding(32.dp)) {
                Text(stringResource(R.string.search_no_results), style = MaterialTheme.typography.bodyLarge)
            }
            return@Scaffold
        }

        val tricksTitle = stringResource(R.string.search_tricks)
        val contextsTitle = stringResource(R.string.search_contexts)
        val spotsTitle = stringResource(R.string.search_spots)
        val claimsTitle = stringResource(R.string.search_your_clips)

        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            resultGroup(tricksTitle, results.tricks) { result ->
                result.sport?.let { onOpenTrick(it, result.id) }
            }
            resultGroup(contextsTitle, results.contexts, onClick = null)
            resultGroup(spotsTitle, results.spots, onClick = null)
            // The rider's clips are one row of cards: the row the player pages.
            SearchShelves.shelf(results.claims, claimsTitle).firstOrNull()?.let { shelf ->
                item(key = "header-$claimsTitle") {
                    Text(
                        text = shelf.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
                item(key = "row-$claimsTitle") {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                    ) {
                        items(shelf.items, key = { it }) { claimId ->
                            val clip = clips[claimId] ?: return@items
                            ClipCard(
                                title = clip.title,
                                subtitle = clip.subtitle,
                                width = ClipCardWidth.COMPACT,
                                // The query this row was found by, which the
                                // field may already have moved past.
                                onClick = { onOpenDeck(PlayerDeck.search(shown.query, claimId)) },
                                badge = { OutcomeBadge(clip.outcome) },
                            ) {
                                // The caption names it: described again, TalkBack said it twice.
                                ClipPicture(File(clip.stickerPath), null)
                            }
                        }
                    }
                }
                item(key = "divider-$claimsTitle") { HorizontalDivider(Modifier.padding(top = 8.dp)) }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.resultGroup(
    title: String,
    items: List<SearchResult>,
    onClick: ((SearchResult) -> Unit)?,
) {
    if (items.isEmpty()) return
    item(key = "header-$title") {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        )
    }
    // The same id can exist in more than one sport's catalogue (e.g. a
    // "one-hander" trick id defined for both scooter and BMX), so the key is
    // the result's own [SearchResult.rowKey] -- decided and tested beside the
    // search index rather than spelled out here, where nothing can check it.
    items(items, key = { it.rowKey }) { result ->
        ListItem(
            headlineContent = { Text(result.title) },
            supportingContent = result.subtitle?.let { { Text(it) } },
            modifier = if (onClick != null) Modifier.clickable { onClick(result) } else Modifier,
        )
    }
    item(key = "divider-$title") { HorizontalDivider() }
}
