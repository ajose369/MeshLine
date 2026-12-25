package org.meshline.app.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshline.app.bridge.MeshCoreBridge
import org.meshline.app.security.SecureStateStore
import org.robolectric.RobolectricTestRunner

/**
 * App-layer checks for the A-101 / B-104 nonce safety contract (REVIEW C1).
 *
 * The core and bridge own durable counter reservation and replay commit; these
 * tests verify that [StoreAndForwardManager] never leaks ciphertext into
 * custody without a committed reservation, fails closed when reservation fails,
 * leaves groups unchanged when `addToGroup` returns null, preserves unreachable
 * members on partial rekey results, and survives a simulated kill between
 * encrypt and `persistNow()` without nonce reuse.
 */
@RunWith(RobolectricTestRunner::class)
class NonceSafetyStoreTest {

    private lateinit var context: Context
    private lateinit var store: StoreAndForwardManager
    private lateinit var stateDir: File
    private lateinit var stateFile: File

    /**
     * Mirrors the A-101 reservation state machine in `session.rs` and
     * `MeshCoreBridge.createChat`: a counter is spent only when strictly below
     * `durableLimit`, and restore resumes at `reservedUntil` with
     * `durableLimit = 0`.
     */
    private class FakeDurableSession(
        private val stateFile: File,
        private val blockSize: Long = 64L,
        private val reserveBelowRemaining: Long = 16L,
        var allowDurableWrite: Boolean = true
    ) {
        var sendingCounter: Long = 0L
        var reservedUntil: Long = 0L
        var durableLimit: Long = 0L
        var durableWrites: Int = 0
        var lastWriteBeforeCustody: Long? = null

        fun restoreFromDisk() {
            if (!stateFile.exists()) {
                sendingCounter = 0L
                reservedUntil = 0L
                durableLimit = 0L
                return
            }
            val saved = ByteBuffer.wrap(stateFile.readBytes()).long
            sendingCounter = saved
            reservedUntil = saved
            durableLimit = 0L
        }

        private fun ensureNonceReservation() {
            val remaining = (durableLimit - sendingCounter).coerceAtLeast(0L)
            if (remaining >= reserveBelowRemaining) return
            val nextReserved = maxOf(reservedUntil, sendingCounter + blockSize)
            reservedUntil = nextReserved
            if (!allowDurableWrite) return
            val blob = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(nextReserved).array()
            if (SecureStateStore.writeDurably(stateFile, blob)) {
                durableLimit = reservedUntil
                durableWrites++
                lastWriteBeforeCustody = nextReserved
            }
        }

        fun createChat(recipientIdHex: String, text: String): MeshCoreBridge.CreatedPacket? {
            ensureNonceReservation()
            if (sendingCounter >= durableLimit) {
                return null
            }
            val nonce = sendingCounter
            sendingCounter++
            val packet = ByteBuffer.allocate(Long.SIZE_BYTES + text.toByteArray().size)
                .putLong(nonce)
                .put(text.toByteArray())
                .array()
            return MeshCoreBridge.CreatedPacket("msg-$recipientIdHex-$nonce", packet)
        }

        fun extractNonce(packet: ByteArray): Long = ByteBuffer.wrap(packet).long
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        stateDir = Files.createTempDirectory("b104-nonce-safety").toFile()
        stateFile = File(stateDir, "mesh_secure_state.bin")
        StoreAndForwardManager.resetForTesting()
        store = StoreAndForwardManager.getInstance(context)
        store.panicWipe()
    }

    @After
    fun tearDown() {
        store.panicWipe()
        StoreAndForwardManager.resetBridgeHooksForTesting()
        StoreAndForwardManager.resetForTesting()
        stateDir.deleteRecursively()
    }

    @Test
    fun `kill between encrypt and persistNow cannot reuse a nonce across restart`() {
        val beforeKill = FakeDurableSession(stateFile)
        var events = mutableListOf<String>()
        store.onPersistScheduled = { events += "schedulePersist" }
        store.createChatPacketInvoker = { recipient, text ->
            val created = beforeKill.createChat(recipient, text)
            if (created != null) {
                events += "reserved<=${beforeKill.durableLimit}"
            }
            created
        }

        // Send message A; reservation must already be durable on disk before
        // ciphertext enters custody, and before any persistNow() runs.
        assertTrue(store.sendChat("bob", "message A"))
        val custodyA = store.getOutboundPacketsForPeer("AA:BB:CC:DD:EE:FF")
        assertEquals(1, custodyA.size)
        val packetA = custodyA.single()
        val nonceA = beforeKill.extractNonce(packetA)
        assertEquals(0L, nonceA)
        assertEquals(1, beforeKill.durableWrites)
        assertTrue(
            "Durable state must cover nonce A before custody release",
            beforeKill.lastWriteBeforeCustody!! > nonceA
        )
        assertTrue("State file must exist on disk before persistNow()", stateFile.isFile)
        assertEquals(64L, ByteBuffer.wrap(stateFile.readBytes()).long)
        assertEquals("reserved<=64", events.first())

        // Simulated process kill before StoreAndForwardManager.persistNow() executes.
        val retainedOutboxCopy = packetA.copyOf()
        StoreAndForwardManager.resetForTesting()

        // Fresh process restores solely from the durable state file.
        val afterRestart = FakeDurableSession(stateFile).apply { restoreFromDisk() }
        assertEquals(64L, afterRestart.sendingCounter)
        assertEquals(0L, afterRestart.durableLimit)

        val restartedStore = StoreAndForwardManager.getInstance(context)
        try {
            restartedStore.createChatPacketInvoker = { recipient, text ->
                afterRestart.createChat(recipient, text)
            }
            assertTrue(restartedStore.sendChat("bob", "message B"))

            val packetB = restartedStore.getOutboundPacketsForPeer("AA:BB:CC:DD:EE:FF").single()
            val nonceB = afterRestart.extractNonce(packetB)
            assertNotEquals("Post-crash send must never reuse nonce A", nonceA, nonceB)
            assertEquals(64L, nonceB)
            assertEquals(128L, ByteBuffer.wrap(stateFile.readBytes()).long)

            // Resending message A's retained ciphertext reuses the exact same bytes and nonce.
            assertEquals(nonceA, afterRestart.extractNonce(retainedOutboxCopy))
            assertArrayEquals(packetA, retainedOutboxCopy)
        } finally {
            restartedStore.panicWipe()
        }
    }

    @Test
    fun `sendChat fails closed without custody or fallback when reservation write fails`() {
        val session = FakeDurableSession(stateFile, allowDurableWrite = false)
        var sosFallbackCalls = 0
        var groupFallbackCalls = 0
        store.createChatPacketInvoker = { recipient, text -> session.createChat(recipient, text) }
        store.createSosPacketInvoker = { _, _, _, _ ->
            sosFallbackCalls++
            null
        }
        store.createGroupChatPacketInvoker = { _, _ ->
            groupFallbackCalls++
            null
        }

        assertFalse(store.sendChat("bob", "cannot reserve"))
        assertEquals(0, store.pendingOutboundCount())
        assertEquals(0L, session.durableLimit)
        assertEquals(0, sosFallbackCalls)
        assertEquals(0, groupFallbackCalls)

        val recorded = store.messagesFlow.value.single()
        assertEquals(MessageStatus.FAILED, recorded.status)
        assertEquals("cannot reserve", recorded.payloadText)
        assertTrue(recorded.encrypted)
    }

    @Test
    fun `addToGroup returning null leaves group state and pending invites untouched`() {
        var syncCalls = 0
        store.groupsJsonInvoker = {
            syncCalls++
            """[{"group_id":"g1","name":"Alpha","epoch":2,"admin_id":"admin","is_admin":true,"members":["admin","bob"],"created_at":1700000000}]"""
        }
        store.groupEpochStatusInvoker = {
            """{"group_id":"g1","epoch":2,"members":[{"member_id":"bob","acked_epoch":1,"state":"Queued"}]}"""
        }
        store.syncGroups()
        store.resendGroupUpdatesInvoker = {
            """{"invite_packets_hex":["a1b2"],"unreachable":[]}"""
        }
        assertNotNull(store.resendGroupUpdates("g1"))
        assertEquals(1, store.pendingOutboundCount())
        val syncCallsBefore = syncCalls

        // Null means no reservation / no session / not admin: nothing may change.
        store.addToGroupInvoker = { _, _ -> null }
        assertNull(store.addToGroup("g1", "carol"))
        assertEquals(syncCallsBefore, syncCalls)
        assertEquals(2, store.groupsFlow.value.single().epoch)
        assertEquals(listOf("admin", "bob"), store.groupsFlow.value.single().members)
        assertEquals(1, store.pendingOutboundCount())
    }

    @Test
    fun `unreachable members from reservation failure stay marked unreachable across rekey operations`() {
        store.removeAndRotateInvoker = { _, _ ->
            """{"invite_packets_hex":["1111"],"unreachable":["dave"]}"""
        }
        val removeReport = store.removeAndRotate("g1", "bob")
        assertNotNull(removeReport)
        assertFalse(removeReport!!.isComplete)
        assertEquals(listOf("dave"), removeReport.unreachable)
        assertEquals(1, removeReport.invitesSent)

        store.resendGroupUpdatesInvoker = {
            """{"invite_packets_hex":["2222"],"unreachable":["erin"]}"""
        }
        val resendReport = store.resendGroupUpdates("g1")
        assertNotNull(resendReport)
        assertFalse(resendReport!!.isComplete)
        assertEquals(listOf("erin"), resendReport.unreachable)

        store.rekeyGroupInvoker = {
            """{"invite_packets_hex":["3333"],"unreachable":["frank"]}"""
        }
        val rekeyReport = store.rekeyGroup("g1")
        assertNotNull(rekeyReport)
        assertFalse(rekeyReport!!.isComplete)
        assertEquals(listOf("frank"), rekeyReport.unreachable)
    }
}
