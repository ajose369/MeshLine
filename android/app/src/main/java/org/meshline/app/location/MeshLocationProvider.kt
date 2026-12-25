package org.meshline.app.location

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import org.meshline.app.permissions.MeshPermissions

/**
 * Supplies the device's real position for SOS broadcasts and resource pins.
 *
 * Uses the platform [LocationManager] rather than Play Services, because the
 * whole premise of this app is working where there is no network and possibly no
 * Google Play services either.
 *
 * Freshness is measured strictly on the monotonic [SystemClock.elapsedRealtimeNanos]
 * clock rather than wall-clock [Location.getTime], so NTP jumps, manual clock
 * changes, or future-dated cached fixes cannot make a stale location look fresh.
 *
 * There is no default or placeholder coordinate. An earlier version of the SOS
 * screen displayed a hardcoded San Francisco fix regardless of where the device
 * actually was, which would send rescuers to the wrong continent. When no fix is
 * available this returns null and the UI says so plainly.
 */
class MeshLocationProvider internal constructor(
    private val context: Context,
    private val clockNanos: () -> Long,
    private val revalidationIntervalMillis: Long
) {
    constructor(context: Context) : this(
        context = context,
        clockNanos = SystemClock::elapsedRealtimeNanos,
        revalidationIntervalMillis = REVALIDATION_INTERVAL_MILLIS
    )

    companion object {
        private const val TAG = "MeshLocation"

        /** A fix older than this is treated as unusable for an emergency. */
        const val MAX_FIX_AGE_MILLIS = 5 * 60 * 1000L

        /** Monotonic equivalent of [MAX_FIX_AGE_MILLIS] for elapsed-realtime checks. */
        const val MAX_FIX_AGE_NANOS = MAX_FIX_AGE_MILLIS * 1_000_000L

        /** How often retained UI fixes are rechecked even when no callbacks arrive. */
        const val REVALIDATION_INTERVAL_MILLIS = 2_000L

        /** Minimum interval between active position updates. */
        private const val UPDATE_INTERVAL_MILLIS = 5_000L

        /** Report every update regardless of how little the device moved. */
        private const val UPDATE_MIN_DISTANCE_M = 0f

        /**
         * Converts a platform [Location] to a [Fix] only when its monotonic
         * timestamp is present, not in the future, and within [maxAgeNanos] of
         * [nowElapsedNanos].
         */
        internal fun toFreshFix(
            location: Location,
            nowElapsedNanos: Long,
            maxAgeNanos: Long = MAX_FIX_AGE_NANOS
        ): Fix? {
            val fixElapsed = location.elapsedRealtimeNanos
            if (fixElapsed <= 0L || nowElapsedNanos <= 0L || maxAgeNanos < 0L) return null
            val ageNanos = nowElapsedNanos - fixElapsed
            if (ageNanos !in 0L..maxAgeNanos) return null
            return Fix(
                latitude = location.latitude,
                longitude = location.longitude,
                accuracyMeters = location.accuracy,
                elapsedRealtimeNanos = fixElapsed
            )
        }

        /**
         * Selects the most accurate fresh fix from [candidates], ignoring
         * fixes with missing, future-dated, or expired monotonic timestamps.
         */
        internal fun selectBestFreshFix(
            candidates: Iterable<Location>,
            nowElapsedNanos: Long,
            maxAgeNanos: Long = MAX_FIX_AGE_NANOS
        ): Fix? = candidates
            .mapNotNull { toFreshFix(it, nowElapsedNanos, maxAgeNanos) }
            .minByOrNull { it.accuracyMeters.takeIf { a -> a > 0f } ?: Float.MAX_VALUE }

        /**
         * Returns [fix] only if it is still fresh at [nowElapsedNanos], or null
         * once it expires or if its timestamp is invalid or future-dated.
         */
        internal fun revalidateFix(
            fix: Fix?,
            nowElapsedNanos: Long,
            maxAgeNanos: Long = MAX_FIX_AGE_NANOS
        ): Fix? = fix?.takeIf { it.isFreshAt(nowElapsedNanos, maxAgeNanos) }

        /** Formats a non-negative fix age for display in readiness readouts. */
        fun formatAge(ageMillis: Long): String {
            val seconds = ageMillis.coerceAtLeast(0L) / 1_000L
            return when {
                seconds < 5L -> "just now"
                seconds < 60L -> "${seconds}s ago"
                else -> "${seconds / 60L}m ago"
            }
        }
    }

    /**
     * A position fix retaining its monotonic acquisition time so callers can
     * recompute age and reject expiry immediately before use.
     */
    data class Fix(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float,
        val elapsedRealtimeNanos: Long
    ) {
        /**
         * Returns the fix's age in milliseconds at [nowElapsedNanos], or null
         * when the monotonic timestamp is missing or lies in the future.
         */
        fun ageMillisAt(nowElapsedNanos: Long): Long? {
            if (elapsedRealtimeNanos <= 0L || nowElapsedNanos <= 0L) return null
            val ageNanos = nowElapsedNanos - elapsedRealtimeNanos
            if (ageNanos < 0L) return null
            return ageNanos / 1_000_000L
        }

        /**
         * True only when this fix has a valid monotonic timestamp, is not in
         * the future relative to [nowElapsedNanos], and is at most [maxAgeNanos] old.
         */
        fun isFreshAt(
            nowElapsedNanos: Long,
            maxAgeNanos: Long = MAX_FIX_AGE_NANOS
        ): Boolean {
            if (elapsedRealtimeNanos <= 0L || nowElapsedNanos <= 0L || maxAgeNanos < 0L) {
                return false
            }
            val ageNanos = nowElapsedNanos - elapsedRealtimeNanos
            return ageNanos in 0L..maxAgeNanos
        }

        fun formatted(): String {
            val ns = if (latitude >= 0) "N" else "S"
            val ew = if (longitude >= 0) "E" else "W"
            return "%.4f° %s, %.4f° %s (±%.0fm)".format(
                kotlin.math.abs(latitude), ns,
                kotlin.math.abs(longitude), ew,
                accuracyMeters
            )
        }

        /** Formats coordinates together with the elapsed age at [nowElapsedNanos]. */
        fun formattedWithAge(nowElapsedNanos: Long): String {
            val ageMs = ageMillisAt(nowElapsedNanos) ?: return formatted()
            return "${formatted()} · ${formatAge(ageMs)}"
        }
    }

    /** Current monotonic elapsed-realtime timestamp in nanoseconds. */
    fun nowElapsedRealtimeNanos(): Long = clockNanos()

    /**
     * Revalidates a retained [fix] immediately before display or use so a fix
     * captured while GPS was available cannot silently outlive [MAX_FIX_AGE_NANOS].
     */
    fun revalidate(fix: Fix?, nowElapsedNanos: Long = clockNanos()): Fix? =
        revalidateFix(fix, nowElapsedNanos)

    /**
     * Returns the best recent fix, or null when location is unavailable,
     * permission is denied, or every provider's fix is missing a valid monotonic
     * timestamp, future-dated, or too stale to trust.
     */
    fun lastKnownFix(): Fix? {
        if (!MeshPermissions.canUseLocation(context)) return null

        val manager = context.getSystemService<LocationManager>() ?: return null

        val candidates = buildList {
            for (provider in safeProviders(manager)) {
                try {
                    manager.getLastKnownLocation(provider)?.let { add(it) }
                } catch (e: SecurityException) {
                    Log.w(TAG, "Location permission revoked while reading $provider.", e)
                    return null
                } catch (e: IllegalArgumentException) {
                    // Provider not present on this device; try the next one.
                }
            }
        }

        return selectBestFreshFix(candidates, clockNanos())
    }

    /**
     * Actively requests position updates for as long as the flow is collected.
     *
     * This exists because [lastKnownFix] alone is not enough. `getLastKnownLocation`
     * returns whatever some app happened to request earlier, and on a device where
     * nothing has asked recently it is simply null — which for an emergency app
     * means SOS broadcasts routinely go out with no coordinates attached. Asking
     * for a fix ourselves, while a screen that needs one is open, is the only way
     * to reliably have coordinates when the user hits send.
     *
     * Emits the last known fix immediately (if any), validates active callbacks
     * with the same monotonic freshness rules, and emits null once a retained fix
     * expires even if no further provider callbacks arrive.
     */
    fun positionUpdates(): Flow<Fix?> = callbackFlow {
        if (!MeshPermissions.canUseLocation(context)) {
            trySend(null)
            close()
            return@callbackFlow
        }
        val manager = context.getSystemService<LocationManager>()
        if (manager == null) {
            trySend(null)
            close()
            return@callbackFlow
        }

        val initial = lastKnownFix()
        val latest = AtomicReference<Fix?>(initial)
        trySend(initial)

        // Explicit implementation instead of a SAM lambda: on API 26-28
        // (minSdk 26), LocationListener has no default methods for provider
        // state callbacks and a lambda throws AbstractMethodError at runtime.
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val now = clockNanos()
                val candidate = toFreshFix(location, now)
                if (candidate != null) {
                    latest.set(candidate)
                    trySend(candidate)
                } else {
                    val current = latest.get()
                    if (current != null && !current.isFreshAt(now) && latest.compareAndSet(current, null)) {
                        trySend(null)
                    }
                }
            }

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) = Unit

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
        }

        val expiryJob = launch {
            while (true) {
                delay(revalidationIntervalMillis)
                val current = latest.get() ?: continue
                if (!current.isFreshAt(clockNanos()) && latest.compareAndSet(current, null)) {
                    trySend(null)
                }
            }
        }

        val registered = mutableListOf<String>()
        try {
            for (provider in safeProviders(manager)) {
                if (!manager.isProviderEnabled(provider)) continue
                manager.requestLocationUpdates(
                    provider,
                    UPDATE_INTERVAL_MILLIS,
                    UPDATE_MIN_DISTANCE_M,
                    listener,
                    Looper.getMainLooper()
                )
                registered += provider
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Location permission revoked while subscribing.", e)
        } catch (e: Exception) {
            Log.w(TAG, "Could not subscribe to position updates.", e)
        }

        if (registered.isEmpty()) {
            Log.i(TAG, "No enabled location provider; falling back to cached fixes only.")
        }

        awaitClose {
            expiryJob.cancel()
            try {
                manager.removeUpdates(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Could not remove location updates.", e)
            }
        }
    }

    /** True when the user has location switched off entirely. */
    fun isLocationEnabled(): Boolean {
        val manager = context.getSystemService<LocationManager>() ?: return false
        return try {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            false
        }
    }

    private fun safeProviders(manager: LocationManager): List<String> = try {
        // Ordered best-first; GPS is the only one that works with no network.
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { manager.allProviders.contains(it) }
    } catch (e: Exception) {
        emptyList()
    }
}
