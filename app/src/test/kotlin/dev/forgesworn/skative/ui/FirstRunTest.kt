package dev.forgesworn.skative.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.identity.PairingState
import dev.forgesworn.skative.ui.identity.LoginGateSheet
import dev.forgesworn.skative.ui.onboarding.OnboardingScreen
import dev.forgesworn.skative.ui.onboarding.SkateHandleScreen
import dev.forgesworn.skative.ui.onboarding.VisibilityExplainerScreen
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FirstRunTest {
    // As in RetainedContentTest, the release manifest has no Compose test activity.
    @get:Rule(order = 0) val hostActivity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager)
                .addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))
        }
    }

    @get:Rule(order = 1) val compose = createComposeRule()

    @Test fun `each setup step is reachable in a short window with large text`() {
        val step = mutableStateOf(0)
        var sports = emptySet<Sport>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                Box(Modifier.size(320.dp, 280.dp)) {
                    when (step.value) {
                        0 -> OnboardingScreen { sports = it; step.value = 1 }
                        1 -> SkateHandleScreen(initialHandle = "Jo") { step.value = 2 }
                        else -> VisibilityExplainerScreen { step.value = 3 }
                    }
                }
            }
        }
        val sport = compose.onNodeWithText(Sport.BMX.displayName)
        sport.performScrollTo().assertIsDisplayed().performClick()
        sport.assertIsOn()
        for (label in listOf("Let's go", "Continue", "Got it")) {
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        }
        compose.runOnIdle {
            assertEquals(setOf(Sport.BMX), sports)
            assertEquals(3, step.value)
        }
    }

    @Test fun `pairing by QR stays on screen and can be cancelled without opening another app`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pairing = mutableStateOf<PairingState>(PairingState.Idle)
        compose.setContent {
            LoginGateSheet(
                pairing = pairing.value,
                onSignIn = { error("Unexpected same-phone sign-in") },
                onPairWithQr = { pairing.value = PairingState.Waiting(uri = "nostrconnect://test") },
                claimSignInLaunch = { error("Unexpected sign-in launch") },
                onCancel = { pairing.value = PairingState.Idle },
                onDismiss = {},
            )
        }
        val before = shadowOf(app).peekNextStartedActivity()
        // The sheet is a separate Android window. Drive its accessibility
        // actions directly instead of relying on Robolectric's dialog coordinates.
        compose.onNodeWithText("Pair with a QR code instead").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Scan this code with My Signet on your other device.").assertExists()
        compose.onNodeWithContentDescription("My Signet pairing QR code").assertExists()
        assertSame(before, shadowOf(app).peekNextStartedActivity())
        compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithContentDescription("My Signet pairing QR code").assertDoesNotExist()
        compose.onNodeWithText("Pair with a QR code instead").assertExists()
    }
}
