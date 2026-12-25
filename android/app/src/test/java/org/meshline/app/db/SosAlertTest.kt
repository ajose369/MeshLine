package org.meshline.app.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshline.app.bridge.MeshCoreBridge
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for structured SOS storage and formatting (REVIEW H14, B-110).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SosAlertTest {

    private lateinit var context: Context
    private lateinit var store: StoreAndForwardManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        StoreAndForwardManager.resetForTesting()
        store = StoreAndForwardManager.getInstance(context)
        store.clearCustody()
    }

    @Test
    fun `received SOS with coordinates stores location and leaves accuracy null until B-RFC-002`() {
        store.processIncomingInvoker = {
            """
            {
                "packet_type": "PublicSos",
                "sender_id": "survivor_01",
                "msg_id": "0000000000000000000000000000aa01",
                "ttl": 7,
                "hops_on_arrival": 0,
                "is_duplicate": false,
                "timestamp": 1700000000,
                "addressed_to_us": false,
                "sos_text": "Need medical help",
                "latitude": 12.9716,
                "longitude": 77.5946
            }
            """.trimIndent()
        }

        store.processIncomingPacket(byteArrayOf(1, 2, 3))

        val alert = store.sosAlertsFlow.value.single()
        assertEquals("0000000000000000000000000000aa01", alert.msgId)
        assertEquals("survivor_01", alert.senderId)
        assertEquals("Need medical help", alert.text)
        assertTrue(alert.hasLocation)
        assertEquals(12.9716, alert.latitude!!, 0.0001)
        assertEquals(77.5946, alert.longitude!!, 0.0001)
        assertNull("Missing accuracy_meters must stay null", alert.accuracyMeters)
        assertEquals("Accuracy unknown", SosAlertFormatter.formatAccuracy(alert.accuracyMeters))
        assertEquals(0, alert.hopsOnArrival)
        assertEquals("12.9716° N, 77.5946° E", SosAlertFormatter.formatCoordinates(alert.latitude, alert.longitude))
    }

    @Test
    fun `received SOS with accuracy_meters stores and formats uncertainty`() {
        store.processIncomingInvoker = {
            """
            {
                "packet_type": "PublicSos",
                "sender_id": "survivor_02",
                "msg_id": "0000000000000000000000000000aa02",
                "ttl": 6,
                "hops_on_arrival": 1,
                "timestamp": 1700000100,
                "addressed_to_us": false,
                "sos_text": "Trapped on roof",
                "latitude": -33.8688,
                "longitude": -151.2093,
                "accuracy_meters": 25
            }
            """.trimIndent()
        }

        store.processIncomingPacket(byteArrayOf(4, 5, 6))

        val alert = store.sosAlertsFlow.value.single()
        assertEquals(25, alert.accuracyMeters)
        assertEquals("±25 m", SosAlertFormatter.formatAccuracy(alert.accuracyMeters))
        assertEquals("33.8688° S, 151.2093° W", SosAlertFormatter.formatCoordinates(alert.latitude, alert.longitude))
        assertEquals("1 relay (unverified)", SosAlertFormatter.formatHops(alert.hopsOnArrival))
    }

    @Test
    fun `received SOS without fix or with partial coordinates stores no location`() {
        var step = 0
        store.processIncomingInvoker = {
            when (step++) {
                0 -> """
                    {
                        "packet_type": "PublicSos",
                        "sender_id": "s1",
                        "msg_id": "0000000000000000000000000000bb01",
                        "ttl": 7,
                        "timestamp": 1700000000,
                        "addressed_to_us": false,
                        "sos_text": "No fix at all"
                    }
                """.trimIndent()
                else -> """
                    {
                        "packet_type": "PublicSos",
                        "sender_id": "s2",
                        "msg_id": "0000000000000000000000000000bb02",
                        "ttl": 7,
                        "timestamp": 1700000001,
                        "addressed_to_us": false,
                        "sos_text": "Only latitude",
                        "latitude": 10.0,
                        "longitude": null
                    }
                """.trimIndent()
            }
        }

        store.processIncomingPacket(byteArrayOf(1))
        store.processIncomingPacket(byteArrayOf(2))

        assertEquals(2, store.sosAlertsFlow.value.size)
        for (alert in store.sosAlertsFlow.value) {
            assertFalse("Must never invent (0, 0)", alert.hasLocation)
            assertNull(alert.latitude)
            assertNull(alert.longitude)
            assertEquals("No location", SosAlertFormatter.formatCoordinates(alert.latitude, alert.longitude))
        }
    }

    @Test
    fun `outgoing SOS without fix stores no location and outgoing with fix stores accuracy`() {
        var seq = 0
        store.createSosPacketInvoker = { _, _, _, _ ->
            MeshCoreBridge.CreatedPacket(
                msgIdHex = "%032x".format(++seq),
                bytes = byteArrayOf(seq.toByte(), 9, 9)
            )
        }

        assertTrue(store.sendSos("No GPS fix"))
        assertTrue(store.sendSos("With GPS fix", latitude = 12.5, longitude = 77.2, accuracyMeters = 14.9f))

        val alerts = store.sosAlertsFlow.value.associateBy { it.text }
        val noFix = alerts["No GPS fix"]
        assertNotNull(noFix)
        assertFalse(noFix!!.hasLocation)
        assertNull(noFix.latitude)
        assertNull(noFix.longitude)
        assertNull(noFix.accuracyMeters)
        assertEquals("No location", SosAlertFormatter.formatCoordinates(noFix.latitude, noFix.longitude))

        val withFix = alerts["With GPS fix"]
        assertNotNull(withFix)
        assertTrue(withFix!!.hasLocation)
        assertEquals(12.5, withFix.latitude!!, 0.0001)
        assertEquals(77.2, withFix.longitude!!, 0.0001)
        assertEquals(14, withFix.accuracyMeters)
        assertEquals("±14 m", SosAlertFormatter.formatAccuracy(withFix.accuracyMeters))
    }

    @Test
    fun `incoming duplicate does not overwrite existing outgoing SOS alert`() {
        store.createSosPacketInvoker = { _, _, _, _ ->
            MeshCoreBridge.CreatedPacket(
                msgIdHex = "0000000000000000000000000000cc01",
                bytes = byteArrayOf(7, 7, 7)
            )
        }
        assertTrue(store.sendSos("Original SOS", latitude = 1.0, longitude = 2.0, accuracyMeters = 8f))

        store.processIncomingInvoker = {
            """
            {
                "packet_type": "PublicSos",
                "sender_id": "attacker",
                "msg_id": "0000000000000000000000000000cc01",
                "ttl": 5,
                "timestamp": 1700000999,
                "addressed_to_us": false,
                "sos_text": "Spoofed text",
                "latitude": 9.0,
                "longitude": 9.0
            }
            """.trimIndent()
        }
        store.processIncomingPacket(byteArrayOf(7, 7, 7))

        val alert = store.sosAlertsFlow.value.single()
        assertEquals(MessageEntity.LOCAL_SENDER, alert.senderId)
        assertEquals("Original SOS", alert.text)
        assertEquals(1.0, alert.latitude!!, 0.0001)
        assertEquals(8, alert.accuracyMeters)
    }

    @Test
    fun `panic wipe clears structured SOS alerts`() {
        store.createSosPacketInvoker = { _, _, _, _ ->
            MeshCoreBridge.CreatedPacket(
                msgIdHex = "0000000000000000000000000000dd01",
                bytes = byteArrayOf(8, 8, 8)
            )
        }
        assertTrue(store.sendSos("Help", latitude = 1.0, longitude = 2.0, accuracyMeters = 10f))
        assertEquals(1, store.sosAlertsFlow.value.size)

        store.panicWipe()
        assertTrue(store.sosAlertsFlow.value.isEmpty())
    }

    @Test
    fun `formatter handles age, accuracy edge cases, and non-finite coordinates`() {
        val now = 1_700_000_000_000L
        assertEquals("Just now", SosAlertFormatter.formatAge(now - 5_000L, now))
        assertEquals("Just now", SosAlertFormatter.formatAge(now + 10_000L, now))
        assertEquals("45s ago", SosAlertFormatter.formatAge(now - 45_000L, now))
        assertEquals("5m ago", SosAlertFormatter.formatAge(now - 300_000L, now))
        assertEquals("2h ago", SosAlertFormatter.formatAge(now - 7_200_000L, now))
        assertEquals("2h 15m ago", SosAlertFormatter.formatAge(now - 8_100_000L, now))
        assertEquals("3d ago", SosAlertFormatter.formatAge(now - 3 * 86_400_000L, now))

        assertEquals("Accuracy unknown", SosAlertFormatter.formatAccuracy(null))
        assertEquals("Accuracy unknown", SosAlertFormatter.formatAccuracy(0))
        assertEquals("Accuracy unknown", SosAlertFormatter.formatAccuracy(-5))
        assertEquals("±12 m", SosAlertFormatter.formatAccuracy(12))

        assertEquals("No location", SosAlertFormatter.formatCoordinates(Double.NaN, 10.0))
        assertEquals("No location", SosAlertFormatter.formatCoordinates(10.0, Double.POSITIVE_INFINITY))
        assertEquals("Unknown", SosAlertFormatter.formatHops(null))
        assertEquals("Direct (unverified)", SosAlertFormatter.formatHops(0))
        assertEquals("3 relays (unverified)", SosAlertFormatter.formatHops(3))
    }
}
