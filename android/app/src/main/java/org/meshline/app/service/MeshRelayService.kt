package org.meshline.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.meshline.app.MainActivity
import org.meshline.app.R
import org.meshline.app.bridge.MeshCoreBridge
import org.meshline.app.db.StoreAndForwardManager
import org.meshline.app.permissions.MeshPermissions
import org.meshline.app.transport.BleTransportManager
import org.meshline.app.transport.TransportFailureKind
import org.meshline.app.transport.TransportHealth

/**
 * Foreground service that keeps this device participating in the mesh.
 *
 * The service refuses to start rather than crashing when prerequisites are
 * missing. Both failure modes here were previously fatal: an unguarded JNI call
 * threw [UnsatisfiedLinkError] when the native library was absent, and BLE
 * startup threw [SecurityException] without runtime permissions.
 */
class MeshRelayService : LifecycleService() {

    companion object {
        private const val TAG = "MeshRelayService"
        private const val CHANNEL_ID = "meshline_relay_channel"
        private const val NOTIFICATION_ID = 1001

        /** How often stale peers are pruned and pins re-synced. */
        private const val HOUSEKEEPING_INTERVAL_MS = 30_000L

        const val ACTION_STOP = "org.meshline.app.action.STOP_RELAY"
    }

    internal var bleManager: BleTransportManager? = null
    internal var housekeepingJob: Job? = null
    internal var retryJob: Job? = null
    internal var currentHealth: TransportHealth = TransportHealth.Stopped
    internal var retryAttempt: Int = 0
    internal var lastNotificationText: String? = null
    private var batteryReceiverRegistered = false
    private var bluetoothReceiverRegistered = false

    internal var coreInitialiser: (Context) -> Boolean = MeshCoreBridge::initialise
    internal var permissionCheck: (Context) -> Boolean = MeshPermissions::hasRequired
    internal var bleManagerFactory: (Context) -> BleTransportManager = { BleTransportManager(it) }
    internal var stringResolver: (Int) -> String = { getString(it) }
    internal var peersTextResolver: (Int) -> String = { peers ->
        resources.getQuantityString(R.plurals.relay_notification_peers, peers, peers)
    }
    internal var retryScheduler: (Long, () -> Unit) -> Job = { delayMs, action ->
        lifecycleScope.launch {
            delay(delayMs)
            action()
        }
    }

    internal val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            onBluetoothStateChanged(state)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level >= 0 && scale > 0) {
                (level * 100f / scale).toInt()
            } else {
                100
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

            // Guarded wrapper: a missing native library must not kill the service.
            MeshCoreBridge.updateBattery(percent, isCharging)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Enter the foreground immediately. Android gives a started foreground
        // service a few seconds to post its notification before killing it.
        startForegroundCompat(stringResolver(R.string.relay_notification_starting))

        if (!coreInitialiser(this)) {
            Log.e(TAG, "Mesh core unavailable: ${MeshCoreBridge.status}")
            updateNotification(stringResolver(R.string.relay_notification_core_failed))
            stopSelf()
            return
        }

        if (!permissionCheck(this)) {
            Log.w(TAG, "Missing permissions: ${MeshPermissions.missingRequired(this)}")
            val health = TransportHealth.Failed(
                kind = TransportFailureKind.PERMISSION_MISSING,
                reason = stringResolver(R.string.relay_notification_needs_permission),
                retryable = false
            )
            applyHealth(health)
            stopSelf()
            return
        }

        registerBatteryReceiver()
        registerBluetoothStateReceiver()

        val manager = bleManagerFactory(this)
        manager.healthListener = { health -> onTransportHealthChanged(health) }
        bleManager = manager
        attemptStartTransport()

        startHousekeeping()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Calling startService again on a sticky service does not rerun onCreate;
        // if the transport is not currently active, retry startup now.
        if (bleManager != null && !currentHealth.isTransportActive) {
            retryAttempt = 0
            attemptStartTransport()
        }
        // Restart if the system kills us: staying on the mesh is the whole point.
        return START_STICKY
    }

    internal fun onBluetoothStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_ON -> {
                Log.i(TAG, "Bluetooth turned on; restarting mesh transport.")
                cancelRetry()
                retryAttempt = 0
                attemptStartTransport()
            }

            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                Log.i(TAG, "Bluetooth turned off; stopping mesh transport.")
                cancelRetry()
                retryAttempt = 0
                val off = TransportHealth.Failed(
                    kind = TransportFailureKind.BLUETOOTH_OFF,
                    reason = stringResolver(R.string.relay_notification_bt_off),
                    retryable = false
                )
                val manager = bleManager
                if (manager != null) {
                    manager.stopMeshTransport(off)
                } else {
                    applyHealth(off)
                }
            }
        }
    }

    internal fun attemptStartTransport() {
        val manager = bleManager ?: return
        if (!permissionCheck(this)) {
            cancelRetry()
            applyHealth(
                TransportHealth.Failed(
                    kind = TransportFailureKind.PERMISSION_MISSING,
                    reason = stringResolver(R.string.relay_notification_needs_permission),
                    retryable = false
                )
            )
            return
        }
        cancelRetry()
        val started = manager.startMeshTransport()
        if (started) {
            retryAttempt = 0
        }
    }

    internal fun onTransportHealthChanged(health: TransportHealth) {
        val resolvedHealth = if (health is TransportHealth.Failed && health.retryable) {
            health.copy(attempt = retryAttempt)
        } else {
            health
        }
        applyHealth(resolvedHealth)

        when (resolvedHealth) {
            is TransportHealth.Running -> {
                cancelRetry()
                retryAttempt = 0
            }

            is TransportHealth.Degraded -> {
                cancelRetry()
                retryAttempt = 0
            }

            is TransportHealth.Failed -> {
                if (resolvedHealth.retryable) {
                    scheduleRetry(resolvedHealth)
                } else {
                    cancelRetry()
                }
            }

            TransportHealth.Stopped, TransportHealth.Starting -> Unit
        }
    }

    private fun applyHealth(health: TransportHealth) {
        currentHealth = health
        StoreAndForwardManager.getInstance(this).setTransportHealth(health)
        updateNotification(notificationTextFor(health, bleManager?.activePeersCount ?: 0))
    }

    private fun scheduleRetry(failure: TransportHealth.Failed) {
        if (retryJob?.isActive == true) return
        val delayMs = TransportHealth.computeBackoffMs(retryAttempt)
        Log.w(
            TAG,
            "Transport failed (${failure.kind}); scheduling retry #${retryAttempt + 1} in ${delayMs}ms."
        )
        retryAttempt++
        retryJob = retryScheduler(delayMs) {
            retryJob = null
            attemptStartTransport()
        }
    }

    private fun cancelRetry() {
        retryJob?.cancel()
        retryJob = null
    }

    internal fun notificationTextFor(health: TransportHealth, peers: Int): String = when (health) {
        TransportHealth.Starting -> stringResolver(R.string.relay_notification_starting)
        TransportHealth.Stopped -> stringResolver(R.string.relay_notification_stopped)
        is TransportHealth.Running -> peersTextResolver(peers)
        is TransportHealth.Degraded -> when (health.kind) {
            TransportFailureKind.ADVERTISE_FAILED ->
                stringResolver(R.string.relay_notification_advertise_degraded)
            else -> health.reason
        }
        is TransportHealth.Failed -> when (health.kind) {
            TransportFailureKind.BLUETOOTH_OFF ->
                stringResolver(R.string.relay_notification_bt_off)
            TransportFailureKind.PERMISSION_MISSING ->
                stringResolver(R.string.relay_notification_needs_permission)
            TransportFailureKind.NO_ADAPTER ->
                stringResolver(R.string.relay_notification_no_transport)
            TransportFailureKind.GATT_SERVER_FAILED ->
                stringResolver(R.string.relay_notification_gatt_failed)
            TransportFailureKind.SCAN_FAILED ->
                stringResolver(R.string.relay_notification_scan_failed)
            TransportFailureKind.ADVERTISE_FAILED ->
                stringResolver(R.string.relay_notification_advertise_degraded)
            TransportFailureKind.UNKNOWN ->
                if (health.retryable) stringResolver(R.string.relay_notification_retry_pending)
                else health.reason
        }
    }

    internal fun runHousekeepingTick() {
        val store = StoreAndForwardManager.getInstance(this)
        store.prunePeers()
        store.syncResourcePins()
        // Never hide a failure or degraded state behind a peer count.
        if (currentHealth is TransportHealth.Running) {
            val peers = bleManager?.activePeersCount ?: 0
            updateNotification(notificationTextFor(currentHealth, peers))
        }
    }

    private fun startHousekeeping() {
        housekeepingJob?.cancel()
        housekeepingJob = lifecycleScope.launch {
            while (isActive) {
                delay(HOUSEKEEPING_INTERVAL_MS)
                try {
                    runHousekeepingTick()
                } catch (e: Exception) {
                    Log.w(TAG, "Housekeeping pass failed.", e)
                }
            }
        }
    }

    private fun registerBluetoothStateReceiver() {
        if (bluetoothReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(bluetoothStateReceiver, filter)
        }
        bluetoothReceiverRegistered = true
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        // ACTION_BATTERY_CHANGED is a protected system broadcast, but apps
        // targeting API 34+ must still state export intent explicitly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(batteryReceiver, filter)
        }
        batteryReceiverRegistered = true
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            stringResolver(R.string.relay_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = stringResolver(R.string.relay_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopRelay = PendingIntent.getService(
            this,
            1,
            Intent(this, MeshRelayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(stringResolver(R.string.relay_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_mesh_notification)
            .setContentIntent(openApp)
            .addAction(0, stringResolver(R.string.relay_notification_stop), stopRelay)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), type)
        } catch (e: Exception) {
            // On API 34+ this throws if the service was started from the
            // background without an allowed exemption.
            Log.e(TAG, "Could not enter the foreground.", e)
            stopSelf()
        }
    }

    private fun updateNotification(text: String) {
        lastNotificationText = text
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS denied: the relay keeps running silently.
            Log.d(TAG, "Notification update suppressed; permission not granted.")
        }
    }

    override fun onDestroy() {
        cancelRetry()
        housekeepingJob?.cancel()
        if (batteryReceiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Battery receiver was already unregistered.", e)
            }
            batteryReceiverRegistered = false
        }
        if (bluetoothReceiverRegistered) {
            try {
                unregisterReceiver(bluetoothStateReceiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Bluetooth state receiver was already unregistered.", e)
            }
            bluetoothReceiverRegistered = false
        }
        bleManager?.healthListener = null
        bleManager?.stopMeshTransport()
        bleManager = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }
}
