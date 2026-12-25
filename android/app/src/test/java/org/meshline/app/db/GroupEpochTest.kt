package org.meshline.app.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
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

@RunWith(RobolectricTestRunner::class)
class GroupEpochTest {

    private lateinit var context: Context
    private lateinit var store: StoreAndForwardManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        StoreAndForwardManager.resetForTesting()
        store = StoreAndForwardManager.getInstance(context)
        store.panicWipe()
    }

    @After
    fun tearDown() {
        store.panicWipe()
        StoreAndForwardManager.resetBridgeHooksForTesting()
        StoreAndForwardManager.resetForTesting()
    }

    private fun groupsJsonFor(
        groupId: String = "g1",
        name: String = "Alpha",
        epoch: Int = 2,
        adminId: String = "admin",
        isAdmin: Boolean = true,
        members: List<String> = listOf("admin", "bob", "carol")
    ): String {
        val memberJson = members.joinToString(",") { "\"$it\"" }
        return """[{"group_id":"$groupId","name":"$name","epoch":$epoch,"admin_id":"$adminId","is_admin":$isAdmin,"members":[$memberJson],"created_at":1700000000}]"""
    }

    private fun statusJsonFor(
        groupId: String = "g1",
        epoch: Int = 2,
        members: List<Triple<String, Int?, String>>
    ): String {
        val entries = members.joinToString(",") { (id, acked, state) ->
            val ackedStr = acked?.toString() ?: "null"
            """{"member_id":"$id","acked_epoch":$ackedStr,"state":"$state"}"""
        }
        return """{"group_id":"$groupId","epoch":$epoch,"members":[$entries]}"""
    }

    @Test
    fun `addToGroup queues every invite packet and records unreachable members`() {
        var calledWith: Pair<String, String>? = null
        store.addToGroupInvoker = { gid, pid ->
            calledWith = gid to pid
            """{"invite_packets_hex":["0102","0304","0506"],"unreachable":["dave"]}"""
        }
        store.groupsJsonInvoker = { groupsJsonFor() }
        store.groupEpochStatusInvoker = {
            statusJsonFor(
                members = listOf(
                    Triple("bob", 1, "Queued"),
                    Triple("carol", null, "Queued"),
                    Triple("dave", null, "NotSent")
                )
            )
        }

        val report = store.addToGroup("g1", "carol")

        assertEquals("g1" to "carol", calledWith)
        assertNotNull(report)
        assertEquals(3, report!!.invitesSent)
        assertEquals(listOf("dave"), report.unreachable)
        assertFalse(report.isComplete)
        assertEquals(3, store.pendingOutboundCount())

        val status = store.groupEpochStatus("g1")
        assertNotNull(status)
        assertEquals(MemberEpochState.QUEUED, status!!.statusFor("bob")?.state)
        assertEquals(1, status.statusFor("bob")?.ackedEpoch)
        assertEquals(MemberEpochState.NOT_SENT, status.statusFor("dave")?.state)
        assertNull(status.statusFor("dave")?.ackedEpoch)
        assertEquals(3, status.pendingCount)
    }

    @Test
    fun `deprecated inviteToGroup routes through addToGroup and returns null as false`() {
        var addCalls = 0
        store.addToGroupInvoker = { _, _ ->
            addCalls++
            null
        }

        @Suppress("DEPRECATION")
        assertFalse(store.inviteToGroup("g1", "carol"))
        assertEquals(1, addCalls)
        assertEquals(0, store.pendingOutboundCount())

        store.addToGroupInvoker = { _, _ ->
            addCalls++
            """{"invite_packets_hex":["aabb","ccdd"],"unreachable":[]}"""
        }

        @Suppress("DEPRECATION")
        assertTrue(store.inviteToGroup("g1", "carol"))
        assertEquals(2, addCalls)
        assertEquals(2, store.pendingOutboundCount())
    }

    @Test
    fun `group_epoch_ack refreshes status and persists without calling markDelivered`() {
        val chatId = "chat_msg_id_123456"
        store.createChatPacketInvoker = { _, _ ->
            MeshCoreBridge.CreatedPacket(chatId, byteArrayOf(1, 2, 3))
        }
        assertTrue(store.sendChat("bob", "hello"))
        store.markSent(chatId)

        var statusCalls = 0
        var persistCalls = 0
        store.onPersistScheduled = { persistCalls++ }
        store.groupEpochStatusInvoker = { gid ->
            statusCalls++
            statusJsonFor(
                groupId = gid,
                epoch = 2,
                members = listOf(
                    Triple("bob", 2, "Acknowledged"),
                    Triple("carol", null, "Queued")
                )
            )
        }

        store.processIncomingInvoker = {
            """
            {
                "packet_type": "Ack",
                "sender_id": "bob",
                "msg_id": "epoch_ack_pkt_01",
                "timestamp": 1700000001,
                "ttl": 7,
                "addressed_to_us": true,
                "acked_message_id": "$chatId",
                "group_epoch_ack": {
                    "group_id": "g1",
                    "member_id": "bob",
                    "epoch": 2
                }
            }
            """.trimIndent()
        }

        store.processIncomingPacket(byteArrayOf(42))

        assertEquals(1, statusCalls)
        assertTrue("schedulePersist must run on group_epoch_ack", persistCalls >= 1)
        assertEquals(
            "group_epoch_ack must not mark a chat message delivered",
            MessageStatus.SENT,
            store.getMessage(chatId)?.status
        )
        assertEquals(
            MemberEpochState.ACKNOWLEDGED,
            store.groupEpochStatus("g1")?.statusFor("bob")?.state
        )
        assertEquals(1, store.groupEpochStatus("g1")?.pendingCount)
    }

    @Test
    fun `GroupInvite carrying ack_packet_hex queues the ACK packet into custody`() {
        store.groupsJsonInvoker = { groupsJsonFor(isAdmin = false) }
        store.processIncomingInvoker = {
            """
            {
                "packet_type": "GroupInvite",
                "sender_id": "admin",
                "msg_id": "invite_pkt_01",
                "timestamp": 1700000002,
                "ttl": 7,
                "addressed_to_us": true,
                "group_event": "Joined",
                "ack_packet_hex": "deadbeef"
            }
            """.trimIndent()
        }

        store.processIncomingPacket(byteArrayOf(7, 8, 9))

        val queued = store.getOutboundPacketsForPeer("FF:EE:DD:CC:BB:AA")
        assertEquals(1, queued.size)
        assertTrue(queued[0].contentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte())))
    }

    @Test
    fun `removeAndRotate queues remaining invites and reports unreachable members`() {
        var removed: Pair<String, String>? = null
        store.removeAndRotateInvoker = { gid, pid ->
            removed = gid to pid
            """{"invite_packets_hex":["1111"],"unreachable":["dave"]}"""
        }

        val report = store.removeAndRotate("g1", "bob")

        assertEquals("g1" to "bob", removed)
        assertNotNull(report)
        assertEquals(1, report!!.invitesSent)
        assertEquals(listOf("dave"), report.unreachable)
        assertEquals(1, store.pendingOutboundCount())
    }

    @Test
    fun `noise handshake triggers resendGroupUpdates for unacknowledged member`() {
        store.groupsJsonInvoker = { groupsJsonFor() }
        store.groupEpochStatusInvoker = {
            statusJsonFor(
                members = listOf(
                    Triple("bob", 2, "Acknowledged"),
                    Triple("carol", null, "NotSent")
                )
            )
        }
        store.syncGroups()

        var resentGroupId: String? = null
        store.resendGroupUpdatesInvoker = { gid ->
            resentGroupId = gid
            """{"invite_packets_hex":["cafe"],"unreachable":[]}"""
        }
        store.hasSessionInvoker = { it == "carol" }
        store.processIncomingInvoker = {
            """
            {
                "packet_type": "NoiseHandshake",
                "sender_id": "carol",
                "msg_id": "hs_01",
                "timestamp": 1700000003,
                "ttl": 7,
                "addressed_to_us": true
            }
            """.trimIndent()
        }

        store.processIncomingPacket(byteArrayOf(1, 2))

        assertEquals("g1", resentGroupId)
        assertEquals(1, store.pendingOutboundCount())
    }

    @Test
    fun `large rotations pace invites beyond burst limit and panicWipe cancels pending tasks`() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        store.groupInviteScheduler = { delay, task -> scheduled += delay to task }

        val hexPackets = (1..13).joinToString(",") { "\"%02x\"".format(it) }
        store.addToGroupInvoker = { _, _ ->
            """{"invite_packets_hex":[$hexPackets],"unreachable":[]}"""
        }

        val report = store.addToGroup("g1", "new_member")

        assertNotNull(report)
        assertEquals(13, report!!.invitesSent)
        assertEquals(StoreAndForwardManager.GROUP_INVITE_BURST_LIMIT, store.pendingOutboundCount())
        assertEquals(
            listOf(550L, 1100L, 1650L),
            scheduled.map { it.first }
        )

        // First paced task runs before wipe and enters custody.
        scheduled[0].second()
        assertEquals(11, store.pendingOutboundCount())

        // Remaining paced tasks run after wipe and must be ignored.
        store.panicWipe()
        scheduled[1].second()
        scheduled[2].second()
        assertEquals(0, store.pendingOutboundCount())
    }

    @Test
    fun `resendQueuedGroupUpdatesIfDue respects exponential backoff`() {
        store.groupsJsonInvoker = { groupsJsonFor() }
        store.groupEpochStatusInvoker = {
            statusJsonFor(members = listOf(Triple("bob", 1, "Queued")))
        }
        store.syncGroups()

        var calls = 0
        store.resendGroupUpdatesInvoker = {
            calls++
            val hex = "%02x".format(calls)
            """{"invite_packets_hex":["$hex"],"unreachable":[]}"""
        }

        val min = 60_000L
        assertNotNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 1 * min))
        assertEquals(1, calls)
        // Attempt 1 requires 10 minutes before next retry.
        assertNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 10 * min))
        assertEquals(1, calls)
        assertNotNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 11 * min))
        assertEquals(2, calls)
        // Attempt 2 requires 20 minutes before next retry.
        assertNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 30 * min))
        assertEquals(2, calls)
        assertNotNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 31 * min))
        assertEquals(3, calls)
    }

    @Test
    fun `repeated invite resends supersede stale invites and never evict queued SOS`() {
        val sosId = "sos_probe_0000001"
        store.createSosPacketInvoker = { _, _, _, _ ->
            MeshCoreBridge.CreatedPacket(sosId, byteArrayOf(5, 5, 5))
        }
        assertTrue(store.sendSos("trapped, need help"))
        store.groupsJsonInvoker = {
            groupsJsonFor(members = listOf("admin", "m1", "m2", "m3", "m4", "m5"))
        }
        store.groupEpochStatusInvoker = {
            statusJsonFor(
                members = (1..5).map { Triple("m$it", 1, "Queued") }
            )
        }
        store.syncGroups()

        var seq = 0
        store.resendGroupUpdatesInvoker = {
            val packets = (0 until 5).joinToString(",") { "\"%08x\"".format(seq++) }
            """{"invite_packets_hex":[$packets],"unreachable":[]}"""
        }

        for (minute in 1..120) {
            store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = minute * 60_000L)
        }

        assertEquals(MessageStatus.QUEUED, store.getMessage(sosId)?.status)
        assertEquals(6, store.pendingOutboundCount())

        // Even overflowing the dedicated invite pool cannot evict the SOS.
        store.groupInviteScheduler = { _, task -> task() }
        val overflow = (1..300).joinToString(",") { "\"%08x\"".format(seq++) }
        store.resendGroupUpdatesInvoker = {
            """{"invite_packets_hex":[$overflow],"unreachable":[]}"""
        }
        store.resendGroupUpdates("g1")
        assertEquals(MessageStatus.QUEUED, store.getMessage(sosId)?.status)
        assertEquals(
            1 + StoreAndForwardManager.MAX_GROUP_INVITE_CUSTODY_PACKETS,
            store.pendingOutboundCount()
        )
    }

    @Test
    fun `removeAndRotate removes superseded invites and cancels pending paced tasks`() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        store.groupInviteScheduler = { delay, task -> scheduled += delay to task }

        var epoch = 2
        store.groupsJsonInvoker = { groupsJsonFor(epoch = epoch) }
        store.groupEpochStatusInvoker = {
            statusJsonFor(epoch = epoch, members = listOf(Triple("bob", 1, "Queued"), Triple("carol", 1, "Queued")))
        }
        val firstBatch = (1..13).joinToString(",") { "\"aa%02x\"".format(it) }
        store.addToGroupInvoker = { _, _ ->
            epoch = 3
            """{"invite_packets_hex":[$firstBatch],"unreachable":[]}"""
        }
        store.addToGroup("g1", "dave")
        assertEquals(StoreAndForwardManager.GROUP_INVITE_BURST_LIMIT, store.pendingOutboundCount())
        assertEquals(3, scheduled.size)

        // Remove & rotate moves the group to epoch 4 with one replacement packet.
        store.removeAndRotateInvoker = { _, _ ->
            epoch = 4
            """{"invite_packets_hex":["bb01"],"unreachable":[]}"""
        }
        store.removeAndRotate("g1", "bob")

        // Pending paced tasks from epoch 3 run late and must be ignored.
        scheduled.forEach { it.second() }

        val queued = store.getOutboundPacketsForPeer("AA:BB:CC:DD:EE:FF")
        assertEquals(1, queued.size)
        assertTrue(queued[0].contentEquals(byteArrayOf(0xbb.toByte(), 0x01)))
    }

    @Test
    fun `addToGroup on existing member does not replace other pending invites`() {
        store.groupsJsonInvoker = { groupsJsonFor(epoch = 2, members = listOf("admin", "bob", "carol")) }
        store.groupEpochStatusInvoker = {
            statusJsonFor(
                epoch = 2,
                members = listOf(Triple("bob", 1, "Queued"), Triple("carol", 1, "Queued"))
            )
        }
        store.syncGroups()

        store.resendGroupUpdatesInvoker = {
            """{"invite_packets_hex":["0101","0202"],"unreachable":[]}"""
        }
        store.resendGroupUpdates("g1")
        assertEquals(2, store.pendingOutboundCount())

        // Re-adding existing member `bob` keeps epoch 2 and must not drop `carol`'s invite.
        store.addToGroupInvoker = { _, _ ->
            """{"invite_packets_hex":["0303"],"unreachable":[]}"""
        }
        store.addToGroup("g1", "bob")
        assertEquals(3, store.pendingOutboundCount())
    }

    @Test
    fun `all members acknowledged drops pending group invites and cancels paced tasks`() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        store.groupInviteScheduler = { delay, task -> scheduled += delay to task }

        val packets = (1..12).joinToString(",") { "\"cc%02x\"".format(it) }
        store.addToGroupInvoker = { _, _ ->
            """{"invite_packets_hex":[$packets],"unreachable":[]}"""
        }
        store.addToGroup("g1", "carol")
        assertEquals(10, store.pendingOutboundCount())
        assertEquals(2, scheduled.size)

        store.groupEpochStatusInvoker = {
            statusJsonFor(
                epoch = 2,
                members = listOf(
                    Triple("bob", 2, "Acknowledged"),
                    Triple("carol", 2, "Acknowledged")
                )
            )
        }
        store.processIncomingInvoker = {
            """
            {
                "packet_type": "Ack",
                "sender_id": "carol",
                "msg_id": "epoch_ack_final",
                "timestamp": 1700000010,
                "ttl": 7,
                "addressed_to_us": true,
                "group_epoch_ack": { "group_id": "g1", "member_id": "carol", "epoch": 2 }
            }
            """.trimIndent()
        }
        store.processIncomingPacket(byteArrayOf(77))

        scheduled.forEach { it.second() }
        assertEquals(0, store.pendingOutboundCount())
    }

    @Test
    fun `startup resend rebuilds invites for queued admin groups without any UI`() {
        StoreAndForwardManager.resetForTesting()
        val callerThread = Thread.currentThread()
        val resendThread = AtomicReference<Thread?>(null)
        val resendInvoked = CountDownLatch(1)
        val resendCalls = AtomicInteger(0)
        StoreAndForwardManager.defaultGroupsJsonInvoker = { groupsJsonFor(epoch = 2) }
        StoreAndForwardManager.defaultGroupEpochStatusInvoker = {
            statusJsonFor(
                epoch = 2,
                members = listOf(Triple("bob", 1, "Queued"), Triple("carol", 2, "Acknowledged"))
            )
        }
        StoreAndForwardManager.defaultResendGroupUpdatesInvoker = {
            resendThread.set(Thread.currentThread())
            resendCalls.incrementAndGet()
            resendInvoked.countDown()
            """{"invite_packets_hex":["f00d"],"unreachable":[]}"""
        }

        val restarted = StoreAndForwardManager.getInstance(context)
        try {
            assertTrue(
                "Startup resend should run off the caller thread",
                resendInvoked.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "Startup resend must not block the caller thread",
                resendThread.get() != null && resendThread.get() != callerThread
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while (restarted.pendingOutboundCount() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, resendCalls.get())
            assertEquals(1, restarted.pendingOutboundCount())
        } finally {
            restarted.panicWipe()
        }
    }

    @Test
    fun `malformed rekey JSON queues zero packets`() {
        store.addToGroupInvoker = { _, _ ->
            """{"invite_packets_hex":["0102","ZZ"],"unreachable":[]}"""
        }

        assertNull(store.addToGroup("g1", "carol"))
        assertEquals(0, store.pendingOutboundCount())
    }
}
