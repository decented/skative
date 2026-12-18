package dev.forgesworn.skative.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class VisibilityTier(val emoji: String, val name: String, val description: String)

private val TIERS = listOf(
    VisibilityTier(
        emoji = "🔒",
        name = "Private",
        description = "New clips start here. Only you see them in your Bag.",
    ),
    VisibilityTier(
        emoji = "🤝",
        name = "Friends",
        description = "Encrypted before it's uploaded. Only friends you've added by QR can decrypt it.",
    ),
    VisibilityTier(
        emoji = "🌍",
        name = "Public",
        description = "Anyone can see a public clip and save a copy.",
    ),
)

/**
 * The one-screen visibility explainer shown once, right after the rider picks
 * their sports in onboarding (decisions-v0.2 §4, spec §32).
 *
 * Kept deliberately short: this is not the place to teach Nostr, only to make
 * sure "Public means world-readable" is said once, clearly, before the rider
 * ever taps a visibility picker.
 */
@Composable
fun VisibilityExplainerScreen(onDone: () -> Unit) {
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "Who can see your clips?",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Choose who can see each clip. Your My Signet settings may limit the options.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
            )

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TIERS.forEach { tier -> VisibilityTierCard(tier) }
            }

            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
            ) {
                Text("Got it")
            }
        }
    }
}

@Composable
private fun VisibilityTierCard(tier: VisibilityTier) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(16.dp)) {
            Text(text = tier.emoji, style = MaterialTheme.typography.headlineSmall)
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(text = tier.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(text = tier.description, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
