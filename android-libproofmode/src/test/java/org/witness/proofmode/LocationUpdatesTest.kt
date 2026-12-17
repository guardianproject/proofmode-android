package org.witness.proofmode

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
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
import org.robolectric.annotation.Config
import org.witness.proofmode.util.GPSTracker
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocationUpdatesTest {

    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private val camera = Any()
    private val import = Any()

    @Before
    fun setUp() {
        resetTracker()
        app = ApplicationProvider.getApplicationContext()
        manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
    }

    @After
    fun tearDown() = resetTracker()

    // The tracker is process-wide; each test needs one bound to its own Application.
    private fun resetTracker() {
        ProofMode::class.java.getDeclaredField("mLocationTracker").apply {
            isAccessible = true
            set(null, null)
        }
    }

    private fun setLocationSharing(on: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(ProofMode.PREF_OPTION_LOCATION, on)
            .commit()
    }

    private fun gpsListeners() =
        shadowOf(manager).getLocationUpdateListeners(LocationManager.GPS_PROVIDER).size

    private fun networkListeners() =
        shadowOf(manager).getLocationUpdateListeners(LocationManager.NETWORK_PROVIDER).size

    @Test
    fun readingLocationDoesNotSubscribe() {
        ProofMode.getLatestLocation(app)
        assertEquals(0, gpsListeners())
        assertEquals(0, networkListeners())
    }

    @Test
    fun repeatedStartsShareOneSubscriptionAndOneStopEndsIt() {
        repeat(3) { ProofMode.startLocationUpdates(app, camera) }
        assertEquals(1, gpsListeners())
        assertEquals(1, networkListeners())

        ProofMode.stopLocationUpdates(camera)
        assertEquals(0, gpsListeners())
        assertEquals(0, networkListeners())
    }

    // GPS also serves the on-device timestamp authority, not just the proof's location.
    @Test
    fun updatesRunEvenWhenLocationSharingIsOff() {
        setLocationSharing(false)
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(1, gpsListeners())
    }

    @Test
    fun updatesRunUntilLastOwnerStops() {
        ProofMode.startLocationUpdates(app, camera)
        ProofMode.startLocationUpdates(app, import)

        ProofMode.stopLocationUpdates(camera)
        ProofMode.stopLocationUpdates(camera)
        assertEquals(1, gpsListeners())

        ProofMode.stopLocationUpdates(import)
        assertEquals(0, gpsListeners())
    }

    @Test
    fun canStartFromWorkerThreadWithoutLooper() {
        var error: Throwable? = null
        thread {
            error = runCatching { ProofMode.startLocationUpdates(app, import) }.exceptionOrNull()
        }.join()
        assertNull(error)
        assertEquals(1, gpsListeners())
    }

    @Test
    fun restartPicksUpNewlyGrantedPermission() {
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(0, gpsListeners())
        assertFalse(ProofMode.isAwaitingLocationFix(app, 60_000))

        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(1, gpsListeners())
    }

    private fun status() = LocationFixStatus.current(app, 60_000)

    private fun setProviders(on: Boolean) {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, on)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, on)
    }

    private fun deliverFix(ageMs: Long) {
        val tracker = ProofMode::class.java.getDeclaredField("mLocationTracker")
            .apply { isAccessible = true }.get(null) as GPSTracker
        tracker.onLocationChanged(Location(LocationManager.GPS_PROVIDER).apply {
            time = System.currentTimeMillis() - ageMs
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000
        })
    }

    @Test
    fun statusWaitsThroughMissingAndOldFixesUntilAFreshOne() {
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 3_600_000)
        setLocationSharing(true)
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(LocationFixStatus.WAITING, status())
        deliverFix(ageMs = 600_000)
        assertEquals(LocationFixStatus.WAITING, status())
        deliverFix(ageMs = 0)
        assertEquals(LocationFixStatus.READY, status())
    }

    @Test
    fun statusIsOffWhenLocationSharingIsOff() {
        setLocationSharing(false)
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(LocationFixStatus.OFF, status())
    }

    @Test
    fun turningDeviceLocationOnWhileUpdatingNeedsNoRestart() {
        setLocationSharing(true)
        setProviders(false)
        ProofMode.startLocationUpdates(app, camera)
        assertEquals(LocationFixStatus.UNAVAILABLE, status())

        setProviders(true)
        assertEquals(LocationFixStatus.WAITING, status())
        assertEquals(1, gpsListeners())
    }

    @Test
    fun fixEndsTheWaitAndSurvivesStop() {
        ProofMode.startLocationUpdates(app, import)
        assertTrue(ProofMode.isAwaitingLocationFix(app, 60_000))

        val tracker = ProofMode::class.java.getDeclaredField("mLocationTracker")
            .apply { isAccessible = true }.get(null) as GPSTracker
        tracker.onLocationChanged(Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 1.0
            longitude = 2.0
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        assertFalse(ProofMode.isAwaitingLocationFix(app, 60_000))

        ProofMode.stopLocationUpdates(import)
        assertNotNull(ProofMode.getLatestLocation(app))
        assertNotNull(ProofMode.getLatestGpsFix())
    }
}
