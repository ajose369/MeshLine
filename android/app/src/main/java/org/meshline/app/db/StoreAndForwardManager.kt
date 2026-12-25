package org.meshline.app.db

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.meshline.app.bridge.MeshCoreBridge
import org.meshline.app.security.SecureStateStore
import org.meshline.app.ui.radar.PeerObservation
import org.meshline.app.ui.radar.RadarProjection

enum class PeerReachability {
    DIRECT,
    RELAYED
}

/** A peer this device has actually heard from. */
data class PeerNodeEntity(
    val nodeId: String,
    val displayName: String,
    val rssiDbm: Int? = null,
    val lastSeenMillis: Long,
    val transport: String,
    val hasSecureSession: Boolean = false,
    /**
     * True once the user has compared safety numbers with this peer in person.
     * An encrypted session proves the key is consistent; only this proves the
     * person holding it is who you think.
     */
    val isVerified: Boolean = false,
    val reachability: PeerReachability = PeerReachability.RELAYED,
    val hopCount: Int? = null,
    val lastDirectMillis: Long? = null
) {
    val isDirect: Boolean get() = reachability == PeerReachability.DIRECT
}

/** The outcome of a membership change, for a UI that must not overstate it. */
data class GroupRekeyReport(
    /** Invite packets queued into custody; does not prove any member holds the key. */
    val invitesSent: Int,
    /** Members with no pairwise session, for whom no update packet could be built. */
    val unreachable: List<String>
) {
    /** True only when a packet was queued for every remaining member (still unconfirmed). */
    val isComplete: Boolean get() = unreachable.isEmpty()
}

/** A group member's standing on the current key epoch, as reported by the core. */
enum class MemberEpochState {
    ACKNOWLEDGED,
    QUEUED,
    NOT_SENT;

    companion object {
        fun fromWire(raw: String): MemberEpochState = when (raw) {
            "Acknowledged" -> ACKNOWLEDGED
            "Queued" -> QUEUED
            else -> NOT_SENT
        }
    }
}

/** Per-member epoch acknowledgement state for an admin-owned group. */
data class MemberEpochStatus(
    val memberId: String,
    val ackedEpoch: Int?,
    val state: MemberEpochState
)

/** Admin-only snapshot of who has confirmed the group's current key epoch. */
data class GroupEpochStatus(
    val groupId: String,
    val epoch: Int,
    val members: List<MemberEpochStatus>
) {
    fun statusFor(memberId: String): MemberEpochStatus? =
        members.firstOrNull { it.memberId == memberId }

    val pendingCount: Int
        get() = members.count { it.state != MemberEpochState.ACKNOWLEDGED }

    val hasQueued: Boolean
        get() = members.any { it.state == MemberEpochState.QUEUED }
}

/** Separate custody pools so transit traffic and group invites cannot evict user SOS/chat. */
enum class CustodyClass {
    TRANSIT,
    ORIGINATED,
    GROUP_INVITE
}

/**
 * A packet retained in local custody for store-and-forward mesh propagation.
 *
 * Packets stay in local custody independently of individual BLE connections.
 * Bounded fan-out ensures each connected neighbour receives the packet once,
 * while preventing packets from being handed back to the neighbour that supplied them.
 */
data class CustodyPacket(
    val packetId: String,
    val bytes: ByteArray,
    val sourceAddress: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val originated: Boolean = false,
    val expiryMillis: Long? = if (originated) null else createdAtMillis + StoreAndForwardManager.DEFAULT_CUSTODY_TTL_MILLIS,
    val localMsgId: String? = null,
    val deliveredPeers: MutableSet<String> = Collections.synchronizedSet(mutableSetOf<String>()),
    val custodyClass: CustodyClass = if (originated) CustodyClass.ORIGINATED else CustodyClass.TRANSIT,
    val groupInviteGroupId: String? = null,
    val groupInviteGeneration: Int? = null
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        expiryMillis != null && nowMillis >= expiryMillis

    fun isEligibleForPeer(peerAddress: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (isExpired(nowMillis)) return false
        val normalized = peerAddress.uppercase()
        if (sourceAddress != null && sourceAddress.uppercase() == normalized) return false
        return !deliveredPeers.any { it.uppercase() == normalized }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CustodyPacket) return false
        return packetId == other.packetId
    }

    override fun hashCode(): Int = packetId.hashCode()
}

internal fun packetHash(bytes: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    val digest = md.digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * Custody store for messages, pins, and peers.
 *
 * Everything in here originates from a packet the native core has already
 * authenticated, or from the local user. Nothing is seeded, invented, or
 * simulated: an emergency app that displays imaginary nearby responders or
 * fabricated shelter locations is actively harmful, so the stores start empty
 * and stay empty until real traffic arrives.
 */
class StoreAndForwardManager private constructor(private val context: Context) {

    private val messageStore = ConcurrentHashMap<String, MessageEntity>()
    private val sosStore = ConcurrentHashMap<String, SosAlertEntity>()
    private val pinStore = ConcurrentHashMap<String, ResourcePinEntity>()
    private val peerStore = ConcurrentHashMap<String, PeerNodeEntity>()
    private val groupStore = ConcurrentHashMap<String, GroupEntity>()
    private val groupEpochStatusStore = ConcurrentHashMap<String, GroupEpochStatus>()
    private val groupInviteGenerations = ConcurrentHashMap<String, AtomicInteger>()
    private val lastGroupResendMillis = ConcurrentHashMap<String, Long>()
    private val groupRetryAttempts = ConcurrentHashMap<String, Int>()
    private val custodyStore = ConcurrentHashMap<String, CustodyPacket>()
    private val custodyOrder = ConcurrentLinkedQueue<String>()
    private val custodyLock = Any()
    private val wipeGeneration = AtomicInteger(0)
    private val pendingRetryFuture = AtomicReference<ScheduledFuture<*>?>(null)

    private val _messagesFlow = MutableStateFlow<List<MessageEntity>>(emptyList())
    val messagesFlow: StateFlow<List<MessageEntity>> = _messagesFlow.asStateFlow()

    private val _sosAlertsFlow = MutableStateFlow<List<SosAlertEntity>>(emptyList())
    val sosAlertsFlow: StateFlow<List<SosAlertEntity>> = _sosAlertsFlow.asStateFlow()

    private val _pinsFlow = MutableStateFlow<List<ResourcePinEntity>>(emptyList())
    val pinsFlow: StateFlow<List<ResourcePinEntity>> = _pinsFlow.asStateFlow()

    private val _peersFlow = MutableStateFlow<List<PeerNodeEntity>>(emptyList())
    val peersFlow: StateFlow<List<PeerNodeEntity>> = _peersFlow.asStateFlow()

    private val _transportActiveFlow = MutableStateFlow(false)
    val transportActiveFlow: StateFlow<Boolean> = _transportActiveFlow.asStateFlow()

    fun setTransportActive(active: Boolean) {
        _transportActiveFlow.value = active
    }

    private val _groupsFlow = MutableStateFlow<List<GroupEntity>>(emptyList())
    val groupsFlow: StateFlow<List<GroupEntity>> = _groupsFlow.asStateFlow()

    private val _groupEpochStatusesFlow = MutableStateFlow<Map<String, GroupEpochStatus>>(emptyMap())
    val groupEpochStatusesFlow: StateFlow<Map<String, GroupEpochStatus>> =
        _groupEpochStatusesFlow.asStateFlow()

    /**
     * Persistence runs off the caller's thread. Writing the message history
     * involves an AES operation and a file rewrite, and doing that inline would
     * put disk I/O on whichever thread happened to receive a packet.
     */
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mesh-persist").apply { isDaemon = true }
    }
    private val paceExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mesh-group-pace").apply { isDaemon = true }
    }
    private val persistPending = AtomicBoolean(false)

    // Initialised before `init` because `syncGroups()` reads `groupsJsonInvoker`.
    internal var createSosPacketInvoker: (String, Double?, Double?, Float?) -> MeshCoreBridge.CreatedPacket? =
        MeshCoreBridge::createSosPacket
    internal var createChatPacketInvoker: (String, String) -> MeshCoreBridge.CreatedPacket? =
        MeshCoreBridge::createChatPacket
    internal var createGroupChatPacketInvoker: (String, String) -> MeshCoreBridge.CreatedPacket? =
        MeshCoreBridge::createGroupChatPacket
    internal var processIncomingInvoker: (ByteArray) -> String? =
        MeshCoreBridge::processIncoming
    internal var addToGroupInvoker: (String, String) -> String? =
        MeshCoreBridge::addToGroup
    internal var resendGroupUpdatesInvoker: (String) -> String? =
        defaultResendGroupUpdatesInvoker
    internal var removeAndRotateInvoker: (String, String) -> String? =
        MeshCoreBridge::removeAndRotate
    internal var rekeyGroupInvoker: (String) -> String? =
        MeshCoreBridge::rekeyGroup
    internal var groupEpochStatusInvoker: (String) -> String? =
        defaultGroupEpochStatusInvoker
    internal var hasSessionInvoker: (String) -> Boolean =
        MeshCoreBridge::hasSession
    internal var groupsJsonInvoker: () -> String? =
        defaultGroupsJsonInvoker
    internal var groupInviteScheduler: (delayMillis: Long, task: () -> Unit) -> Unit =
        { delayMillis, task ->
            try {
                paceExecutor.schedule(task, delayMillis, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule paced group invite.", e)
            }
        }
    internal var groupRetryScheduler: (delayMillis: Long, task: () -> Unit) -> ScheduledFuture<*>? =
        { delayMillis, task ->
            try {
                paceExecutor.schedule(task, delayMillis, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule group retry timer.", e)
                null
            }
        }
    @androidx.annotation.VisibleForTesting
    internal var onPersistScheduled: (() -> Unit)? = null

    init {
        // Whatever the core restored is authoritative for groups and sessions;
        // the message history is ours.
        messageStore.putAll(EncryptedMessageStore.load(context).associateBy { it.msgId })
        publishMessages()
        syncGroups()
        resendQueuedGroupsOnStartup()
    }

    companion object {
        private const val TAG = "MeshStore"

        /** Peers unheard from for this long stop being shown as in range. */
        private const val PEER_STALE_MILLIS = 5 * 60 * 1000L

        /** Default custody time-to-live for transit packets held for mesh propagation (10 minutes). */
        const val DEFAULT_CUSTODY_TTL_MILLIS = 10 * 60 * 1000L

        /** Maximum number of transit (non-originated) packets retained in custody. */
        const val MAX_CUSTODY_PACKETS = 256

        /**
         * Maximum number of device-originated packets retained in custody.
         * Tracked separately so relayed traffic and group invites can never evict the user's own SOS or chat.
         */
        const val MAX_ORIGINATED_CUSTODY_PACKETS = 256

        /** Separate cap for group epoch invites so resends never crowd out SOS or chat. */
        const val MAX_GROUP_INVITE_CUSTODY_PACKETS = 256

        /** Relays allow a burst of 10 packets per sender before enforcing 2 packets/sec. */
        const val GROUP_INVITE_BURST_LIMIT = 10

        /** Safe spacing beyond 10 packets (just under 2 packets/sec). */
        const val GROUP_INVITE_PACE_MILLIS = 550L

        /** Base gap between automatic retries of queued group key updates (5 min, exponential backoff). */
        const val GROUP_UPDATE_RETRY_INTERVAL_MILLIS = 5 * 60_000L

        /** Upper cap for automatic group key update retry backoff (30 min). */
        const val MAX_GROUP_UPDATE_RETRY_INTERVAL_MILLIS = 30 * 60_000L

        @androidx.annotation.VisibleForTesting
        internal var defaultGroupsJsonInvoker: () -> String? = MeshCoreBridge::groupsJson

        @androidx.annotation.VisibleForTesting
        internal var defaultGroupEpochStatusInvoker: (String) -> String? = MeshCoreBridge::groupEpochStatusJson

        @androidx.annotation.VisibleForTesting
        internal var defaultResendGroupUpdatesInvoker: (String) -> String? = MeshCoreBridge::resendGroupUpdates

        @Volatile
        private var INSTANCE: StoreAndForwardManager? = null

        fun getInstance(context: Context): StoreAndForwardManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: StoreAndForwardManager(context.applicationContext)
                    .also { INSTANCE = it }
            }

        @androidx.annotation.VisibleForTesting
        fun resetForTesting() {
            INSTANCE?.pendingRetryFuture?.getAndSet(null)?.cancel(false)
            INSTANCE = null
        }

        @androidx.annotation.VisibleForTesting
        fun resetBridgeHooksForTesting() {
            defaultGroupsJsonInvoker = MeshCoreBridge::groupsJson
            defaultGroupEpochStatusInvoker = MeshCoreBridge::groupEpochStatusJson
            defaultResendGroupUpdatesInvoker = MeshCoreBridge::resendGroupUpdates
        }
    }

    // -----------------------------------------------------------------------
    // Outbound
    // -----------------------------------------------------------------------

    /**
     * Builds, records, and queues a public SOS.
     * Returns false when the core is unavailable, in which case nothing is
     * queued and the caller must tell the user the SOS did not send.
     */
    /** Nulls mean the device had no fix; the packet then carries no location. */
    fun sendSos(
        text: String,
        latitude: Double? = null,
        longitude: Double? = null,
        accuracyMeters: Float? = null,
    ): Boolean {
        val created = createSosPacketInvoker(text, latitude, longitude, accuracyMeters)
        if (created == null) {
            Log.e(TAG, "SOS could not be created; mesh core unavailable.")
            recordLocalMessage(UUID.randomUUID().toString(), text, "PublicSos", MessageStatus.FAILED)
            return false
        }
        recordLocalMessage(created.msgIdHex, text, "PublicSos", MessageStatus.QUEUED)
        val hasFix = latitude != null && longitude != null && latitude.isFinite() && longitude.isFinite()
        val now = System.currentTimeMillis()
        upsertSosAlert(
            SosAlertEntity(
                msgId = created.msgIdHex,
                senderId = MessageEntity.LOCAL_SENDER,
                text = text,
                timestampMillis = now,
                receivedAtMillis = now,
                latitude = if (hasFix) latitude else null,
                longitude = if (hasFix) longitude else null,
                accuracyMeters = if (hasFix) accuracyMeters?.toInt()?.takeIf { it > 0 } else null,
                ttl = 8,
                hopsOnArrival = 0
            )
        )
        addCustodyPacket(
            packet = created.bytes,
            sourceAddress = null,
            originated = true,
            ttlMillis = null,
            localMsgId = created.msgIdHex
        )
        return true
    }

    /**
     * Builds, records, and queues an encrypted chat message.
     * Returns false when no secure session exists with the recipient; the
     * message is never downgraded to plaintext.
     */
    fun sendChat(recipientIdHex: String, text: String): Boolean {
        val created = createChatPacketInvoker(recipientIdHex, text)
        if (created == null) {
            Log.w(TAG, "Chat not sent: no secure session with $recipientIdHex.")
            recordLocalMessage(UUID.randomUUID().toString(), text, "Chat", MessageStatus.FAILED, recipientIdHex, encrypted = true)
            return false
        }
        recordLocalMessage(created.msgIdHex, text, "Chat", MessageStatus.QUEUED, recipientIdHex, encrypted = true)
        addCustodyPacket(
            packet = created.bytes,
            sourceAddress = null,
            originated = true,
            ttlMillis = null,
            localMsgId = created.msgIdHex
        )
        return true
    }

    /** Starts a Noise handshake so chat with this peer becomes possible. */
    fun startHandshake(peerIdHex: String): Boolean {
        val packet = MeshCoreBridge.beginHandshake(peerIdHex) ?: return false
        addCustodyPacket(packet, sourceAddress = null, originated = true, ttlMillis = null)
        return true
    }

    // -----------------------------------------------------------------------
    // Out-of-band verification
    // -----------------------------------------------------------------------

    /**
     * The safety number to read out to this peer, or null when there is no
     * session to derive one from. The UI must show nothing rather than
     * improvising, because a number the two devices computed differently would
     * teach users that mismatches are normal.
     */
    fun safetyNumber(peerIdHex: String): String? = MeshCoreBridge.safetyNumber(peerIdHex)

    /** Records that the user compared safety numbers and they matched. */
    fun setPeerVerified(peerIdHex: String, verified: Boolean): Boolean {
        val ok = MeshCoreBridge.setPeerVerified(peerIdHex, verified)
        if (ok) {
            refreshPeerSessionState(peerIdHex)
            schedulePersist()
        }
        return ok
    }

    fun isPeerVerified(peerIdHex: String): Boolean = MeshCoreBridge.isPeerVerified(peerIdHex)

    // -----------------------------------------------------------------------
    // Groups
    // -----------------------------------------------------------------------

    /** Creates a private group with this device as admin. Returns its id. */
    fun createGroup(name: String): String? {
        val groupId = MeshCoreBridge.createGroup(name)
        if (groupId == null) {
            Log.e(TAG, "Group could not be created; mesh core unavailable.")
            return null
        }
        syncGroups()
        schedulePersist()
        return groupId
    }

    /**
     * Adds a peer to a group under a rotated epoch and queues an invite for
     * every member (old and new), so existing members learn about the new peer
     * and the new peer cannot read earlier traffic.
     *
     * Adding an already-present member returns a single resend for the current
     * epoch and does not cancel pending invites for other members.
     *
     * Returns null when nothing changed (not the group admin, no pairwise
     * session with the peer yet, or unable to reserve nonces durably).
     */
    fun addToGroup(groupIdHex: String, peerIdHex: String): GroupRekeyReport? {
        val wasAlreadyMember = groupStore[groupIdHex]?.members?.contains(peerIdHex) == true
        val previousEpoch = groupStore[groupIdHex]?.epoch
        return applyRekey(
            groupIdHex = groupIdHex,
            json = addToGroupInvoker(groupIdHex, peerIdHex),
            supersedeExisting = !wasAlreadyMember,
            previousEpoch = previousEpoch,
            resetBackoff = !wasAlreadyMember
        )
    }

    /**
     * Deprecated wrapper kept so any remaining caller goes through [addToGroup]
     * rather than the single-packet bridge call that left existing members stranded (H5).
     */
    @Deprecated(
        "Use addToGroup() so callers can report unreachable members honestly.",
        ReplaceWith("addToGroup(groupIdHex, peerIdHex)")
    )
    fun inviteToGroup(groupIdHex: String, peerIdHex: String): Boolean =
        addToGroup(groupIdHex, peerIdHex) != null

    /**
     * Rebuilds and queues the current epoch's invite for every member who has
     * not confirmed it yet, superseding any earlier pending batch for this group.
     */
    fun resendGroupUpdates(
        groupIdHex: String,
        resetBackoff: Boolean = true
    ): GroupRekeyReport? = applyRekey(
        groupIdHex = groupIdHex,
        json = resendGroupUpdatesInvoker(groupIdHex),
        supersedeExisting = true,
        resetBackoff = resetBackoff
    )

    /**
     * Slow-timer retry for groups with queued (unconfirmed) epoch updates.
     * Uses exponential backoff starting at [GROUP_UPDATE_RETRY_INTERVAL_MILLIS]
     * (capped at [MAX_GROUP_UPDATE_RETRY_INTERVAL_MILLIS]) so retries do not
     * flood the mesh.
     */
    fun resendQueuedGroupUpdatesIfDue(
        groupIdHex: String,
        nowMillis: Long = System.currentTimeMillis()
    ): GroupRekeyReport? {
        val status = groupEpochStatusStore[groupIdHex] ?: return null
        if (!status.hasQueued) return null
        val attempt = groupRetryAttempts[groupIdHex] ?: 0
        val interval = retryIntervalForAttempt(attempt)
        val last = lastGroupResendMillis[groupIdHex] ?: 0L
        if (last > 0L && nowMillis - last < interval) return null
        lastGroupResendMillis[groupIdHex] = nowMillis
        groupRetryAttempts[groupIdHex] = (attempt + 1).coerceAtMost(3)
        return resendGroupUpdates(groupIdHex, resetBackoff = false)
    }

    private fun retryIntervalForAttempt(attempt: Int): Long =
        (GROUP_UPDATE_RETRY_INTERVAL_MILLIS * (1L shl attempt.coerceIn(0, 3)))
            .coerceAtMost(MAX_GROUP_UPDATE_RETRY_INTERVAL_MILLIS)

    /**
     * Custody is in memory only, so after a process restart any admin group
     * whose core status is `Queued` has lost its outbound invite packets.
     * Rebuild them immediately at startup and arm the store-owned retry timer.
     */
    private fun resendQueuedGroupsOnStartup(nowMillis: Long = System.currentTimeMillis()) {
        val queuedIds = groupEpochStatusStore.values
            .filter { it.hasQueued }
            .map { it.groupId }
        for (groupId in queuedIds) {
            lastGroupResendMillis[groupId] = nowMillis
            groupRetryAttempts[groupId] = 1
            resendGroupUpdates(groupId, resetBackoff = false)
        }
        ensureGroupRetryTimerScheduled()
    }

    private fun ensureGroupRetryTimerScheduled() {
        val nextDelay = groupEpochStatusStore.values
            .filter { it.hasQueued }
            .minOfOrNull { retryIntervalForAttempt(groupRetryAttempts[it.groupId] ?: 0) }
            ?: return
        val generation = wipeGeneration.get()
        if (pendingRetryFuture.get()?.let { !it.isDone && !it.isCancelled } == true) return
        lateinit var task: () -> Unit
        task = {
            if (wipeGeneration.get() == generation) {
                pendingRetryFuture.set(null)
                val now = System.currentTimeMillis()
                val queuedIds = groupEpochStatusStore.values
                    .filter { it.hasQueued }
                    .map { it.groupId }
                for (groupId in queuedIds) {
                    resendQueuedGroupUpdatesIfDue(groupId, nowMillis = now)
                }
                ensureGroupRetryTimerScheduled()
            }
        }
        val scheduled = groupRetryScheduler(nextDelay, task)
        if (scheduled != null && !pendingRetryFuture.compareAndSet(null, scheduled)) {
            scheduled.cancel(false)
        }
    }

    /** Returns the cached admin-only epoch status for [groupIdHex], if known. */
    fun groupEpochStatus(groupIdHex: String): GroupEpochStatus? =
        groupEpochStatusStore[groupIdHex]

    /**
     * Builds, records, and queues an encrypted group message.
     * Returns false when this device holds no key for the group; the message is
     * never downgraded to plaintext.
     */
    fun sendGroupChat(groupIdHex: String, text: String): Boolean {
        val created = createGroupChatPacketInvoker(groupIdHex, text)
        if (created == null) {
            Log.w(TAG, "Group message not sent: no key for $groupIdHex.")
            recordLocalMessage(
                UUID.randomUUID().toString(),
                text,
                "GroupChat",
                MessageStatus.FAILED,
                MessageEntity.BROADCAST_RECIPIENT,
                encrypted = true,
                groupId = groupIdHex
            )
            return false
        }
        recordLocalMessage(
            created.msgIdHex,
            text,
            "GroupChat",
            MessageStatus.QUEUED,
            MessageEntity.BROADCAST_RECIPIENT,
            encrypted = true,
            groupId = groupIdHex
        )
        addCustodyPacket(
            packet = created.bytes,
            sourceAddress = null,
            originated = true,
            ttlMillis = null,
            localMsgId = created.msgIdHex
        )
        return true
    }

    /**
     * Removes a member and rotates the group key so they are sent nothing and
     * cannot read anything sent afterwards — the recovery flow for a seized or
     * compromised device.
     *
     * Supersedes any pending invite batch (including paced tasks) for the group
     * so stale invites from the previous epoch stop flooding immediately.
     */
    fun removeAndRotate(groupIdHex: String, peerIdHex: String): GroupRekeyReport? =
        applyRekey(
            groupIdHex = groupIdHex,
            json = removeAndRotateInvoker(groupIdHex, peerIdHex),
            supersedeExisting = true,
            resetBackoff = true
        )

    /** Alias for [removeAndRotate]. */
    fun removeFromGroup(groupIdHex: String, peerIdHex: String): GroupRekeyReport? =
        removeAndRotate(groupIdHex, peerIdHex)

    /**
     * Rotates a group key without changing membership. Every current member is
     * sent the new key, including any seized phone — use [removeAndRotate] instead
     * when a device may have been taken.
     */
    fun rekeyGroup(groupIdHex: String): GroupRekeyReport? =
        applyRekey(
            groupIdHex = groupIdHex,
            json = rekeyGroupInvoker(groupIdHex),
            supersedeExisting = true,
            resetBackoff = true
        )

    private fun applyRekey(
        groupIdHex: String,
        json: String?,
        supersedeExisting: Boolean,
        previousEpoch: Int? = null,
        resetBackoff: Boolean = true
    ): GroupRekeyReport? {
        if (json == null) return null
        return try {
            val obj = JSONObject(json)
            val packetsArray = obj.getJSONArray("invite_packets_hex")
            val packets = (0 until packetsArray.length())
                .map { packetsArray.getString(it).hexToBytes() }
            val unreachableArray = obj.getJSONArray("unreachable")
            val unreachable = (0 until unreachableArray.length())
                .map { unreachableArray.getString(it) }

            syncGroups()
            val afterEpoch = groupStore[groupIdHex]?.epoch
            val epochChanged = previousEpoch != null && afterEpoch != null && afterEpoch != previousEpoch
            val shouldSupersede = supersedeExisting || epochChanged
            val batchGeneration = if (shouldSupersede) {
                clearGroupInvites(groupIdHex)
            } else {
                currentGroupInviteGeneration(groupIdHex)
            }
            if (resetBackoff) {
                groupRetryAttempts.remove(groupIdHex)
                lastGroupResendMillis[groupIdHex] = System.currentTimeMillis()
            }

            val status = groupEpochStatusStore[groupIdHex]
            if (status == null || status.pendingCount > 0) {
                enqueueGroupInvitePackets(groupIdHex, batchGeneration, packets)
            }
            ensureGroupRetryTimerScheduled()
            schedulePersist()
            GroupRekeyReport(invitesSent = packets.size, unreachable = unreachable)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed rekey result from mesh core.", e)
            null
        }
    }

    private fun currentGroupInviteGeneration(groupIdHex: String): Int =
        groupInviteGenerations.computeIfAbsent(groupIdHex) { AtomicInteger(0) }.get()

    /**
     * Removes every queued group invite for [groupIdHex] and advances its
     * generation so pending paced tasks from earlier batches become no-ops.
     */
    private fun clearGroupInvites(groupIdHex: String): Int {
        val nextGeneration = groupInviteGenerations
            .computeIfAbsent(groupIdHex) { AtomicInteger(0) }
            .incrementAndGet()
        synchronized(custodyLock) {
            custodyStore.entries.removeIf {
                it.value.custodyClass == CustodyClass.GROUP_INVITE &&
                    it.value.groupInviteGroupId == groupIdHex
            }
            custodyOrder.removeIf { !custodyStore.containsKey(it) }
        }
        return nextGeneration
    }

    /**
     * Enqueues group key updates in the dedicated [CustodyClass.GROUP_INVITE] pool
     * (so invites can never evict SOS or chat), spaced past the 10-packet burst
     * and gated by both wipe generation and group invite batch generation.
     */
    private fun enqueueGroupInvitePackets(
        groupIdHex: String,
        batchGeneration: Int,
        packets: List<ByteArray>
    ) {
        val generation = wipeGeneration.get()
        packets.forEachIndexed { index, packet ->
            if (index < GROUP_INVITE_BURST_LIMIT) {
                addCustodyPacket(
                    packet = packet,
                    sourceAddress = null,
                    originated = true,
                    ttlMillis = null,
                    custodyClass = CustodyClass.GROUP_INVITE,
                    groupInviteGroupId = groupIdHex,
                    groupInviteGeneration = batchGeneration
                )
            } else {
                val delayMs = (index - GROUP_INVITE_BURST_LIMIT + 1) * GROUP_INVITE_PACE_MILLIS
                groupInviteScheduler(delayMs) {
                    if (wipeGeneration.get() == generation &&
                        currentGroupInviteGeneration(groupIdHex) == batchGeneration
                    ) {
                        addCustodyPacket(
                            packet = packet,
                            sourceAddress = null,
                            originated = true,
                            ttlMillis = null,
                            custodyClass = CustodyClass.GROUP_INVITE,
                            groupInviteGroupId = groupIdHex,
                            groupInviteGeneration = batchGeneration
                        )
                    }
                }
            }
        }
    }

    /** Leaves a group, deleting its key from this device and clearing pending invites. */
    fun leaveGroup(groupIdHex: String): Boolean {
        val left = MeshCoreBridge.leaveGroup(groupIdHex)
        if (left) {
            clearGroupInvites(groupIdHex)
            groupRetryAttempts.remove(groupIdHex)
            lastGroupResendMillis.remove(groupIdHex)
            syncGroups()
            schedulePersist()
        }
        return left
    }

    /** Re-reads the group list and admin epoch statuses from the core. */
    fun syncGroups() {
        val jsonStr = groupsJsonInvoker() ?: return
        try {
            val array = JSONArray(jsonStr)
            val seen = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val membersArray = obj.getJSONArray("members")
                val entity = GroupEntity(
                    groupId = obj.getString("group_id"),
                    name = obj.getString("name"),
                    epoch = obj.getInt("epoch"),
                    adminId = obj.getString("admin_id"),
                    isAdmin = obj.getBoolean("is_admin"),
                    members = (0 until membersArray.length()).map { membersArray.getString(it) },
                    createdAtSecs = obj.getLong("created_at")
                )
                groupStore[entity.groupId] = entity
                seen += entity.groupId
            }
            groupStore.keys.retainAll(seen)
            _groupsFlow.value = groupStore.values.sortedBy { it.name }
            syncGroupEpochStatuses()
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse groups from mesh core.", e)
        }
    }

    /** Refreshes the admin-only epoch status snapshot for one group. */
    fun syncGroupEpochStatus(groupIdHex: String): GroupEpochStatus? {
        val jsonStr = groupEpochStatusInvoker(groupIdHex)
        if (jsonStr == null) {
            if (groupEpochStatusStore.remove(groupIdHex) != null) {
                _groupEpochStatusesFlow.value = groupEpochStatusStore.toMap()
            }
            return null
        }
        return try {
            val status = parseGroupEpochStatus(jsonStr)
            groupEpochStatusStore[status.groupId] = status
            if (status.pendingCount == 0) {
                clearGroupInvites(status.groupId)
                groupRetryAttempts.remove(status.groupId)
                lastGroupResendMillis.remove(status.groupId)
            } else if (status.hasQueued) {
                ensureGroupRetryTimerScheduled()
            }
            _groupEpochStatusesFlow.value = groupEpochStatusStore.toMap()
            status
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse group epoch status from mesh core.", e)
            null
        }
    }

    /** Refreshes epoch statuses for every admin-owned group and prunes stale entries. */
    fun syncGroupEpochStatuses() {
        val adminIds = groupStore.values.filter { it.isAdmin }.map { it.groupId }.toSet()
        val removedIds = groupEpochStatusStore.keys - adminIds
        for (removedId in removedIds) {
            clearGroupInvites(removedId)
            groupRetryAttempts.remove(removedId)
            lastGroupResendMillis.remove(removedId)
        }
        groupEpochStatusStore.keys.retainAll(adminIds)
        for (groupId in adminIds) {
            val jsonStr = groupEpochStatusInvoker(groupId)
            if (jsonStr == null) {
                groupEpochStatusStore.remove(groupId)
                continue
            }
            try {
                val status = parseGroupEpochStatus(jsonStr)
                groupEpochStatusStore[status.groupId] = status
                if (status.pendingCount == 0) {
                    clearGroupInvites(status.groupId)
                    groupRetryAttempts.remove(status.groupId)
                    lastGroupResendMillis.remove(status.groupId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not parse group epoch status for $groupId.", e)
            }
        }
        _groupEpochStatusesFlow.value = groupEpochStatusStore.toMap()
        ensureGroupRetryTimerScheduled()
    }

    private fun parseGroupEpochStatus(jsonStr: String): GroupEpochStatus {
        val obj = JSONObject(jsonStr)
        val membersArray = obj.getJSONArray("members")
        val members = (0 until membersArray.length()).map { i ->
            val m = membersArray.getJSONObject(i)
            MemberEpochStatus(
                memberId = m.getString("member_id"),
                ackedEpoch = if (m.has("acked_epoch") && !m.isNull("acked_epoch")) {
                    m.getInt("acked_epoch")
                } else {
                    null
                },
                state = MemberEpochState.fromWire(m.getString("state"))
            )
        }
        return GroupEpochStatus(
            groupId = obj.getString("group_id"),
            epoch = obj.getInt("epoch"),
            members = members
        )
    }

    private fun resendPendingGroupUpdatesForMember(peerIdHex: String, includeQueued: Boolean) {
        for (group in groupStore.values) {
            if (!group.isAdmin) continue
            val status = groupEpochStatusStore[group.groupId] ?: continue
            val memberStatus = status.statusFor(peerIdHex) ?: continue
            val needsResend = memberStatus.state == MemberEpochState.NOT_SENT ||
                (includeQueued && memberStatus.state == MemberEpochState.QUEUED)
            if (needsResend) {
                resendGroupUpdates(group.groupId)
            }
        }
    }

    /** Creates and queues a signed resource pin. Returns false on failure. */
    fun createAndBroadcastPin(
        label: String,
        latitude: Float,
        longitude: Float,
        type: String,
        expiresInSecs: Long
    ): Boolean {
        val pinId = UUID.randomUUID()
        val pinIdBytes = ByteArray(16)
        ByteBuffer.wrap(pinIdBytes).apply {
            putLong(pinId.mostSignificantBits)
            putLong(pinId.leastSignificantBits)
        }

        val packet = MeshCoreBridge.createPin(
            pinIdBytes,
            pinTypeValue(type),
            latitude,
            longitude,
            label,
            expiresInSecs
        )
        if (packet == null) {
            Log.e(TAG, "Pin could not be created; mesh core unavailable.")
            return false
        }

        addCustodyPacket(packet, sourceAddress = null, originated = true, ttlMillis = null)
        syncResourcePins()
        return true
    }

    /**
     * Enqueues a packet in local custody atomically.
     *
     * Originated packets do not expire by default and are tracked against their
     * own cap so relayed transit traffic can never evict the user's own SOS or chat.
     * If a packet with identical bytes is already present, the existing record is kept.
     */
    fun addCustodyPacket(
        packet: ByteArray,
        sourceAddress: String? = null,
        originated: Boolean = false,
        ttlMillis: Long? = if (originated) null else DEFAULT_CUSTODY_TTL_MILLIS,
        localMsgId: String? = null,
        custodyClass: CustodyClass = if (originated) CustodyClass.ORIGINATED else CustodyClass.TRANSIT,
        groupInviteGroupId: String? = null,
        groupInviteGeneration: Int? = null
    ): CustodyPacket {
        val now = System.currentTimeMillis()
        val id = packetHash(packet)
        val droppedIds = mutableListOf<String>()
        val result = synchronized(custodyLock) {
            if (custodyClass == CustodyClass.GROUP_INVITE &&
                groupInviteGroupId != null &&
                groupInviteGeneration != null &&
                currentGroupInviteGeneration(groupInviteGroupId) != groupInviteGeneration
            ) {
                return@synchronized CustodyPacket(
                    packetId = id,
                    bytes = packet,
                    sourceAddress = sourceAddress,
                    createdAtMillis = now,
                    originated = originated,
                    expiryMillis = ttlMillis?.let { now + it },
                    localMsgId = localMsgId,
                    custodyClass = custodyClass,
                    groupInviteGroupId = groupInviteGroupId,
                    groupInviteGeneration = groupInviteGeneration
                )
            }
            droppedIds += pruneExpiredCustodyLocked(now)
            val existing = custodyStore[id]
            if (existing != null) {
                return@synchronized existing
            }
            evictIfAtCapLocked(custodyClass)?.let { droppedIds += it }
            val cp = CustodyPacket(
                packetId = id,
                bytes = packet,
                sourceAddress = sourceAddress,
                createdAtMillis = now,
                originated = originated,
                expiryMillis = ttlMillis?.let { now + it },
                localMsgId = localMsgId,
                custodyClass = custodyClass,
                groupInviteGroupId = groupInviteGroupId,
                groupInviteGeneration = groupInviteGeneration
            )
            custodyStore[id] = cp
            custodyOrder.add(id)
            cp
        }
        markMessagesFailed(droppedIds)
        return result
    }

    /**
     * Restores an uncompleted packet snapshot after a failed or interrupted transfer,
     * preserving its original source, expiry, origin, and delivered-peer tracking.
     * Expired packets and superseded group invites are never resurrected.
     */
    fun requeueCustodySnapshot(snapshot: CustodyPacket, nowMillis: Long = System.currentTimeMillis()) {
        val droppedIds = mutableListOf<String>()
        synchronized(custodyLock) {
            droppedIds += pruneExpiredCustodyLocked(nowMillis)
            if (snapshot.isExpired(nowMillis)) {
                snapshot.localMsgId?.let { droppedIds += it }
                return@synchronized
            }
            if (snapshot.custodyClass == CustodyClass.GROUP_INVITE &&
                snapshot.groupInviteGroupId != null &&
                snapshot.groupInviteGeneration != null &&
                currentGroupInviteGeneration(snapshot.groupInviteGroupId) != snapshot.groupInviteGeneration
            ) {
                return@synchronized
            }
            if (custodyStore.containsKey(snapshot.packetId)) {
                return@synchronized
            }
            evictIfAtCapLocked(snapshot.custodyClass)?.let { droppedIds += it }
            custodyStore[snapshot.packetId] = snapshot
            custodyOrder.add(snapshot.packetId)
        }
        markMessagesFailed(droppedIds)
    }

    /**
     * Evicts the oldest packet of the same [CustodyClass] when that pool is full.
     * Transit traffic and group invites can never displace user SOS or chat packets.
     *
     * Must be called while holding [custodyLock].
     */
    private fun evictIfAtCapLocked(custodyClass: CustodyClass): String? {
        val cap = when (custodyClass) {
            CustodyClass.TRANSIT -> MAX_CUSTODY_PACKETS
            CustodyClass.ORIGINATED -> MAX_ORIGINATED_CUSTODY_PACKETS
            CustodyClass.GROUP_INVITE -> MAX_GROUP_INVITE_CUSTODY_PACKETS
        }
        val currentCount = custodyStore.values.count { it.custodyClass == custodyClass }
        if (currentCount < cap) return null

        val iter = custodyOrder.iterator()
        while (iter.hasNext()) {
            val candidateId = iter.next()
            val candidate = custodyStore[candidateId]
            if (candidate == null) {
                iter.remove()
                continue
            }
            if (candidate.custodyClass == custodyClass) {
                iter.remove()
                custodyStore.remove(candidateId)
                return candidate.localMsgId
            }
        }
        return null
    }

    /**
     * Returns custody snapshots eligible to be transmitted to [peerAddress].
     * Excludes expired packets, packets already delivered to this peer, and packets
     * supplied by this peer (first supplier with matching address).
     */
    fun getOutboundCustodyForPeer(peerAddress: String): List<CustodyPacket> {
        val now = System.currentTimeMillis()
        val droppedIds: List<String>
        val result = mutableListOf<CustodyPacket>()
        synchronized(custodyLock) {
            droppedIds = pruneExpiredCustodyLocked(now)
            for (id in custodyOrder) {
                val cp = custodyStore[id] ?: continue
                if (cp.isEligibleForPeer(peerAddress, now)) {
                    result.add(cp)
                }
            }
        }
        markMessagesFailed(droppedIds)
        return result
    }

    /**
     * Returns all packets in custody that are eligible to be transmitted to [peerAddress].
     * Excludes expired packets, packets already delivered to this peer, and packets
     * that were originally supplied by this peer (flood fan-out without echoes).
     */
    fun getOutboundPacketsForPeer(peerAddress: String): List<ByteArray> =
        getOutboundCustodyForPeer(peerAddress).map { it.bytes }

    /**
     * Records that [peerAddress] has fully received [packet], so it is not
     * retransmitted to this peer on subsequent connections.
     */
    fun markPacketDeliveredToPeer(packet: ByteArray, peerAddress: String) {
        val id = packetHash(packet)
        val cp = custodyStore[id] ?: return
        cp.deliveredPeers.add(peerAddress.uppercase())
        cp.localMsgId?.let { markSent(it) }
    }

    fun isPacketDeliveredToPeer(packet: ByteArray, peerAddress: String): Boolean {
        val id = packetHash(packet)
        val cp = custodyStore[id] ?: return false
        return cp.deliveredPeers.any { it.equals(peerAddress, ignoreCase = true) }
    }

    fun getCustodyPacket(packet: ByteArray): CustodyPacket? {
        val id = packetHash(packet)
        return custodyStore[id]
    }

    fun pruneExpiredCustody(nowMillis: Long = System.currentTimeMillis()) {
        val droppedIds = synchronized(custodyLock) {
            pruneExpiredCustodyLocked(nowMillis)
        }
        markMessagesFailed(droppedIds)
    }

    /** Must be called while holding [custodyLock]. */
    private fun pruneExpiredCustodyLocked(nowMillis: Long): List<String> {
        val droppedIds = mutableListOf<String>()
        val it = custodyStore.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.isExpired(nowMillis)) {
                entry.value.localMsgId?.let { droppedIds += it }
                it.remove()
            }
        }
        custodyOrder.removeIf { !custodyStore.containsKey(it) }
        return droppedIds
    }

    fun clearCustody() {
        synchronized(custodyLock) {
            custodyStore.clear()
            custodyOrder.clear()
        }
    }

    /** Drains everything waiting to be transmitted. Primarily for tests. */
    fun drainOutbound(): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        val droppedIds = mutableListOf<String>()
        synchronized(custodyLock) {
            while (true) {
                val id = custodyOrder.poll() ?: break
                val cp = custodyStore.remove(id) ?: continue
                if (cp.isExpired()) {
                    cp.localMsgId?.let { droppedIds += it }
                } else {
                    packets.add(cp.bytes)
                }
            }
        }
        markMessagesFailed(droppedIds)
        return packets
    }

    fun queueRawPacket(packet: ByteArray, sourceAddress: String? = null) {
        addCustodyPacket(packet, sourceAddress = sourceAddress)
    }

    fun hasPendingOutbound(): Boolean {
        val droppedIds: List<String>
        val nonEmpty = synchronized(custodyLock) {
            droppedIds = pruneExpiredCustodyLocked(System.currentTimeMillis())
            custodyStore.isNotEmpty()
        }
        markMessagesFailed(droppedIds)
        return nonEmpty
    }

    fun hasPendingOutboundForPeer(peerAddress: String): Boolean {
        val now = System.currentTimeMillis()
        val droppedIds: List<String>
        val eligible = synchronized(custodyLock) {
            droppedIds = pruneExpiredCustodyLocked(now)
            custodyOrder.any { id ->
                val cp = custodyStore[id]
                cp != null && cp.isEligibleForPeer(peerAddress, now)
            }
        }
        markMessagesFailed(droppedIds)
        return eligible
    }

    /**
     * How many packets this device is still holding for the mesh.
     *
     * Surfaced in the UI because custody is the one thing store-and-forward asks
     * of a user: a non-zero count means their phone is carrying someone else's
     * traffic and walking away from the crowd throws it away.
     */
    fun pendingOutboundCount(): Int {
        val droppedIds: List<String>
        val count = synchronized(custodyLock) {
            droppedIds = pruneExpiredCustodyLocked(System.currentTimeMillis())
            custodyStore.size
        }
        markMessagesFailed(droppedIds)
        return count
    }

    // -----------------------------------------------------------------------
    // Inbound
    // -----------------------------------------------------------------------

    /**
     * Hands a raw frame to the native core for verification and acts on the
     * result. Frames that fail authentication are dropped silently; they are
     * noise or hostile, and either way nothing about them should reach the UI.
     */
    fun processIncomingPacket(
        rawPacket: ByteArray,
        transport: String = "Bluetooth LE",
        directLinkRssi: Int? = null,
        sourceAddress: String? = null
    ) {
        val json = processIncomingInvoker(rawPacket)
        if (json == null) {
            // Not an error worth surfacing: unverifiable traffic is expected on
            // an open radio and is simply not ours to act on.
            return
        }

        try {
            val obj = JSONObject(json)
            val packetType = obj.getString("packet_type")
            val senderId = obj.getString("sender_id")
            val msgId = obj.getString("msg_id")
            val ttl = obj.getInt("ttl")
            val timestampMillis = obj.getLong("timestamp") * 1000L
            val addressedToUs = obj.getBoolean("addressed_to_us")

            // Anything that needs to go back out.
            // Relayed packets record their source neighbor to prevent echo fan-out back to supplier.
            obj.optStringOrNull("relay_packet_hex")?.let { addCustodyPacket(it.hexToBytes(), sourceAddress = sourceAddress) }
            obj.optStringOrNull("ack_packet_hex")?.let { addCustodyPacket(it.hexToBytes(), sourceAddress = null) }
            obj.optStringOrNull("handshake_reply_hex")?.let { addCustodyPacket(it.hexToBytes(), sourceAddress = null) }

            // Classify transport hop evidence fail-closed (B-RFC-001, REVIEW H13).
            // Without explicit core confirmation via hops_on_arrival == 0, no packet
            // is treated as direct.
            val hopsOnArrival = if (obj.has("hops_on_arrival")) obj.getInt("hops_on_arrival") else null
            val isDuplicate = obj.optBoolean("is_duplicate", false)
            val classification = RadarProjection.classifyHopObservation(
                hopsOnArrival = hopsOnArrival,
                isDuplicate = isDuplicate,
                directLinkRssi = directLinkRssi
            )

            observePeer(
                nodeId = senderId,
                transport = transport,
                rssiDbm = classification.rssiDbm,
                reachability = classification.reachability,
                hopCount = classification.hopCount
            )

            when (packetType) {
                "PublicSos" -> obj.optStringOrNull("sos_text")?.let { text ->
                    upsertIncomingMessage(
                        MessageEntity(
                            msgId = msgId,
                            senderId = senderId,
                            recipientId = MessageEntity.BROADCAST_RECIPIENT,
                            payloadText = text,
                            ttl = ttl,
                            timestampMillis = timestampMillis,
                            packetType = packetType,
                            status = MessageStatus.SENT,
                            encrypted = false
                        )
                    )
                    // Store structured SOS location, uncertainty, and age (REVIEW H14 / B-110).
                    // Missing values stay null — never invent (0, 0). accuracy_meters is
                    // parsed fail-closed until B-RFC-003 adds it to ReceiveResultJson.
                    val rawLat = obj.optFiniteDoubleOrNull("latitude")
                    val rawLon = obj.optFiniteDoubleOrNull("longitude")
                    val hasFix = rawLat != null && rawLon != null
                    val rawAccuracy = if (hasFix && obj.has("accuracy_meters") && !obj.isNull("accuracy_meters")) {
                        obj.optInt("accuracy_meters", -1).takeIf { it > 0 }
                    } else {
                        null
                    }
                    recordIncomingSosAlert(
                        SosAlertEntity(
                            msgId = msgId,
                            senderId = senderId,
                            text = text,
                            timestampMillis = timestampMillis,
                            receivedAtMillis = System.currentTimeMillis(),
                            latitude = if (hasFix) rawLat else null,
                            longitude = if (hasFix) rawLon else null,
                            accuracyMeters = rawAccuracy,
                            ttl = ttl,
                            hopsOnArrival = hopsOnArrival
                        )
                    )
                }

                "Chat" -> if (addressedToUs) {
                    obj.optStringOrNull("plaintext")?.let { text ->
                        upsertIncomingMessage(
                            MessageEntity(
                                msgId = msgId,
                                senderId = senderId,
                                recipientId = MessageEntity.LOCAL_SENDER,
                                payloadText = text,
                                ttl = ttl,
                                timestampMillis = timestampMillis,
                                packetType = packetType,
                                status = MessageStatus.SENT,
                                encrypted = true
                            )
                        )
                    }
                }

                "GroupChat" -> {
                    // A group message is only readable when the core matched the
                    // packet's tag to a group we hold the key for. No plaintext
                    // means we are relaying for a group we are not in, which is
                    // normal and must leave no trace in the UI.
                    val groupId = obj.optStringOrNull("group_id")
                    val text = obj.optStringOrNull("plaintext")
                    if (groupId != null && text != null) {
                        upsertIncomingMessage(
                            MessageEntity(
                                msgId = msgId,
                                senderId = senderId,
                                recipientId = MessageEntity.BROADCAST_RECIPIENT,
                                payloadText = text,
                                ttl = ttl,
                                timestampMillis = timestampMillis,
                                packetType = packetType,
                                status = MessageStatus.SENT,
                                encrypted = true,
                                groupId = groupId
                            )
                        )
                    }
                }

                "GroupInvite" -> if (addressedToUs) {
                    // Membership changed, so the core's group list is now ahead
                    // of ours, and the new key must reach the vault.
                    syncGroups()
                    schedulePersist()
                    obj.optStringOrNull("group_event")?.let { event ->
                        Log.i(TAG, "Group membership event from $senderId: $event")
                    }
                }

                "Ack" -> if (addressedToUs) {
                    val epochAck = obj.optJSONObject("group_epoch_ack")
                    if (epochAck != null) {
                        val ackGroupId = epochAck.optStringOrNull("group_id")
                        if (ackGroupId != null) {
                            syncGroupEpochStatus(ackGroupId)
                        } else {
                            syncGroupEpochStatuses()
                        }
                        schedulePersist()
                    } else {
                        obj.optStringOrNull("acked_message_id")?.let { ackedId ->
                            markDelivered(ackedId)
                        }
                    }
                }

                "ResourcePin" -> syncResourcePins()

                "NoiseHandshake" -> {
                    val hadSession = peerStore[senderId]?.hasSecureSession == true
                    refreshPeerSessionState(senderId)
                    if (hasSessionInvoker(senderId)) {
                        resendPendingGroupUpdatesForMember(senderId, includeQueued = !hadSession)
                    }
                    // A completed handshake produced session keys worth keeping,
                    // so the next launch does not have to redo it.
                    schedulePersist()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Malformed result from mesh core.", e)
        }
    }

    // -----------------------------------------------------------------------
    // Pins
    // -----------------------------------------------------------------------

    fun syncResourcePins() {
        val jsonStr = MeshCoreBridge.activePinsJson() ?: return
        try {
            val array = JSONArray(jsonStr)
            val seen = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val entity = ResourcePinEntity(
                    pinId = obj.getString("pin_id"),
                    pinType = obj.getString("pin_type"),
                    latitude = obj.getDouble("latitude").toFloat(),
                    longitude = obj.getDouble("longitude").toFloat(),
                    label = obj.getString("label"),
                    createdAtSecs = obj.getLong("created_at"),
                    expiresAtSecs = obj.getLong("expires_at"),
                    creatorId = obj.getString("creator_id")
                )
                pinStore[entity.pinId] = entity
                seen += entity.pinId
            }
            // The core is authoritative: pins it dropped have expired.
            pinStore.keys.retainAll(seen)
            publishPins()
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse pins from mesh core.", e)
        }
    }

    fun getActiveResourcePins(): List<ResourcePinEntity> {
        syncResourcePins()
        return _pinsFlow.value
    }

    private fun publishPins() {
        val nowSecs = System.currentTimeMillis() / 1000
        _pinsFlow.value = pinStore.values
            .filterNot { it.isExpired(nowSecs) }
            .sortedByDescending { it.createdAtSecs }
    }

    // -----------------------------------------------------------------------
    // Peers
    // -----------------------------------------------------------------------

    /** Records that we heard an authenticated packet from this node. */
    fun observePeer(
        nodeId: String,
        transport: String,
        rssiDbm: Int? = null,
        reachability: PeerReachability = PeerReachability.RELAYED,
        hopCount: Int? = null
    ) {
        val existing = peerStore[nodeId]
        val observation = PeerObservation(
            nodeId = nodeId,
            transport = transport,
            rssiDbm = rssiDbm,
            reachability = reachability,
            hopCount = hopCount
        )
        val now = System.currentTimeMillis()
        val hasSession = hasSessionInvoker(nodeId)
        val isVerified = MeshCoreBridge.isPeerVerified(nodeId)

        peerStore[nodeId] = RadarProjection.mergePeerObservation(
            existing = existing,
            observation = observation,
            nowMillis = now,
            hasSession = hasSession,
            isVerified = isVerified
        )
        publishPeers()
    }

    private fun refreshPeerSessionState(nodeId: String) {
        peerStore[nodeId]?.let {
            peerStore[nodeId] = it.copy(
                hasSecureSession = hasSessionInvoker(nodeId),
                isVerified = MeshCoreBridge.isPeerVerified(nodeId)
            )
            publishPeers()
        }
    }

    fun prunePeers() {
        val now = System.currentTimeMillis()
        val cutoff = now - PEER_STALE_MILLIS
        val before = peerStore.size
        peerStore.values.removeIf { it.lastSeenMillis < cutoff }

        // Expire direct reachability for peers not heard directly within DIRECT_LINK_EXPIRY_MILLIS
        var directExpired = false
        peerStore.replaceAll { _, peer ->
            val updated = RadarProjection.recheckPeerExpiry(peer, now)
            if (updated !== peer) directExpired = true
            updated
        }

        if (peerStore.size != before || directExpired) publishPeers()
    }

    private fun publishPeers() {
        _peersFlow.value = peerStore.values.sortedByDescending { it.lastSeenMillis }
    }

    // -----------------------------------------------------------------------
    // Messages
    // -----------------------------------------------------------------------

    private fun recordLocalMessage(
        msgId: String,
        text: String,
        packetType: String,
        status: MessageStatus,
        recipientId: String = MessageEntity.BROADCAST_RECIPIENT,
        encrypted: Boolean = false,
        groupId: String? = null
    ): String {
        upsertMessage(
            MessageEntity(
                msgId = msgId,
                senderId = MessageEntity.LOCAL_SENDER,
                recipientId = recipientId,
                payloadText = text,
                ttl = 8,
                timestampMillis = System.currentTimeMillis(),
                packetType = packetType,
                status = status,
                encrypted = encrypted,
                groupId = groupId
            )
        )
        return msgId
    }

    private fun markMessagesFailed(msgIds: List<String>) {
        if (msgIds.isEmpty()) return
        var changed = false
        for (msgId in msgIds) {
            val existing = messageStore[msgId] ?: continue
            if (existing.status == MessageStatus.QUEUED) {
                Log.w(TAG, "Originated packet dropped from custody before handoff; marking message $msgId FAILED.")
                messageStore[msgId] = existing.copy(status = MessageStatus.FAILED)
                changed = true
            }
        }
        if (changed) {
            publishMessages()
            schedulePersist()
        }
    }

    private fun upsertMessage(message: MessageEntity) {
        messageStore[message.msgId] = message
        publishMessages()
        schedulePersist()
    }

    private fun upsertIncomingMessage(message: MessageEntity) {
        val existing = messageStore[message.msgId]
        if (existing != null && existing.isOutgoing) {
            // An incoming packet (relay echo or hostile injection) must never overwrite
            // our own outgoing message, change its sender, or mutate its payload/status.
            return
        }
        if (existing == null) {
            messageStore[message.msgId] = message
            publishMessages()
            schedulePersist()
        }
    }

    fun markSent(msgId: String) {
        var changed = false
        messageStore.computeIfPresent(msgId) { _, existing ->
            if (existing.status == MessageStatus.QUEUED) {
                changed = true
                existing.copy(status = MessageStatus.SENT)
            } else {
                existing
            }
        }
        if (changed) {
            publishMessages()
            schedulePersist()
        }
    }

    internal fun markDelivered(ackedMsgId: String) {
        var changed = false
        messageStore.computeIfPresent(ackedMsgId) { _, existing ->
            if (existing.status != MessageStatus.DELIVERED) {
                changed = true
                existing.copy(status = MessageStatus.DELIVERED)
            } else {
                existing
            }
        }
        if (changed) {
            publishMessages()
            schedulePersist()
        }
    }

    fun getMessage(msgId: String): MessageEntity? = messageStore[msgId]

    private fun upsertSosAlert(alert: SosAlertEntity) {
        sosStore[alert.msgId] = alert
        publishSosAlerts()
    }

    private fun recordIncomingSosAlert(alert: SosAlertEntity) {
        val existing = sosStore[alert.msgId]
        if (existing != null) return
        sosStore[alert.msgId] = alert
        publishSosAlerts()
    }

    private fun publishSosAlerts() {
        _sosAlertsFlow.value = sosStore.values.sortedByDescending { it.timestampMillis }
    }

    private fun publishMessages() {
        _messagesFlow.value = messageStore.values.sortedBy { it.timestampMillis }
    }

    // -----------------------------------------------------------------------
    // Persistence
    // -----------------------------------------------------------------------

    /**
     * Queues a write of the message history and the core's sealed state.
     *
     * Coalesced deliberately: a burst of packets should cost one write, not one
     * per packet. The flag is cleared before the work runs, so anything that
     * arrives while a write is in flight schedules another rather than being
     * folded into a write that has already read its snapshot.
     */
    private fun schedulePersist() {
        onPersistScheduled?.invoke()
        if (!persistPending.compareAndSet(false, true)) return
        try {
            persistExecutor.execute {
                persistPending.set(false)
                persistNow()
            }
        } catch (e: Exception) {
            // Executor shut down, most likely during a wipe.
            persistPending.set(false)
            Log.w(TAG, "Could not schedule a state write.", e)
        }
    }

    /**
     * Writes everything out immediately, on the calling thread. Used when the
     * app is going to the background and may not get another chance.
     */
    fun persistNow() {
        try {
            EncryptedMessageStore.save(context, messageStore.values)
            SecureStateStore.persist(context)
        } catch (e: Exception) {
            Log.e(TAG, "Could not persist state.", e)
        }
    }

    // -----------------------------------------------------------------------
    // Panic wipe
    // -----------------------------------------------------------------------

    /**
     * Destroys every session key, group key, verification, and stored message on
     * this device.
     *
     * This is what someone reaches for when their phone is about to be taken.
     * It cannot recall what has already been transmitted, and it does not hide
     * that MeshLine is installed — but it does mean the device can no longer
     * read group traffic or show what was said.
     *
     * The mesh identity is deliberately kept: it is not secret in the way the
     * rest of this is, and destroying it would also destroy every safety number
     * a contact has already verified, silently turning the user into a stranger
     * everyone would have to re-verify.
     */
    fun panicWipe() {
        wipeGeneration.incrementAndGet()
        pendingRetryFuture.getAndSet(null)?.cancel(false)
        MeshCoreBridge.wipeSecureState()

        messageStore.clear()
        sosStore.clear()
        groupStore.clear()
        groupEpochStatusStore.clear()
        groupInviteGenerations.clear()
        lastGroupResendMillis.clear()
        groupRetryAttempts.clear()
        peerStore.clear()
        clearCustody()

        EncryptedMessageStore.wipe(context)
        SecureStateStore.wipe(context)

        publishMessages()
        publishSosAlerts()
        publishPeers()
        _groupsFlow.value = emptyList()
        _groupEpochStatusesFlow.value = emptyMap()
        Log.w(TAG, "Secure state wiped on user request.")
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun pinTypeValue(type: String): Int = when (type) {
        "WaterPoint" -> 1
        "Shelter" -> 2
        "MedicalStation" -> 3
        "Hazard" -> 4
        "Roadblock" -> 5
        else -> 1
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optFiniteDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val value = optDouble(key, Double.NaN)
        return if (value.isFinite()) value else null
    }

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { i ->
            substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
}
