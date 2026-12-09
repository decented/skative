package dev.forgesworn.skative

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.activity.enableEdgeToEdge
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.notify.InboxTarget
import dev.forgesworn.skative.ui.SkativeApp
import dev.forgesworn.skative.ui.theme.SkativeTheme

class MainActivity : ComponentActivity() {
    private lateinit var opened: dev.forgesworn.skative.data.AppContainer

    override fun onCreate(savedInstanceState: Bundle?) {
        opened = SkativeContainer.get(this)
        super.onCreate(savedInstanceState?.takeIf { it.getString("riderStorage") == opened.storage.directory })
        // Both bars asked for explicitly, and both dark. enableEdgeToEdge()
        // with no arguments follows the *system's* day/night setting, so on a
        // phone in light mode it draws dark icons -- over a theme that is
        // always dark (ui/theme/Theme.kt), which is a black clock on a black
        // status bar.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val versionName = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"

        // Only on a fresh start: a recreation (rotation) hands back the same
        // intent, and the tap that carried these has already been acted on.
        // A signer link re-taken there put it back in the paste field after
        // the rider had cleared it or connected.
        if (savedInstanceState == null) {
            takeSignerLink(intent)
            takeInboxTarget(intent)
        }

        setContent {
            if (SkativeContainer.accounts.collectAsState().value === opened) {
                SkativeTheme { SkativeApp(preferences = opened.onboardingPreferences, versionName = versionName) }
            } else {
                LaunchedEffect(Unit) {
                    startActivity(Intent(this@MainActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    finish()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("riderStorage", opened.storage.directory)
    }

    /**
     * Coming to the front is a reason to try My Signet again: the rider may
     * have just been in it, and a pairing that failed while the app was in
     * the background has had no other prompt.
     */
    override fun onStart() {
        super.onStart()
        val container = SkativeContainer.get(this)
        // A live session's sockets were likely destroyed in the background
        // (Android 17); retry them now instead of at the end of their backoff.
        container.signetPairing.wake()
        container.signetReconnect.nudge()
        // After an ACTION_VIEW install hand-off: still here means it did not land.
        container.updates.appStarted()
    }

    override fun onStop() {
        super.onStop()
        SkativeContainer.get(this).updates.appStopped()
    }

    /**
     * A `bunker://` or `nostrconnect://` link tapped in another app, while
     * this one is already running (the activity is singleTop).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeSignerLink(intent)
        takeInboxTarget(intent)
    }

    /**
     * A tapped inbox notification (§25d): where it should land the rider.
     *
     * Handed to the nav graph through [SkativeContainer.loginNavigation], which
     * consumes it once, when the app is visible and the same rider is still
     * logged in. The extra is removed here as well, so nothing re-reads it.
     * Logged out, there is nowhere private to go: the request is dropped.
     */
    private fun takeInboxTarget(intent: Intent?) {
        // Relaunched from Recents, the original intent comes back with its
        // extra: that tap was acted on long ago.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val value = intent.getStringExtra(InboxTarget.EXTRA) ?: return
        val owner = intent.getStringExtra(InboxTarget.OWNER_EXTRA)
        intent.removeExtra(InboxTarget.EXTRA)
        intent.removeExtra(InboxTarget.OWNER_EXTRA)
        // A clip names somebody else's claim: no owner, no tap (review P2-3).
        val target = InboxTarget.admit(value, owner) ?: return
        val destination = target.destination()
        runCatching { SkativeContainer.get(this).loginNavigation.request(destination.route, destination.tab, owner) }
    }

    /**
     * Hands a signer link to the Identity screen (NIP-46).
     *
     * Parked in the container rather than acted on: the Identity view model
     * takes it once and drops it into the paste field, and the rider still has
     * to press Connect. A link that arrived from outside the app must not be
     * able to re-point this phone's signer by itself.
     */
    private fun takeSignerLink(intent: Intent?) {
        // Relaunched from Recents, the original link comes back with it.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = intent.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return
        if (uri.scheme !in SIGNER_SCHEMES) return
        SkativeContainer.get(this).pendingSignerUri.value = uri.toString()
    }

    private companion object {
        val SIGNER_SCHEMES = setOf("bunker", "nostrconnect")
    }
}
