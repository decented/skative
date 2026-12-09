package dev.forgesworn.skative.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.theme.Bone
import dev.forgesworn.skative.ui.theme.BoneMuted

/**
 * Mark over wordmark, brand line and descriptive line (guidelines §5, §40):
 * the one place in the app that spells out what Skative is, for the two
 * screens that show the app's name as a title -- the welcome screen
 * ([dev.forgesworn.skative.ui.onboarding.OnboardingScreen]) and About
 * (Settings). Not used anywhere else the app name isn't already a title, and
 * never on exported media (§10 -- that stays a separate, opt-in overlay).
 *
 * `ic_skative_mark` and `ic_skative_wordmark` are traced from the v2 SVG
 * masters with an opaque black fill so they tint like any other icon; `tint`
 * here is always [Bone], the only reading that works on this app's ink
 * background (§40: "black on light or white on dark").
 */
@Composable
fun BrandHeader(
    modifier: Modifier = Modifier,
    markSize: Dp = 48.dp,
    wordmarkWidth: Dp = 128.dp,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_skative_mark),
            contentDescription = null,
            tint = Bone,
            modifier = Modifier.height(markSize),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Icon(
            painter = painterResource(R.drawable.ic_skative_wordmark),
            contentDescription = stringResource(R.string.app_name),
            tint = Bone,
            // Wordmark viewport is 912x95: fix the width, derive the height so it never distorts.
            modifier = Modifier
                .width(wordmarkWidth)
                .height(wordmarkWidth * (95f / 912f)),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.brand_line),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = Bone,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.brand_descriptive),
            style = MaterialTheme.typography.bodyMedium,
            color = BoneMuted,
            textAlign = TextAlign.Center,
        )
    }
}
