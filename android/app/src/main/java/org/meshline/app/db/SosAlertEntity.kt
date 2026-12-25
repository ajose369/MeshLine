package org.meshline.app.db

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Structured representation of a public SOS alert, keeping the packet's
 * location, uncertainty, and timing separate from plain chat text (REVIEW H14).
 *
 * Missing coordinates stay null; `(0, 0)` is never invented.
 */
data class SosAlertEntity(
    val msgId: String,
    /** Mesh node id of the sender, or [MessageEntity.LOCAL_SENDER] for our own SOS. */
    val senderId: String,
    val text: String,
    /** Packet timestamp in milliseconds since epoch. */
    val timestampMillis: Long,
    /** Local time this device recorded the alert, in milliseconds since epoch. */
    val receivedAtMillis: Long,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Measured horizontal accuracy in metres, or null when unknown/unavailable. */
    val accuracyMeters: Int? = null,
    val ttl: Int = 8,
    /** Claimed relay count from arrival TTL (unsigned; unauthenticated). */
    val hopsOnArrival: Int? = null
) {
    val isOutgoing: Boolean get() = senderId == MessageEntity.LOCAL_SENDER

    val hasLocation: Boolean
        get() = latitude != null &&
            longitude != null &&
            latitude.isFinite() &&
            longitude.isFinite()
}

/**
 * Pure formatting helpers for SOS location, uncertainty, and age readouts.
 */
object SosAlertFormatter {

    fun formatCoordinates(latitude: Double?, longitude: Double?): String {
        if (latitude == null || longitude == null || !latitude.isFinite() || !longitude.isFinite()) {
            return "No location"
        }
        val ns = if (latitude >= 0.0) "N" else "S"
        val ew = if (longitude >= 0.0) "E" else "W"
        return String.format(
            Locale.US,
            "%.4f° %s, %.4f° %s",
            abs(latitude),
            ns,
            abs(longitude),
            ew
        )
    }

    fun formatAccuracy(accuracyMeters: Int?): String =
        if (accuracyMeters != null && accuracyMeters > 0) {
            "±$accuracyMeters m"
        } else {
            "Accuracy unknown"
        }

    fun formatAge(timestampMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val deltaSecs = (nowMillis - timestampMillis) / 1000L
        return when {
            deltaSecs < 0L -> "Just now"
            deltaSecs < 10L -> "Just now"
            deltaSecs < 60L -> "${deltaSecs}s ago"
            deltaSecs < 3600L -> "${deltaSecs / 60L}m ago"
            deltaSecs < 86_400L -> {
                val hours = deltaSecs / 3600L
                val mins = (deltaSecs % 3600L) / 60L
                if (mins == 0L) "${hours}h ago" else "${hours}h ${mins}m ago"
            }
            else -> "${deltaSecs / 86_400L}d ago"
        }
    }

    fun formatAbsoluteTime(timestampMillis: Long): String =
        SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(timestampMillis))

    fun formatHops(hopsOnArrival: Int?): String = when {
        hopsOnArrival == null -> "Unknown"
        hopsOnArrival == 0 -> "Direct (unverified)"
        hopsOnArrival == 1 -> "1 relay (unverified)"
        else -> "$hopsOnArrival relays (unverified)"
    }
}
