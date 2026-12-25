package org.meshline.app.location

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLocationManager

@RunWith(RobolectricTestRunner::class)
class MeshLocationProviderTest {

    private lateinit var context: Application
    private lateinit var locationManager: LocationManager
    private lateinit var shadowLocationManager: ShadowLocationManager

    private val baseElapsedNanos = 1_000_000_000_000L // 1000s since boot

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        shadowLocationManager = shadowOf(locationManager)
        shadowLocationManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowLocationManager.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
    }

    private fun makeLocation(
        provider: String = LocationManager.GPS_PROVIDER,
        lat: Double = 12.9716,
        lon: Double = 77.5946,
        accuracy: Float = 15f,
        elapsedNanos: Long = baseElapsedNanos,
        wallTimeMillis: Long = System.currentTimeMillis()
    ): Location = Location(provider).apply {
        latitude = lat
        longitude = lon
        this.accuracy = accuracy
        elapsedRealtimeNanos = elapsedNanos
        time = wallTimeMillis
    }

    @Test
    fun `toFreshFix accepts exact age boundary and ignores wall clock jumps`() {
        val now = baseElapsedNanos + MeshLocationProvider.MAX_FIX_AGE_NANOS
        val location = makeLocation(
            elapsedNanos = baseElapsedNanos,
            // Wall clock set far in the past should not reject a fresh monotonic fix.
            wallTimeMillis = 1_000L
        )

        val fix = MeshLocationProvider.toFreshFix(location, now)

        assertNotNull(fix)
        assertEquals(baseElapsedNanos, fix?.elapsedRealtimeNanos)
        assertEquals(MeshLocationProvider.MAX_FIX_AGE_MILLIS, fix?.ageMillisAt(now))
    }

    @Test
    fun `toFreshFix rejects expired fix even when wall clock looks fresh`() {
        val now = baseElapsedNanos + MeshLocationProvider.MAX_FIX_AGE_NANOS + 1L
        val location = makeLocation(
            elapsedNanos = baseElapsedNanos,
            // Wall clock claims "right now", monotonic clock proves it is stale.
            wallTimeMillis = Long.MAX_VALUE
        )

        assertNull(MeshLocationProvider.toFreshFix(location, now))
    }

    @Test
    fun `toFreshFix rejects future-dated cached fix`() {
        val future = makeLocation(elapsedNanos = baseElapsedNanos + 1L)
        assertNull(MeshLocationProvider.toFreshFix(future, baseElapsedNanos))

        val farFuture = makeLocation(elapsedNanos = baseElapsedNanos + 60_000_000_000L)
        assertNull(MeshLocationProvider.toFreshFix(farFuture, baseElapsedNanos))
    }

    @Test
    fun `toFreshFix rejects fix with missing monotonic timestamp`() {
        val missing = makeLocation(elapsedNanos = 0L)
        assertNull(MeshLocationProvider.toFreshFix(missing, baseElapsedNanos))
    }

    @Test
    fun `selectBestFreshFix picks most accurate fresh fix and skips future or stale candidates`() {
        val now = baseElapsedNanos + 30_000_000_000L
        val futureAccurate = makeLocation(
            provider = LocationManager.GPS_PROVIDER,
            lat = 1.0,
            accuracy = 2f,
            elapsedNanos = now + 5_000_000_000L
        )
        val staleAccurate = makeLocation(
            provider = LocationManager.GPS_PROVIDER,
            lat = 2.0,
            accuracy = 3f,
            elapsedNanos = now - MeshLocationProvider.MAX_FIX_AGE_NANOS - 1_000L
        )
        val freshCoarse = makeLocation(
            provider = LocationManager.NETWORK_PROVIDER,
            lat = 3.0,
            accuracy = 80f,
            elapsedNanos = now - 10_000_000_000L
        )
        val freshBetter = makeLocation(
            provider = LocationManager.GPS_PROVIDER,
            lat = 4.0,
            accuracy = 20f,
            elapsedNanos = now - 20_000_000_000L
        )

        val selected = MeshLocationProvider.selectBestFreshFix(
            listOf(futureAccurate, staleAccurate, freshCoarse, freshBetter),
            now
        )

        assertNotNull(selected)
        assertEquals(4.0, selected!!.latitude, 0.0)
    }

    @Test
    fun `lastKnownFix rejects future-dated cached fix and uses injected monotonic clock`() {
        var now = baseElapsedNanos + 10_000_000_000L
        val provider = MeshLocationProvider(context, { now }, 25L)

        shadowLocationManager.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            makeLocation(elapsedNanos = now + 10_000_000_000L)
        )
        assertNull("Future-dated cached fix must be rejected", provider.lastKnownFix())

        shadowLocationManager.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            makeLocation(lat = 13.0, elapsedNanos = now - 5_000_000_000L)
        )
        val fix = provider.lastKnownFix()
        assertNotNull(fix)
        assertEquals(13.0, fix!!.latitude, 0.0)

        // Advance past MAX_FIX_AGE_NANOS without changing wall time; cached fix expires.
        now += MeshLocationProvider.MAX_FIX_AGE_NANOS
        assertNull(provider.lastKnownFix())
    }

    @Test
    fun `retained fix ages and revalidate rejects it right before sending`() {
        var now = baseElapsedNanos
        val provider = MeshLocationProvider(context, { now }, 25L)
        val fix = MeshLocationProvider.Fix(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyMeters = 18f,
            elapsedRealtimeNanos = baseElapsedNanos
        )

        assertTrue(fix.isFreshAt(now))
        assertEquals(0L, fix.ageMillisAt(now))
        assertNotNull(provider.revalidate(fix))

        // Still fresh 4 minutes later, and age reflects elapsed time.
        now = baseElapsedNanos + 4 * 60 * 1_000_000_000L
        assertEquals(240_000L, fix.ageMillisAt(now))
        assertNotNull(provider.revalidate(fix))
        assertTrue(fix.formattedWithAge(now).endsWith("4m ago"))

        // Querying before acquisition time returns invalid age / not fresh.
        assertNull(fix.ageMillisAt(baseElapsedNanos - 1L))
        assertFalse(fix.isFreshAt(baseElapsedNanos - 1L))

        // Simulate losing GPS and staying on screen for 30 minutes before tapping Send.
        now = baseElapsedNanos + 30 * 60 * 1_000_000_000L
        assertFalse(fix.isFreshAt(now))
        assertNull("Revalidation right before sending must reject expired fix", provider.revalidate(fix))
    }

    @Test
    fun `positionUpdates filters stale and future callbacks and expires retained fix`() = runBlocking {
        var now = baseElapsedNanos + 20_000_000_000L
        val baseWall = 1_700_000_000_000L
        val initial = makeLocation(
            lat = 10.0,
            elapsedNanos = now - 5_000_000_000L,
            wallTimeMillis = baseWall
        )
        shadowLocationManager.setLastKnownLocation(LocationManager.GPS_PROVIDER, initial)

        val provider = MeshLocationProvider(context, { now }, 25L)
        val emissions = mutableListOf<MeshLocationProvider.Fix?>()

        withTimeout(3_000L) {
            val collector = launch {
                provider.positionUpdates().take(3).toList(emissions)
            }
            // Wait until initial fix is emitted and listeners are registered.
            while (emissions.isEmpty() || shadowLocationManager.locationUpdateListeners.isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10L)
            }
            assertEquals(10.0, emissions.first()!!.latitude, 0.0)

            // Simulate stale FIRST so Robolectric's minTime throttle does not drop
            // it behind the future-dated fix; future is ~305s later so both reach
            // onLocationChanged and must be ignored without replacing the fresh fix.
            shadowLocationManager.simulateLocation(
                makeLocation(
                    lat = 88.0,
                    elapsedNanos = now - MeshLocationProvider.MAX_FIX_AGE_NANOS - 1L,
                    wallTimeMillis = baseWall + 10_000L
                )
            )
            shadowLocationManager.simulateLocation(
                makeLocation(
                    lat = 99.0,
                    elapsedNanos = now + 5_000_000_000L,
                    wallTimeMillis = baseWall + 20_000L
                )
            )
            shadowOf(Looper.getMainLooper()).idle()
            kotlinx.coroutines.delay(40L)
            assertEquals(1, emissions.size)

            // Advance past the simulated future timestamp and minTime interval so the
            // platform/shadow delivers the fresh callback to our listener.
            now += 20_000_000_000L
            val fresh = makeLocation(
                lat = 11.0,
                elapsedNanos = now,
                wallTimeMillis = baseWall + 30_000L
            )
            shadowLocationManager.simulateLocation(fresh)
            while (emissions.size < 2) {
                shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10L)
            }
            assertEquals(11.0, emissions[1]!!.latitude, 0.0)

            // Advance monotonic clock past expiry with zero callbacks; flow must emit null.
            now += MeshLocationProvider.MAX_FIX_AGE_NANOS + 1_000_000_000L
            collector.join()
        }

        assertEquals(3, emissions.size)
        assertNull("Expired retained fix must clear even without callbacks", emissions[2])
    }

    @Test
    fun `formatAge formats seconds and minutes plainly`() {
        assertEquals("just now", MeshLocationProvider.formatAge(0L))
        assertEquals("just now", MeshLocationProvider.formatAge(4_999L))
        assertEquals("5s ago", MeshLocationProvider.formatAge(5_000L))
        assertEquals("59s ago", MeshLocationProvider.formatAge(59_999L))
        assertEquals("1m ago", MeshLocationProvider.formatAge(60_000L))
        assertEquals("30m ago", MeshLocationProvider.formatAge(30 * 60_000L))
    }
}
