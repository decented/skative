package dev.forgesworn.skative.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.forgesworn.skative.ui.common.LocalRetainedContentVisible
import dev.forgesworn.skative.ui.common.RetainedContent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RetainedContentTest {
    /**
     * The host activity comes from ui-test-manifest, which only the debug
     * manifest merges (it must not ship in the release APK). Registering it
     * here, before the compose rule launches it, lets this run in every
     * variant's unit tests, release included.
     */
    @get:Rule(order = 0) val hostActivity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager)
                .addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))
        }
    }

    @get:Rule(order = 1) val compose = createComposeRule()

    @Test
    fun `hidden directory preserves its state without accessible controls or modal windows`() {
        val visible = mutableStateOf(true)
        var taps = 0
        compose.setContent {
            Box {
                RetainedContent(visible.value) {
                    var showingDialog by remember { mutableStateOf(false) }
                    Button(onClick = { taps++; showingDialog = true }) { Text("Flag spot") }
                    if (LocalRetainedContentVisible.current && showingDialog) {
                        AlertDialog(
                            onDismissRequest = { showingDialog = false },
                            title = { Text("Flag reason") },
                            confirmButton = { Button(onClick = { showingDialog = false }) { Text("Done") } },
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Flag spot").performClick()
        compose.onNodeWithText("Flag reason").assertIsDisplayed()
        compose.runOnIdle { visible.value = false }
        compose.onNodeWithText("Flag spot").assertDoesNotExist()
        compose.onNodeWithText("Flag reason").assertDoesNotExist()
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithText("Flag reason").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Flag spot").assertIsDisplayed()
        assertEquals(1, taps)
    }
}
