package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport

/** Solid urethane, five broad spokes, and a bicycle's many fine spokes. */
@Composable
fun SportWheel(sport: Sport, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    Icon(
        painter = painterResource(
            when (sport) {
                Sport.SKATE -> R.drawable.ic_wheel_skate
                Sport.SCOOTER -> R.drawable.ic_wheel_scooter
                Sport.BMX -> R.drawable.ic_wheel_bmx
            },
        ),
        contentDescription = null, // The adjacent sport label names this decorative icon.
        tint = tint,
        modifier = modifier.size(24.dp),
    )
}

@Composable
fun SportLabel(sport: Sport) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SportWheel(sport, modifier = Modifier.size(18.dp))
        Text(sport.displayName)
    }
}
