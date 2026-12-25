package org.meshline.app.transport

/**
 * Classifies why the BLE mesh transport is unavailable or degraded.
 *
 * Separating retryable radio failures from non-retryable conditions (no hardware,
 * Bluetooth off, missing permissions) lets the relay service avoid useless spin
 * loops while still surfacing every failure honestly in notifications and UI.
 */
enum class TransportFailureKind {
    NO_ADAPTER,
    BLUETOOTH_OFF,
    PERMISSION_MISSING,
    GATT_SERVER_FAILED,
    SCAN_FAILED,
    ADVERTISE_FAILED,
    UNKNOWN
}

/**
 * Observable lifecycle state of the BLE mesh transport.
 */
sealed class TransportHealth {
    data object Stopped : TransportHealth()

    data object Starting : TransportHealth()

    data class Running(
        val canAdvertise: Boolean = true,
        val canScan: Boolean = true
    ) : TransportHealth()

    /**
     * Partial operation (for example, scanning and GATT server work but
     * advertising failed). Still relays traffic, but must never be presented
     * as fully healthy or hidden behind a peer count.
     */
    data class Degraded(
        val kind: TransportFailureKind,
        val reason: String,
        val detail: String? = null
    ) : TransportHealth()

    data class Failed(
        val kind: TransportFailureKind,
        val reason: String,
        val retryable: Boolean,
        val attempt: Int = 0
    ) : TransportHealth()

    val isTransportActive: Boolean
        get() = this is Running || this is Degraded

    companion object {
        const val INITIAL_RETRY_DELAY_MS = 2_000L
        const val MAX_RETRY_DELAY_MS = 60_000L

        /**
         * Bounded exponential backoff for retryable transport failures:
         * 2s, 4s, 8s, 16s, 32s, 60s max.
         */
        fun computeBackoffMs(attempt: Int): Long {
            val clampedShift = attempt.coerceIn(0, 5)
            return (INITIAL_RETRY_DELAY_MS shl clampedShift).coerceAtMost(MAX_RETRY_DELAY_MS)
        }
    }
}
