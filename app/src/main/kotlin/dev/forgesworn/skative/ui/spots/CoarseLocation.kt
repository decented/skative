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
 * Where the rider is, coarsely, for as long as one screen needs it
 * (decisions-v0.2 §12).
 *
 * Three deliberate limits:
 *
 * - the permission is `ACCESS_COARSE_LOCATION` and is asked for only when the
 *   rider taps "Use my location". A directory that demands location before it
 *   will show anything is a directory nobody opens;
 * - the answer is turned into a geohash immediately and the [android.location.Location]
 *   is dropped. Nothing here writes to the database, and no claim ever gains a
 *   coordinate from it (§4). The answer is at spot precision for sorting;
 *   a caller that keeps or publishes anything derived from it cuts it with
 *   [dev.forgesworn.skative.data.DeviceCell.storable] first;
 * - it is only ever used to *sort*. Every spot is reachable by typing.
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
