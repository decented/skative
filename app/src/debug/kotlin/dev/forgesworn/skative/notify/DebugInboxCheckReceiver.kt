package dev.forgesworn.skative.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug builds only: one inbox check now, as WorkManager would run it in the
 * background, for device testing (see the debug manifest for the command).
 */
class DebugInboxCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val container = SkativeContainer.get(context.applicationContext)
                container.inboxScheduler.checkNow(container.notificationPreferences.wifiOnly.first())
            } finally {
                pending.finish()
            }
        }
    }
}
