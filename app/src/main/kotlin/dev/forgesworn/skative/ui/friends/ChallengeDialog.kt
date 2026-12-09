package dev.forgesworn.skative.ui.friends

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.social.Friend

/**
 * The terms of a challenge (decisions-v0.2 §19).
 *
 * Tries is the one rule skaters actually vary, and live-only is the one §19
 * added on 2026-09-09 -- and it is offered here rather than mid-game because
 * the opponent "accepts on those terms or not at all", which only means
 * anything if the terms are set before the first move. The word (§19b) is the
 * other term: the sport's own, SKATIVE, or the rider's own.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChallengeDialog(
    friend: Friend,
    tries: Int,
    liveOnly: Boolean,
    /**
     * §35 review: a rider with more than one sport enabled was always
     * challenged in whichever sport happens first in [Sport.entries], with
     * no way to say otherwise. Shown only when there is a real choice to
     * make -- one sport is exactly the old, silent behaviour.
     */
    enabledSports: List<Sport>,
    selectedSport: Sport,
    onSportChanged: (Sport) -> Unit,
    onTriesChanged: (Int) -> Unit,
    onLiveOnlyChanged: (Boolean) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
    /** A line under the terms, for a challenge opened from a trick (the friend page); null for none. */
    hint: String? = null,
    /** A random trick from both bags (§19a). The switch shows only when [onBothBagsChanged] is given. */
    bothBags: Boolean = false,
    onBothBagsChanged: ((Boolean) -> Unit)? = null,
    /** §19b: which word chip is on, what was typed for "Your own...", and whether the hint shows. */
    word: GameWords.Choice = GameWords.Choice.SPORT,
    customWord: String = "",
    customRefused: Boolean = false,
    onWordChanged: (GameWords.Choice) -> Unit = {},
    onCustomWordChanged: (String) -> Unit = {},
) {
    val sendable = GameWords.resolve(word, customWord, selectedSport) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.game_challenge_title, friend.displayName)) },
        text = {
            Column {
                if (enabledSports.size > 1) {
                    Text(stringResource(R.string.game_sport_label), style = MaterialTheme.typography.labelMedium)
                    SingleChoiceSegmentedButtonRow {
                        enabledSports.forEachIndexed { index, sport ->
                            SegmentedButton(
                                selected = selectedSport == sport,
                                onClick = { onSportChanged(sport) },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = enabledSports.size),
                            ) { Text("${sport.emoji} ${sport.displayName}") }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                Text(stringResource(R.string.game_word_label), style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = word == GameWords.Choice.SPORT,
                        onClick = { onWordChanged(GameWords.Choice.SPORT) },
                        label = { Text(GameWords.forSport(selectedSport)) },
                    )
                    FilterChip(
                        selected = word == GameWords.Choice.SKATIVE,
                        onClick = { onWordChanged(GameWords.Choice.SKATIVE) },
                        label = { Text(GameWords.SKATIVE) },
                    )
                    FilterChip(
                        selected = word == GameWords.Choice.CUSTOM,
                        onClick = { onWordChanged(GameWords.Choice.CUSTOM) },
                        label = { Text(stringResource(R.string.game_word_own)) },
                    )
                }
                if (word == GameWords.Choice.CUSTOM) {
                    OutlinedTextField(
                        value = customWord,
                        onValueChange = onCustomWordChanged,
                        singleLine = true,
                        isError = customRefused,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                        supportingText = {
                            Text(
                                stringResource(
                                    if (customRefused) R.string.game_word_refused else R.string.game_word_hint,
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.game_tries_label), style = MaterialTheme.typography.labelMedium)
                SingleChoiceSegmentedButtonRow {
                    (1..3).forEachIndexed { index, count ->
                        SegmentedButton(
                            selected = tries == count,
                            onClick = { onTriesChanged(count) },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = 3),
                        ) { Text(count.toString()) }
                    }
                }
                Spacer(Modifier.height(12.dp))
                SingleChoiceSegmentedButtonRow {
                    SegmentedButton(
                        selected = !liveOnly,
                        onClick = { onLiveOnlyChanged(false) },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    ) { Text(stringResource(R.string.game_mode_any)) }
                    SegmentedButton(
                        selected = liveOnly,
                        onClick = { onLiveOnlyChanged(true) },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    ) { Text(stringResource(R.string.game_mode_live)) }
                }
                if (onBothBagsChanged != null) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.game_pick_both_bags),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = bothBags, onCheckedChange = onBothBagsChanged)
                    }
                    if (bothBags) {
                        // §19a: the disclosure, said before anything is sent.
                        Text(
                            stringResource(R.string.game_pick_disclosure, friend.displayName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (hint != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (liveOnly) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.game_mode_live_caption),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSend, enabled = sendable) { Text(stringResource(R.string.game_challenge_send)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

