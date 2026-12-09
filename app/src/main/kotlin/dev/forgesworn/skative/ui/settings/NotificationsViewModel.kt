package dev.forgesworn.skative.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.notify.NotificationPreferences
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What Settings' "Notifications" section shows (§25d). */
data class NotificationsUiState(
    val enabled: Boolean = false,
    val intervalHours: Int = NotificationPreferences.DEFAULT_INTERVAL_HOURS,
    val wifiOnly: Boolean = false,
)

/**
 * Drives the "Notifications" section: switching the periodic inbox check on
 * and off, how often, and Wi-Fi only. The permission is the screen's to ask
 * for (it needs an activity result); this is only told once it is held.
 */
class NotificationsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val preferences = container.notificationPreferences
    private val scheduler = container.inboxScheduler

    val state: StateFlow<NotificationsUiState> = combine(
        preferences.enabled,
        preferences.intervalHours,
        preferences.wifiOnly,
        ::NotificationsUiState,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NotificationsUiState())

    /**
     * Switched on, with the permission in hand.
     *
     * The ledger is cleared so the first check seeds it and notifies nothing:
     * turning this on must not fire for everything already sitting there.
     */
    fun enable() {
        viewModelScope.launch {
            container.inboxLedger.clearAll()
            preferences.setEnabled(true)
            reschedule()
        }
    }

    fun disable() {
        viewModelScope.launch {
            preferences.setEnabled(false)
            scheduler.cancel()
        }
    }

    fun setIntervalHours(hours: Int) {
        viewModelScope.launch {
            preferences.setIntervalHours(hours)
            if (preferences.enabled.first()) reschedule()
        }
    }

    fun setWifiOnly(value: Boolean) {
        viewModelScope.launch {
            preferences.setWifiOnly(value)
            if (preferences.enabled.first()) reschedule()
        }
    }

    private suspend fun reschedule() {
        scheduler.schedule(preferences.intervalHours.first(), preferences.wifiOnly.first())
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = NotificationsViewModel(application) as T
            }
    }
}
