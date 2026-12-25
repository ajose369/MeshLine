package org.meshline.app.service

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshline.app.R
import org.meshline.app.db.StoreAndForwardManager
import org.meshline.app.transport.BleTransportManager
import org.meshline.app.transport.TransportFailureKind
import org.meshline.app.transport.TransportHealth
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Robolectric tests for the BLE transport and service health state machine (REVIEW H12, B-103).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeshRelayHealthTest {

    private lateinit var app: Application
    private lateinit var context: Context
    private lateinit var store: StoreAndForwardManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        context = app
        StoreAndForwardManager.resetForTesting()
        store = StoreAndForwardManager.getInstance(context)
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
    }

    private fun fakeString(resId: Int): String = when (resId) {
        R.string.relay_notification_bt_off -> "BT_OFF"
        R.string.relay_notification_gatt_failed -> "GATT_FAILED"
        R.string.relay_notification_scan_failed -> "SCAN_FAILED"
        R.string.relay_notification_advertise_degraded -> "ADV_DEGRADED"
        R.string.relay_notification_needs_permission -> "NEEDS_PERMISSION"
        R.string.relay_notification_no_transport -> "NO_TRANSPORT"
        R.string.relay_notification_starting -> "STARTING"
        R.string.relay_notification_stopped -> "STOPPED"
        else -> "res_$resId"
    }

    private fun buildService(
        bleManager: BleTransportManager = BleTransportManager(context),
        hasPermissions: Boolean = true,
        scheduledRetries: MutableList<Pair<Long, () -> Unit>> = mutableListOf()
    ): MeshRelayService {
        val controller = Robolectric.buildService(MeshRelayService::class.java)
        val service = controller.get()
        service.coreInitialiser = { true }
        service.permissionCheck = { hasPermissions }
        service.bleManagerFactory = { bleManager }
        service.stringResolver = ::fakeString
        service.peersTextResolver = { peers -> "PEERS:$peers" }
        service.retryScheduler = { delayMs, action ->
            val job = Job()
            scheduledRetries += delayMs to action
            job
        }
        controller.create()
        return service
    }

    @Test
    fun `backoff is bounded exponential sequence`() {
        assertEquals(2_000L, TransportHealth.computeBackoffMs(0))
        assertEquals(4_000L, TransportHealth.computeBackoffMs(1))
        assertEquals(8_000L, TransportHealth.computeBackoffMs(2))
        assertEquals(16_000L, TransportHealth.computeBackoffMs(3))
        assertEquals(32_000L, TransportHealth.computeBackoffMs(4))
        assertEquals(60_000L, TransportHealth.computeBackoffMs(5))
        assertEquals(60_000L, TransportHealth.computeBackoffMs(20))
    }

    @Test
    fun `bluetooth off at launch does not retry and restarts when STATE_ON arrives`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val manager = BleTransportManager(context)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        manager.adapterProvider = { adapter }

        val service = buildService(bleManager = manager, scheduledRetries = retries)

        // Failed with BLUETOOTH_OFF, non-retryable (no spin loop).
        val offHealth = service.currentHealth as? TransportHealth.Failed
        assertNotNull("Expected Failed health when Bluetooth is off", offHealth)
        assertEquals(TransportFailureKind.BLUETOOTH_OFF, offHealth!!.kind)
        assertFalse("Bluetooth off must not schedule backoff retries", offHealth.retryable)
        assertTrue("No retry should be scheduled while Bluetooth is off", retries.isEmpty())
        assertEquals("BT_OFF", service.lastNotificationText)

        // Housekeeping must not overwrite the Bluetooth-off notification with a peer count.
        service.runHousekeepingTick()
        assertEquals("BT_OFF", service.lastNotificationText)

        // User turns Bluetooth on; broadcast triggers immediate restart attempt.
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        service.bluetoothStateReceiver.onReceive(
            context,
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
            }
        )

        // It left BLUETOOTH_OFF and attempted to start the radio (in Robolectric openGattServer returns null).
        val afterOn = service.currentHealth
        assertTrue(
            "Service must leave BLUETOOTH_OFF after STATE_ON broadcast (got $afterOn)",
            !(afterOn is TransportHealth.Failed && afterOn.kind == TransportFailureKind.BLUETOOTH_OFF)
        )
    }

    @Test
    fun `STATE_OFF stops transport and transitions to BLUETOOTH_OFF`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val manager = BleTransportManager(context)
        manager.adapterProvider = { null }
        val service = buildService(bleManager = manager, scheduledRetries = retries)

        service.onTransportHealthChanged(TransportHealth.Running(canAdvertise = true, canScan = true))
        assertTrue(store.transportActiveFlow.value)

        service.bluetoothStateReceiver.onReceive(
            context,
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
            }
        )

        val health = service.currentHealth as? TransportHealth.Failed
        assertNotNull(health)
        assertEquals(TransportFailureKind.BLUETOOTH_OFF, health!!.kind)
        assertFalse(store.transportActiveFlow.value)
        assertTrue(retries.isEmpty())
    }

    @Test
    fun `null GATT server fails closed and schedules retry with exponential backoff`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val manager = BleTransportManager(context)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        manager.adapterProvider = { adapter }
        manager.gattServerOpener = { _, _ -> null }

        val service = buildService(bleManager = manager, scheduledRetries = retries)

        val health = service.currentHealth as? TransportHealth.Failed
        assertNotNull("Null GATT server must fail closed instead of reporting Running", health)
        assertEquals(TransportFailureKind.GATT_SERVER_FAILED, health!!.kind)
        assertTrue(health.retryable)
        assertFalse(store.transportActiveFlow.value)
        assertEquals("GATT_FAILED", service.lastNotificationText)

        // First retry scheduled at 2s; running it schedules second retry at 4s.
        assertEquals(1, retries.size)
        assertEquals(2_000L, retries[0].first)
        retries[0].second.invoke()

        assertEquals(2, retries.size)
        assertEquals(4_000L, retries[1].first)
        retries[1].second.invoke()

        assertEquals(3, retries.size)
        assertEquals(8_000L, retries[2].first)

        // Recovery resets backoff counter to 0.
        service.onTransportHealthChanged(TransportHealth.Running())
        assertEquals(0, service.retryAttempt)
        assertTrue(store.transportActiveFlow.value)
    }

    @Test
    fun `async scan failure transitions to Failed, notifies user, and schedules retry`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val manager = BleTransportManager(context)
        manager.adapterProvider = { null }
        val service = buildService(bleManager = manager, scheduledRetries = retries)

        service.onTransportHealthChanged(TransportHealth.Running())
        assertEquals(0, retries.size)

        manager.scanCallback.onScanFailed(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)

        val health = service.currentHealth as? TransportHealth.Failed
        assertNotNull(health)
        assertEquals(TransportFailureKind.SCAN_FAILED, health!!.kind)
        assertTrue(health.retryable)
        assertFalse(store.transportActiveFlow.value)
        assertEquals("SCAN_FAILED", service.lastNotificationText)
        assertEquals(1, retries.size)

        // Housekeeping tick must not replace scan failure with a peer count.
        service.runHousekeepingTick()
        assertEquals("SCAN_FAILED", service.lastNotificationText)
    }

    @Test
    fun `async advertise failure is observable and not hidden by housekeeping`() {
        val manager = BleTransportManager(context)
        manager.adapterProvider = { null }
        val service = buildService(bleManager = manager)

        service.onTransportHealthChanged(TransportHealth.Running())
        manager.advertiseCallback.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS)

        val health = service.currentHealth as? TransportHealth.Failed
        assertNotNull(health)
        assertEquals(TransportFailureKind.ADVERTISE_FAILED, health!!.kind)
        assertEquals("ADV_DEGRADED", service.lastNotificationText)

        // Even if degraded (scanning + GATT still running), housekeeping must not show peer count.
        service.onTransportHealthChanged(
            TransportHealth.Degraded(
                kind = TransportFailureKind.ADVERTISE_FAILED,
                reason = "Too many advertisers"
            )
        )
        assertTrue(store.transportActiveFlow.value)
        service.runHousekeepingTick()
        assertEquals("ADV_DEGRADED", service.lastNotificationText)
    }

    @Test
    fun `repeat onStartCommand retries startup when transport is not active`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val manager = BleTransportManager(context)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        manager.adapterProvider = { adapter }

        val service = buildService(bleManager = manager, scheduledRetries = retries)
        assertEquals(
            TransportFailureKind.BLUETOOTH_OFF,
            (service.currentHealth as TransportHealth.Failed).kind
        )

        // Bluetooth is now on and caller issues startService again without recreating service.
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        service.onStartCommand(Intent(context, MeshRelayService::class.java), 0, 2)

        assertTrue(
            "Repeat onStartCommand must re-attempt transport startup when inactive",
            (service.currentHealth as? TransportHealth.Failed)?.kind != TransportFailureKind.BLUETOOTH_OFF
        )
    }

    @Test
    fun `missing permissions fails closed without scheduling retries`() {
        val retries = mutableListOf<Pair<Long, () -> Unit>>()
        val service = buildService(hasPermissions = false, scheduledRetries = retries)

        val health = service.currentHealth as? TransportHealth.Failed
        assertNotNull(health)
        assertEquals(TransportFailureKind.PERMISSION_MISSING, health!!.kind)
        assertFalse(health.retryable)
        assertTrue(retries.isEmpty())
        assertEquals("NEEDS_PERMISSION", service.lastNotificationText)
    }

    @Test
    fun `running state allows housekeeping to update notification with peer count`() {
        val manager = BleTransportManager(context)
        manager.adapterProvider = { null }
        val service = buildService(bleManager = manager)

        service.onTransportHealthChanged(TransportHealth.Running())
        service.runHousekeepingTick()

        assertEquals("PEERS:0", service.lastNotificationText)
    }
}
