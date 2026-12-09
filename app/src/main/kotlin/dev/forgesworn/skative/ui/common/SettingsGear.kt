package dev.forgesworn.skative.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R

/**
 * Settings, as the gear at the right end of every top-level screen's header
 * (navigation overhaul §5, decisions §55): the Bag's "Your bag" row, and the
 * Feed, Timeline, Spots and Friends top bars. One composable, so it is the
 * same icon with the same spoken name in the same place on each.
 */
@Composable
fun SettingsGear(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.settings_open))
    }
}
