package dev.forgesworn.skative.notify

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether any of Skative's activities is started, which is "the app is in
 * front" for the inbox check (§25d).
 *
 * Counted by hand rather than through `ProcessLifecycleOwner`, which would be
 * a dependency for one boolean. A process a background job started has no
 * activity, so it reads as not in front.
 */
class ForegroundTracker : Application.ActivityLifecycleCallbacks {
    private val started = AtomicInteger(0)

    val isForeground: Boolean get() = started.get() > 0

    /** Called when the last started activity stops: the app has just been left. */
    @Volatile var onLeftForeground: (() -> Unit)? = null

    override fun onActivityStarted(activity: Activity) {
        started.incrementAndGet()
    }

    override fun onActivityStopped(activity: Activity) {
        if (started.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) onLeftForeground?.invoke()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
