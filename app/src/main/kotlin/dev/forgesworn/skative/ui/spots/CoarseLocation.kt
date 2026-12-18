package dev.forgesworn.skative.ui.spots

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.forgesworn.skative.core.Geohash
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Optional approximate location for nearby spots and events. The directory can
 * request it once on first open when no area is known, or on a rider's tap.
 * A refusal leaves search and town selection available.
 *
 * Convert the fix to a geohash immediately. [dev.forgesworn.skative.data.DirectoryArea]
 * keeps the finer hash in memory for sorting and stores a truncated cell for
 * regional lookups. Editors use [dev.forgesworn.skative.data.DeviceCell.storable]
 * to limit the precision of a device-derived location.
 */
object CoarseLocation {

    const val PERMISSION: String = Manifest.permission.ACCESS_COARSE_LOCATION

    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * A geohash at spot precision, or null when there is no permission, no
     * provider or no fix.
     *
     * Last-known first because it is instant and a rider standing in a car
     * park is not moving fast enough for it to matter; a live single fix only
     * when nothing is cached.
     */
    suspend fun geohash(context: Context): String? {
        if (!granted(context)) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        lastKnown(manager)?.let { return it }
        return currentFix(manager, context)
    }

    private fun lastKnown(manager: LocationManager): String? = try {
        manager.getProviders(true)
            .mapNotNull { provider -> manager.getLastKnownLocation(provider) }
            .maxByOrNull { it.time }
            ?.let { Geohash.encode(it.latitude, it.longitude, Geohash.SPOT_PRECISION) }
    } catch (_: SecurityException) {
        null
    }

    private suspend fun currentFix(manager: LocationManager, context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val provider = when {
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return null
        }
        return try {
            suspendCancellableCoroutine { continuation ->
                val signal = android.os.CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                manager.getCurrentLocation(
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(context),
                ) { location ->
                    continuation.resume(
                        location?.let { Geohash.encode(it.latitude, it.longitude, Geohash.SPOT_PRECISION) },
                    )
                }
            }
        } catch (_: SecurityException) {
            null
        }
    }
}
