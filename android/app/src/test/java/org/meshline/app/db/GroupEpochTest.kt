package org.meshline.app.db

import android.content.Context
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
    fun `resendQueuedGroupUpdatesIfDue respects cooldown`() {
        store.groupsJsonInvoker = { groupsJsonFor() }
        store.groupEpochStatusInvoker = {
            statusJsonFor(members = listOf(Triple("bob", 1, "Queued")))
        }
        store.syncGroups()

        var calls = 0
        store.resendGroupUpdatesInvoker = {
            calls++
            """{"invite_packets_hex":["aa"],"unreachable":[]}"""
        }

        assertNotNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 100_000L))
        assertEquals(1, calls)
        assertNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 120_000L))
        assertEquals(1, calls)
        assertNotNull(store.resendQueuedGroupUpdatesIfDue("g1", nowMillis = 160_000L))
        assertEquals(2, calls)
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
