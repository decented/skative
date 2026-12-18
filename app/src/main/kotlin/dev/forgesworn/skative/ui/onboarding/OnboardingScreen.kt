package dev.forgesworn.skative.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.BrandHeader
import dev.forgesworn.skative.ui.common.SportWheel

/** First run: pick one or more sports. Persisted by the caller once "Let's go" is tapped. */
@Composable
fun OnboardingScreen(onFinished: (Set<Sport>) -> Unit) {
    // rememberSaveable, not remember (small opportunities, review round 6):
    // a rotation is covered by the manifest's configChanges, but a dark-mode,
    // font-size or locale change is not, and any of those recreates the
    // activity mid-onboarding and emptied the picks the rider had just made.
    var selected by rememberSaveable { mutableStateOf(setOf<Sport>()) }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            BrandHeader(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 32.dp),
            )
            Text(
                text = "What do you ride?",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Pick as many as you like. You can change this later in Settings.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
            )

            Column(Modifier.padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Sport.entries.forEach { sport ->
                    SportToggleCard(
                        sport = sport,
                        selected = sport in selected,
                        onToggle = {
                            selected = if (sport in selected) selected - sport else selected + sport
                        },
                    )
                }
            }

            Button(
                onClick = { onFinished(selected) },
                enabled = selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Let's go")
            }
        }
    }
}

@Composable
private fun SportToggleCard(sport: Sport, selected: Boolean, onToggle: () -> Unit) {
    val background = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val content = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(background)
            .toggleable(value = selected, role = Role.Checkbox) { onToggle() }
            .padding(20.dp),
    ) {
        Column(modifier = Modifier.align(Alignment.CenterStart).padding(end = 32.dp)) {
            SportWheel(sport, modifier = Modifier.size(44.dp).padding(bottom = 4.dp), tint = content)
            Text(
                text = sport.displayName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = content,
            )
        }
        Icon(
            imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
            contentDescription = null,
            tint = content,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}
