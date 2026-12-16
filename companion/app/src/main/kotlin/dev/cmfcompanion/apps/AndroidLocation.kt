package dev.cmfcompanion.apps

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import dev.cmfcompanion.runtime.AppLocation
import dev.cmfcompanion.runtime.GeoFix
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * `watch.location()` from android.location (no Play Services). Prefers a recent last-known fix;
 * otherwise asks one provider for a fresh fix (network first: fast and good enough for weather).
 * Apps run inside the foreground service, often with the screen off, so this needs the
 * background location permission ("Permitir todo el tiempo"); without it the answer is null.
 */
class AndroidLocation(context: Context) : AppLocation {
    private val ctx = context.applicationContext
    private val lm = ctx.getSystemService(LocationManager::class.java)

    override suspend fun current(maxAgeMs: Long): GeoFix? {
        if (!permitted(ctx)) return null
        val now = System.currentTimeMillis()
        val last = lastKnown()
        if (last != null && now - last.time <= maxAgeMs) return fix(last)
        val fresh = withTimeoutOrNull(FRESH_TIMEOUT_MS) { fresh() }
        // A stale fix is still better than none: its time tells the app how old it is.
        return (fresh ?: last)?.let(::fix)
    }

    private fun fix(l: Location) = GeoFix(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy.toDouble() else null, l.time)

    private fun providers(): List<String> {
        val all = buildList {
            add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }
        return all.filter { p -> runCatching { lm.isProviderEnabled(p) }.getOrDefault(false) }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(): Location? =
        (providers() + LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }

    @SuppressLint("MissingPermission")
    private suspend fun fresh(): Location? {
        val provider = providers().firstOrNull() ?: return null
        return suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= 30) {
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                lm.getCurrentLocation(provider, cancel, ctx.mainExecutor) { l -> if (cont.isActive) cont.resume(l) }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(l: Location) { if (cont.isActive) cont.resume(l) }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) = Unit
                    override fun onProviderEnabled(p: String) = Unit
                    override fun onProviderDisabled(p: String) = Unit
                }
                cont.invokeOnCancellation { lm.removeUpdates(listener) }
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }
        }
    }

    companion object {
        private const val FRESH_TIMEOUT_MS = 30_000L

        fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

        /** Foreground location (coarse is enough). */
        fun foreground(ctx: Context) =
            granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) || granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)

        /** Location while the app is closed (the service runs the apps). */
        fun background(ctx: Context) =
            Build.VERSION.SDK_INT < 29 || granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

        fun permitted(ctx: Context) = foreground(ctx)
    }
}
