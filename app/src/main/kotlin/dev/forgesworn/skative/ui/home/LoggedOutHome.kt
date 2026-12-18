package dev.forgesworn.skative.ui.home

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.spots.SpotsScreen

/**
 * The Bag tab's own start destination while logged out (login-gate plan,
 * part C.3): the read-only directory, with the promise and the login button
 * over the top of it.
 *
 * Keyed on [dev.forgesworn.skative.identity.SignerProvider.activePubkey]
 * rather than on onboarding, so it comes back every time the rider logs out
 * -- the caller (`SkativeApp`) only renders this when logged out, and swaps
 * back to [HomeScreen] the moment a login lands.
 *
 * Underneath is the very same [SpotsScreen] the Spots tab shows: one
 * directory, not two copies of it to keep in sync. Its own writes (add a
 * spot, add an event) go through [onAddSpot]/[onAddEvent], gated by the
 * caller exactly like the Spots tab gates them.
 */
@Composable
fun LoggedOutHome(
    onOpenSpot: (String) -> Unit,
    onAddSpot: () -> Unit,
    onOpenEvent: (String) -> Unit,
    onAddEvent: () -> Unit,
    /** The Spots header's gear: Settings stays reachable logged out (§5). */
    onOpenSettings: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }

    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Browse spots and events here. Log in to film and save clips to your Bag.",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
            )
            Button(
                onClick = { container.loginGate.runGated("navigation", dev.forgesworn.skative.ui.nav.SkativeDestinations.BAG to true) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Log in with My Signet")
            }
        }
        HorizontalDivider()
        Box(Modifier.weight(1f)) {
            SpotsScreen(
                onOpenSpot = onOpenSpot,
                onAddSpot = onAddSpot,
                onOpenEvent = onOpenEvent,
                onAddEvent = onAddEvent,
                onOpenSettings = onOpenSettings,
            )
        }
    }
}
