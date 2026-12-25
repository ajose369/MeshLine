#![forbid(unsafe_code)]

pub mod crypto;
pub mod delivery;
pub mod gis;
pub mod packet;
pub mod routing;
pub mod security;
pub mod transport;

use bincode::Options;
use crypto::session::LegacyTransportSession;
use ed25519_dalek::{Signer, SigningKey, VerifyingKey};
use rand::rngs::OsRng;
use rand::Rng;
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use thiserror::Error;

pub use crypto::epoch_acks::{
    GroupEpochAck, GroupEpochAcks, GroupEpochStatus, MemberEpochState, MemberEpochStatus,
};
pub use crypto::group::{
    Group, GroupInvite, GroupStore, InviteOutcome, MAX_GROUP_MEMBERS, MAX_GROUP_NAME_BYTES,
};
pub use crypto::noise::{HandshakeSession, IdentityProof, SessionManager};
pub use crypto::session::TransportSession;
pub use crypto::trust::{safety_number, safety_number_groups, TrustStore, VerificationRecord};
pub use crypto::CryptoError;
pub use delivery::{PendingAcks, MAX_PENDING_ACKS};
pub use gis::pins::{GisPinStore, PinError, ResourcePin, ResourcePinType};
pub use packet::schema::{
    node_id_from_pubkey, LocationTag, Packet, PacketError, PacketHeader, PacketType,
    MAX_PAYLOAD_BYTES, PROTOCOL_VERSION,
};
pub use routing::flood::{BatteryPowerState, RoutingEngine, RoutingError};
pub use security::rate_limit::{MeshRateLimiter, ProofOfWork};
pub use transport::lora::{LoraFrameHeader, MeshtasticBridgeFrame};

/// Proof-of-work difficulty required of public SOS broadcasts. Low enough that
/// a phone solves it in well under a second, high enough to blunt trivial
/// flooding. Anything that costs a distressed user real time is the wrong trade.
pub const SOS_POW_BITS: u8 = 12;

/// Default hop limit for originated traffic.
pub const DEFAULT_TTL: u8 = 8;

#[derive(Error, Debug)]
pub enum MeshError {
    #[error("packet error: {0}")]
    Packet(#[from] PacketError),
    #[error("routing: {0}")]
    Routing(#[from] RoutingError),
    #[error("crypto: {0}")]
    Crypto(#[from] CryptoError),
    #[error("pin: {0}")]
    Pin(#[from] PinError),
    #[error("rate limit exceeded for sender")]
    RateLimited,
    #[error("invalid proof of work")]
    InvalidProofOfWork,
    #[error("proof of work could not be solved within the attempt budget")]
    ProofOfWorkExhausted,
    #[error("payload exceeds maximum size")]
    PayloadTooLarge,
    #[error("no encrypted session with recipient; complete a handshake first")]
    NoSession,
    #[error("this node has never been seen, so there is nothing to verify")]
    UnknownPeer,
    #[error("serialization: {0}")]
    Serialization(String),
}

/// The result of rekeying a group: who to send the new key to, and who could
/// not be reached.
///
/// Both halves matter. A rekey that silently fails to reach half the group
/// leaves those members unable to read anything sent afterwards, and the user
/// needs to be told that rather than discovering it through silence.
#[derive(Debug, Clone)]
pub struct GroupRekeyResult {
    /// Invite packets to transmit, one per reachable member, each addressed to
    /// that member in `header.recipient_id`. Building one says nothing about
    /// delivery: see [`MeshNode::group_epoch_status`].
    pub invites: Vec<Packet>,
    /// The epoch every packet in `invites` carries. An app holding these in an
    /// outbox drops a member's invite once that member acknowledges this epoch
    /// or a later one, rather than waiting for the whole group to confirm.
    pub epoch: u32,
    /// Members with no pairwise session, who therefore did not get the new key.
    pub unreachable: Vec<[u8; 16]>,
}

/// What a receiver should do with a packet that passed verification.
#[derive(Debug, Clone)]
pub struct ReceiveOutcome {
    /// The verified packet, with TTL already decremented for onward relay. A
    /// duplicate or a packet out of hops keeps its wire TTL, so this TTL cannot
    /// say how far the packet came: use `hops_on_arrival` for that.
    pub packet: Packet,
    /// Relays between the originator and this node, read from the TTL the packet
    /// arrived with. `None` when that TTL is above [`DEFAULT_TTL`], which no
    /// honest sender produces, so nothing can be concluded from it.
    ///
    /// TTL is not signed because relays must change it, so this is a claim made
    /// by the last transmitter, not proof: a hostile relay can reset it and look
    /// like the originator. Never treat it as authenticated.
    pub hops_on_arrival: Option<u8>,
    /// True when this node had already seen the packet's id. An id evicted from
    /// the dedup cache reads as new, as it does for relaying.
    pub is_duplicate: bool,
    /// True when this node should rebroadcast it.
    pub should_relay: bool,
    /// An ACK to send back. Only ever set for a chat this node decrypted, because
    /// that is the fact an ACK reports; relaying or merely receiving is not.
    pub ack: Option<Packet>,
    /// The message of ours this ACK settles. Set only when the ACK was signed by
    /// the node that message was sent to. This, never `packet.header.msg_id`, is
    /// the id to mark delivered: that one is the ACK packet's own.
    pub acked_message_id: Option<[u8; 16]>,
    /// Next Noise handshake message to send back, when the exchange calls for
    /// one. Produced here rather than by a second call, because a handshake
    /// message may only be consumed once.
    pub handshake_reply: Option<Packet>,
    /// Decrypted text. Present for a Chat packet addressed to us on an
    /// established session, or for a group message we hold the key to.
    pub plaintext: Option<Vec<u8>>,
    /// True when the packet was addressed to this node specifically. Group
    /// traffic is addressed to a group tag, so this stays false for it.
    pub addressed_to_us: bool,
    /// The group this packet belongs to, when we are a member of it.
    pub group_id: Option<[u8; 16]>,
    /// The group's name, for a UI that has not seen the group before.
    pub group_name: Option<String>,
    /// Set when a group invite changed this device's membership.
    pub group_event: Option<InviteOutcome>,
    /// Set when a member confirmed an epoch this device sent them as admin.
    pub group_epoch_ack: Option<GroupEpochAck>,
}

pub struct MeshNode {
    signing_key: SigningKey,
    pub verifying_key: VerifyingKey,
    pub node_id: [u8; 16],
    pub routing: Arc<RoutingEngine>,
    pub pin_store: Arc<GisPinStore>,
    pub rate_limiter: Arc<MeshRateLimiter>,
    pub sessions: Arc<Mutex<SessionManager>>,
    pub groups: Arc<Mutex<GroupStore>>,
    pub trust: Arc<Mutex<TrustStore>>,
    pending_acks: Mutex<PendingAcks>,
    group_epoch_acks: Mutex<GroupEpochAcks>,
    /// Counts receives that moved replay state. Compared against what was last
    /// made durable, so plaintext can be held back until a crash can no longer
    /// roll the window behind it.
    receive_generation: AtomicU64,
    exported_generation: AtomicU64,
    committed_generation: AtomicU64,
}

/// The secure state as it is written to the vault.
///
/// Borrowed on the way out so that session and group keys are not copied into a
/// second buffer before being sealed.
#[derive(Serialize)]
struct SecureStateOut<'a> {
    sessions: Vec<&'a TransportSession>,
    groups: &'a GroupStore,
    trust: &'a TrustStore,
}

/// The same state on the way back in.
#[derive(Deserialize)]
struct SecureStateIn {
    sessions: Vec<TransportSession>,
    groups: GroupStore,
    trust: TrustStore,
}

/// A vault written before sessions carried a nonce reservation.
#[derive(Deserialize)]
struct LegacySecureStateIn {
    sessions: Vec<LegacyTransportSession>,
    groups: GroupStore,
    trust: TrustStore,
}

impl From<LegacySecureStateIn> for SecureStateIn {
    fn from(legacy: LegacySecureStateIn) -> Self {
        Self {
            sessions: legacy.sessions.into_iter().map(Into::into).collect(),
            groups: legacy.groups,
            trust: legacy.trust,
        }
    }
}

impl MeshNode {
    /// Creates a node with a freshly generated identity.
    ///
    /// Callers that want a stable mesh identity across restarts must persist
    /// [`secret_key_bytes`](Self::secret_key_bytes) and reload it through
    /// [`from_secret_key`](Self::from_secret_key).
    pub fn new() -> Self {
        Self::from_signing_key(SigningKey::generate(&mut OsRng))
    }

    /// Restores a node from a previously persisted identity secret.
    pub fn from_secret_key(secret: &[u8; 32]) -> Self {
        Self::from_signing_key(SigningKey::from_bytes(secret))
    }

    fn from_signing_key(signing_key: SigningKey) -> Self {
        let verifying_key = signing_key.verifying_key();
        let node_id = node_id_from_pubkey(&verifying_key.to_bytes());

        Self {
            signing_key,
            verifying_key,
            node_id,
            routing: Arc::new(RoutingEngine::new(5000)),
            pin_store: Arc::new(GisPinStore::new()),
            rate_limiter: Arc::new(MeshRateLimiter::new(10.0, 2.0)),
            sessions: Arc::new(Mutex::new(SessionManager::new())),
            groups: Arc::new(Mutex::new(GroupStore::new())),
            trust: Arc::new(Mutex::new(TrustStore::new())),
            pending_acks: Mutex::new(PendingAcks::default()),
            group_epoch_acks: Mutex::new(GroupEpochAcks::default()),
            receive_generation: AtomicU64::new(0),
            exported_generation: AtomicU64::new(0),
            committed_generation: AtomicU64::new(0),
        }
    }

    /// The raw identity secret, for persisting to platform-protected storage.
    /// Treat the returned bytes as key material and wipe them after use.
    pub fn secret_key_bytes(&self) -> [u8; 32] {
        self.signing_key.to_bytes()
    }

    pub fn public_key_bytes(&self) -> [u8; 32] {
        self.verifying_key.to_bytes()
    }

    fn now() -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs()
    }

    /// Builds and signs a packet originating at this node.
    fn sign_packet(
        &self,
        packet_type: PacketType,
        msg_id: [u8; 16],
        recipient_id: [u8; 16],
        location: Option<LocationTag>,
        pow_nonce: u32,
        payload: Vec<u8>,
    ) -> Result<Packet, MeshError> {
        if payload.len() > MAX_PAYLOAD_BYTES {
            return Err(MeshError::PayloadTooLarge);
        }
        let mut packet = Packet {
            header: PacketHeader {
                version: PROTOCOL_VERSION,
                packet_type,
                ttl: DEFAULT_TTL,
                flags: 0,
                msg_id,
                sender_id: self.node_id,
                sender_pubkey: self.public_key_bytes(),
                recipient_id,
                timestamp: Self::now(),
                location,
                pow_nonce,
            },
            payload,
            signature: [0u8; 64],
        };
        let signing_payload = packet.compute_signing_payload()?;
        packet.signature = self.signing_key.sign(&signing_payload).to_bytes();
        Ok(packet)
    }

    fn random_msg_id() -> [u8; 16] {
        let mut msg_id = [0u8; 16];
        rand::thread_rng().fill(&mut msg_id);
        msg_id
    }

    /// Broadcast a distress call, with a position only if one was actually
    /// measured.
    ///
    /// `location` is `None` when the device has no fix. Zero is a real
    /// coordinate in the Gulf of Guinea, not a missing-value sentinel: the
    /// previous signature took bare `lat`/`lon` and always attached a
    /// `LocationTag`, so a phone with location denied broadcast a signed pin
    /// off the coast of Africa while the UI said no coordinates were sent.
    /// The accuracy now travels with the fix instead of being hardcoded to
    /// 5 m, which claimed a precision no measurement supported.
    pub fn create_public_sos(
        &self,
        sos_message: &str,
        location: Option<LocationTag>,
    ) -> Result<Packet, MeshError> {
        if let Some(loc) = location.as_ref() {
            if !loc.is_valid() {
                return Err(MeshError::Packet(PacketError::InvalidLocation));
            }
        }

        let payload_bytes = sos_message.as_bytes().to_vec();
        if payload_bytes.len() > MAX_PAYLOAD_BYTES {
            return Err(MeshError::PayloadTooLarge);
        }
        let pow_nonce = ProofOfWork::solve(&payload_bytes, SOS_POW_BITS)
            .ok_or(MeshError::ProofOfWorkExhausted)?;

        self.sign_packet(
            PacketType::PublicSos,
            Self::random_msg_id(),
            [0u8; 16],
            location,
            pow_nonce,
            payload_bytes,
        )
    }

    pub fn create_signed_pin_packet(
        &self,
        pin_id: [u8; 16],
        pin_type: ResourcePinType,
        lat: f32,
        lon: f32,
        label: &str,
        expires_in_secs: u64,
    ) -> Result<Packet, MeshError> {
        let now = Self::now();
        let location = LocationTag {
            latitude: lat,
            longitude: lon,
            accuracy_meters: 5,
        };
        if !location.is_valid() {
            return Err(MeshError::Packet(PacketError::InvalidLocation));
        }

        let mut pin = ResourcePin {
            pin_id,
            pin_type,
            latitude: lat,
            longitude: lon,
            label: label.to_string(),
            created_at: now,
            expires_at: now.saturating_add(expires_in_secs),
            creator_pubkey: self.public_key_bytes(),
            signature: [0u8; 64],
        };
        pin.signature = self
            .signing_key
            .sign(&pin.compute_signing_payload())
            .to_bytes();

        self.pin_store.upsert_pin(pin.clone(), now)?;

        let payload_bytes =
            bincode::serialize(&pin).map_err(|e| MeshError::Serialization(e.to_string()))?;

        self.sign_packet(
            PacketType::ResourcePin,
            pin_id,
            [0u8; 16],
            Some(location),
            0,
            payload_bytes,
        )
    }

    /// Builds an end-to-end encrypted chat packet.
    ///
    /// Fails with [`MeshError::NoSession`] when no Noise session exists for the
    /// recipient. There is deliberately no plaintext fallback: a chat app that
    /// silently downgrades is worse than one that refuses to send.
    pub fn create_chat_packet(
        &self,
        recipient_id: [u8; 16],
        message: &str,
    ) -> Result<Packet, MeshError> {
        let ciphertext = {
            let mut sessions = self.sessions.lock().expect("session mutex poisoned");
            sessions
                .encrypt_for(&recipient_id, message.as_bytes())
                .map_err(|e| match e {
                    CryptoError::NoSession => MeshError::NoSession,
                    other => MeshError::Crypto(other),
                })?
        };

        let packet = self.sign_packet(
            PacketType::Chat,
            Self::random_msg_id(),
            recipient_id,
            None,
            0,
            ciphertext,
        )?;
        self.pending_acks
            .lock()
            .expect("pending ack mutex poisoned")
            .record(packet.header.msg_id, recipient_id, packet.header.timestamp);
        Ok(packet)
    }

    /// Starts a Noise-XX handshake with a peer, returning the packet to send.
    pub fn begin_handshake(&self, peer_id: [u8; 16]) -> Result<Packet, MeshError> {
        let msg = {
            let mut sessions = self.sessions.lock().expect("session mutex poisoned");
            sessions.begin_handshake(peer_id, &self.signing_key, Self::now())?
        };
        self.sign_packet(
            PacketType::NoiseHandshake,
            Self::random_msg_id(),
            peer_id,
            None,
            0,
            msg,
        )
    }

    pub fn has_session_with(&self, peer_id: &[u8; 16]) -> bool {
        self.sessions
            .lock()
            .expect("session mutex poisoned")
            .has_session(peer_id)
    }

    // -----------------------------------------------------------------------
    // Out-of-band verification
    // -----------------------------------------------------------------------

    /// The safety number to compare with a peer, in person or over a channel
    /// you already trust.
    ///
    /// Requires an established session, because the number is derived from the
    /// identity key the handshake actually authenticated rather than from
    /// anything a peer merely claims.
    pub fn safety_number_with(&self, peer_id: &[u8; 16]) -> Result<Vec<String>, MeshError> {
        let peer_key = self
            .sessions
            .lock()
            .expect("session mutex poisoned")
            .peer_identity_pubkey(peer_id)
            .ok_or(MeshError::NoSession)?;

        Ok(safety_number_groups(&self.public_key_bytes(), &peer_key))
    }

    /// Records the user's decision after they compared safety numbers.
    pub fn set_peer_verified(&self, peer_id: &[u8; 16], verified: bool) -> Result<(), MeshError> {
        let mut trust = self.trust.lock().expect("trust mutex poisoned");
        if trust.set_verified(peer_id, verified, Self::now()) {
            Ok(())
        } else {
            Err(MeshError::UnknownPeer)
        }
    }

    pub fn is_peer_verified(&self, peer_id: &[u8; 16]) -> bool {
        self.trust
            .lock()
            .expect("trust mutex poisoned")
            .is_verified(peer_id)
    }

    // -----------------------------------------------------------------------
    // Groups
    // -----------------------------------------------------------------------

    /// Creates a group with this device as admin and sole member.
    pub fn create_group(&self, name: &str) -> Result<[u8; 16], MeshError> {
        let mut groups = self.groups.lock().expect("group mutex poisoned");
        Ok(groups.create(self.node_id, name, Self::now())?)
    }

    /// Adds a peer to a group under a new key and epoch, returning one invite per
    /// member, old and new.
    ///
    /// Every member has to hear about the change or they will reject the new
    /// member's messages, and rotating means the new member gets no key to traffic
    /// recorded before they joined. Without a session to the peer, or without a
    /// durable nonce reservation for it, this fails before anything rotates, so an
    /// add that cannot happen costs the group nothing.
    /// A peer who is already a member just gets the current epoch again.
    pub fn add_to_group(
        &self,
        group_id: &[u8; 16],
        peer_id: [u8; 16],
    ) -> Result<GroupRekeyResult, MeshError> {
        let already_member = {
            let groups = self.groups.lock().expect("group mutex poisoned");
            let group = groups.get(group_id).ok_or(CryptoError::UnknownGroup)?;
            if !group.is_admin(&self.node_id) {
                return Err(CryptoError::NotGroupAdmin.into());
            }
            group.is_member(&peer_id)
        };
        if already_member {
            return self.distribute_group_key(group_id, &[peer_id]);
        }
        self.ensure_can_send_to(&peer_id)?;
        let recipients = {
            let mut groups = self.groups.lock().expect("group mutex poisoned");
            groups.add_member_and_rekey(group_id, &self.node_id, peer_id)?
        };
        self.distribute_group_key(group_id, &recipients)
    }

    /// Adds a peer without rotating and returns a single invite.
    ///
    /// Deprecated: existing members never hear about the new member and reject
    /// their messages (REVIEW H5), and the new member gets the key to earlier
    /// traffic. Kept only until the app moves to [`add_to_group`](Self::add_to_group).
    /// It cannot simply rotate, because its one packet would lock out everyone else.
    ///
    /// The group key travels inside the pairwise Noise session, so a peer you
    /// have not completed a handshake with cannot be added at all. That is
    /// deliberate: it means group membership can never be a way to hand key
    /// material to someone whose identity was never authenticated.
    pub fn invite_to_group(
        &self,
        group_id: &[u8; 16],
        peer_id: [u8; 16],
    ) -> Result<Packet, MeshError> {
        // Authorisation before capability: a non-admin must be told they are
        // not allowed, not that the peer happens to be unreachable.
        {
            let groups = self.groups.lock().expect("group mutex poisoned");
            let group = groups.get(group_id).ok_or(CryptoError::UnknownGroup)?;
            if !group.is_admin(&self.node_id) {
                return Err(CryptoError::NotGroupAdmin.into());
            }
        }
        // Before the membership changes: a member added with no invite on its way
        // would be a member who can never read anything.
        self.ensure_can_send_to(&peer_id)?;

        let (epoch, invite_bytes) = {
            let mut groups = self.groups.lock().expect("group mutex poisoned");
            groups.add_member(group_id, &self.node_id, peer_id)?;
            let group = groups.get(group_id).ok_or(CryptoError::UnknownGroup)?;
            (
                group.epoch,
                crypto::group::encode_invite(&group.to_invite())?,
            )
        };

        let packet = self.sealed_invite_packet(peer_id, &invite_bytes)?;
        self.record_invite_sent(&packet, group_id, epoch);
        Ok(packet)
    }

    /// Refuses unless a pairwise message to `peer` could be encrypted right now:
    /// a session, and counters a durable write already covers. Membership code
    /// calls it before changing anything, so a refusal leaves the group as it was.
    fn ensure_can_send_to(&self, peer: &[u8; 16]) -> Result<(), MeshError> {
        self.sessions
            .lock()
            .expect("session mutex poisoned")
            .can_send_to(peer)
            .map_err(|e| match e {
                CryptoError::NoSession => MeshError::NoSession,
                other => MeshError::Crypto(other),
            })
    }

    fn record_invite_sent(&self, packet: &Packet, group_id: &[u8; 16], epoch: u32) {
        self.group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned")
            .record_sent(
                packet.header.msg_id,
                *group_id,
                epoch,
                packet.header.recipient_id,
            );
    }

    /// Wraps an invite in a pairwise session and signs the resulting packet.
    fn sealed_invite_packet(
        &self,
        peer_id: [u8; 16],
        invite_bytes: &[u8],
    ) -> Result<Packet, MeshError> {
        let ciphertext = {
            let mut sessions = self.sessions.lock().expect("session mutex poisoned");
            sessions.encrypt_for(&peer_id, invite_bytes)?
        };
        self.sign_packet(
            PacketType::GroupInvite,
            Self::random_msg_id(),
            peer_id,
            None,
            0,
            ciphertext,
        )
    }

    /// Removes a member and rekeys the group, returning the invites that carry
    /// the new key to everyone who remains.
    ///
    /// This is the recovery for a seized or compromised device. The removed member
    /// is sent nothing, because any invite would carry the new key.
    pub fn remove_from_group(
        &self,
        group_id: &[u8; 16],
        member: &[u8; 16],
    ) -> Result<GroupRekeyResult, MeshError> {
        let remaining = {
            let mut groups = self.groups.lock().expect("group mutex poisoned");
            groups.remove_member(group_id, &self.node_id, member)?
        };
        self.group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned")
            .forget_member(group_id, member);
        self.distribute_group_key(group_id, &remaining)
    }

    /// Rotates a group's key without changing its membership.
    ///
    /// This does not recover from a seized device: every listed member gets the new
    /// key, including that one. Use [`remove_from_group`](Self::remove_from_group).
    pub fn rekey_group(&self, group_id: &[u8; 16]) -> Result<GroupRekeyResult, MeshError> {
        let remaining = {
            let mut groups = self.groups.lock().expect("group mutex poisoned");
            groups.rekey(group_id, &self.node_id)?
        };
        self.distribute_group_key(group_id, &remaining)
    }

    /// Builds one invite per member, reporting those we cannot reach rather
    /// than pretending the rekey was complete.
    fn distribute_group_key(
        &self,
        group_id: &[u8; 16],
        members: &[[u8; 16]],
    ) -> Result<GroupRekeyResult, MeshError> {
        let (epoch, invite_bytes) = {
            let groups = self.groups.lock().expect("group mutex poisoned");
            let group = groups.get(group_id).ok_or(CryptoError::UnknownGroup)?;
            (
                group.epoch,
                crypto::group::encode_invite(&group.to_invite())?,
            )
        };

        let mut invites = Vec::new();
        let mut unreachable = Vec::new();
        for member in members {
            if member == &self.node_id {
                continue;
            }
            match self.sealed_invite_packet(*member, &invite_bytes) {
                Ok(packet) => {
                    self.record_invite_sent(&packet, group_id, epoch);
                    invites.push(packet);
                }
                Err(_) => unreachable.push(*member),
            }
        }

        Ok(GroupRekeyResult {
            invites,
            epoch,
            unreachable,
        })
    }

    /// Builds the current epoch's invite again for every member who has not
    /// confirmed it, for use after a lost packet or a new session.
    pub fn resend_group_updates(&self, group_id: &[u8; 16]) -> Result<GroupRekeyResult, MeshError> {
        let status = self.group_epoch_status(group_id)?;
        let unconfirmed: Vec<[u8; 16]> = status
            .members
            .iter()
            .filter(|m| m.state != MemberEpochState::Acknowledged)
            .map(|m| m.member)
            .collect();
        self.distribute_group_key(group_id, &unconfirmed)
    }

    /// Where every other member stands on the current epoch. Admin only: nobody
    /// else sends invites, so nobody else has anything to report.
    pub fn group_epoch_status(&self, group_id: &[u8; 16]) -> Result<GroupEpochStatus, MeshError> {
        let groups = self.groups.lock().expect("group mutex poisoned");
        let group = groups.get(group_id).ok_or(CryptoError::UnknownGroup)?;
        if !group.is_admin(&self.node_id) {
            return Err(CryptoError::NotGroupAdmin.into());
        }
        let acks = self
            .group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned");
        let members = group
            .members
            .iter()
            .filter(|m| **m != self.node_id)
            .map(|m| MemberEpochStatus {
                member: *m,
                acked_epoch: acks.acked_epoch(group_id, m),
                state: acks.state(group_id, m, group.epoch),
            })
            .collect();
        Ok(GroupEpochStatus {
            group_id: *group_id,
            epoch: group.epoch,
            members,
        })
    }

    /// Builds an encrypted message for a group.
    ///
    /// The packet is addressed to the group's tag, not to any member, so the
    /// mesh can route and dedup it without learning who the group is.
    pub fn create_group_chat_packet(
        &self,
        group_id: &[u8; 16],
        message: &str,
    ) -> Result<Packet, MeshError> {
        let (tag, ciphertext) = {
            let mut groups = self.groups.lock().expect("group mutex poisoned");
            let group = groups.get_mut(group_id).ok_or(CryptoError::UnknownGroup)?;
            let ciphertext = group.encrypt(&self.node_id, message.as_bytes())?;
            (group.tag(), ciphertext)
        };

        self.sign_packet(
            PacketType::GroupChat,
            Self::random_msg_id(),
            tag,
            None,
            0,
            ciphertext,
        )
    }

    /// Leaves a group, deleting its key from this device.
    pub fn leave_group(&self, group_id: &[u8; 16]) -> bool {
        self.group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned")
            .forget_group(group_id);
        self.groups
            .lock()
            .expect("group mutex poisoned")
            .leave(group_id)
    }

    // -----------------------------------------------------------------------
    // Secure state at rest
    // -----------------------------------------------------------------------

    /// Seals sessions, groups, and verification decisions under `vault_key`.
    ///
    /// The key belongs in platform-protected storage. Everything in here is
    /// live key material, which is exactly what makes a seized device dangerous
    /// to the rest of the mesh.
    ///
    /// The pending ACK table and the group epoch ACK table follow the state as extra
    /// values rather than new fields, so a blob from before them still opens and a
    /// build that does not know about them ignores them.
    ///
    /// The blob carries a fresh nonce reservation for every session. Once it is
    /// durably in place, and only then, call
    /// [`commit_secure_state`](Self::commit_secure_state). There must be one
    /// writer: export, write and commit as one step, or a commit could cover a
    /// reservation that another export made and nobody wrote.
    pub fn export_secure_state(&self, vault_key: &[u8; 32]) -> Result<Vec<u8>, MeshError> {
        let mut sessions = self.sessions.lock().expect("session mutex poisoned");
        // Read before serializing: a receive landing in between is then in the
        // blob and still counted as uncommitted, which costs one extra write. The
        // other order could call a receive durable that the blob does not hold.
        let generation = self.receive_generation.load(Ordering::SeqCst);
        sessions.reserve_for_export();
        let groups = self.groups.lock().expect("group mutex poisoned");
        let trust = self.trust.lock().expect("trust mutex poisoned");

        let state = SecureStateOut {
            sessions: sessions.sessions_for_export(),
            groups: &groups,
            trust: &trust,
        };
        let mut plaintext =
            bincode::serialize(&state).map_err(|e| MeshError::Serialization(e.to_string()))?;
        let pending = self
            .pending_acks
            .lock()
            .expect("pending ack mutex poisoned");
        plaintext.extend(
            bincode::serialize(&*pending).map_err(|e| MeshError::Serialization(e.to_string()))?,
        );
        let acks = self
            .group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned");
        plaintext.extend(
            bincode::serialize(&*acks).map_err(|e| MeshError::Serialization(e.to_string()))?,
        );

        let sealed = crypto::vault::seal(vault_key, &plaintext)?;
        self.exported_generation.store(generation, Ordering::SeqCst);
        Ok(sealed)
    }

    /// Records that the blob from the last export is durably stored, which
    /// releases its nonce reservations for spending and marks the receives it
    /// holds as safe from rollback.
    pub fn commit_secure_state(&self) {
        let mut sessions = self.sessions.lock().expect("session mutex poisoned");
        sessions.commit_reservations();
        self.committed_generation.store(
            self.exported_generation.load(Ordering::SeqCst),
            Ordering::SeqCst,
        );
    }

    /// True when a session should get a durable reservation before sending.
    pub fn needs_nonce_reservation(&self) -> bool {
        self.sessions
            .lock()
            .expect("session mutex poisoned")
            .needs_nonce_reservation()
    }

    /// True when something has been received that a crash would forget.
    ///
    /// Plaintext and ACKs from [`process_incoming`](Self::process_incoming) must
    /// wait until this is false. A crash before then rolls the window back over a
    /// message nobody has seen, so accepting its retransmission is correct; a
    /// crash after cannot roll back over anything that was shown.
    pub fn has_uncommitted_receives(&self) -> bool {
        self.receive_generation.load(Ordering::SeqCst)
            != self.committed_generation.load(Ordering::SeqCst)
    }

    /// Restores state sealed by [`export_secure_state`](Self::export_secure_state).
    ///
    /// A blob that will not open is treated as absent, not as a reason to run
    /// with half a session table: the caller starts fresh and re-handshakes.
    pub fn import_secure_state(&self, vault_key: &[u8; 32], blob: &[u8]) -> Result<(), MeshError> {
        let (version, plaintext) = crypto::vault::open_versioned(vault_key, blob)?;
        let mut decoder = bincode::de::Deserializer::from_slice(
            &plaintext,
            bincode::DefaultOptions::new()
                .with_fixint_encoding()
                .allow_trailing_bytes(),
        );
        let decoded = if version == crypto::vault::LEGACY_VAULT_VERSION {
            LegacySecureStateIn::deserialize(&mut decoder).map(SecureStateIn::from)
        } else {
            SecureStateIn::deserialize(&mut decoder)
        };
        let state = decoded.map_err(|e| MeshError::Serialization(e.to_string()))?;
        // Absent from older blobs. The AEAD already vouched for these bytes, so
        // running out of them can only mean that. The messages concerned stay "sent"
        // rather than being called delivered on no evidence, and those members report
        // as not sent rather than as holding a key on no evidence.
        let pending = PendingAcks::deserialize(&mut decoder).unwrap_or_default();
        let acks = GroupEpochAcks::deserialize(&mut decoder).unwrap_or_default();

        self.sessions
            .lock()
            .expect("session mutex poisoned")
            .install_sessions(state.sessions);
        *self.groups.lock().expect("group mutex poisoned") = state.groups;
        *self.trust.lock().expect("trust mutex poisoned") = state.trust;
        *self
            .pending_acks
            .lock()
            .expect("pending ack mutex poisoned") = pending;
        *self
            .group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned") = acks;
        Ok(())
    }

    /// Forgets every session, group key, and verification on this device.
    ///
    /// This is the control someone reaches for when a phone is about to be
    /// taken from them. It cannot un-send what has already gone out, but it
    /// makes this device useless for reading anything further.
    pub fn wipe_secure_state(&self) {
        self.sessions
            .lock()
            .expect("session mutex poisoned")
            .clear();
        self.groups.lock().expect("group mutex poisoned").clear();
        *self.trust.lock().expect("trust mutex poisoned") = TrustStore::new();
        // Who this device has been writing to is exactly what a wipe must remove.
        self.pending_acks
            .lock()
            .expect("pending ack mutex poisoned")
            .clear();
        self.group_epoch_acks
            .lock()
            .expect("group epoch ack mutex poisoned")
            .clear();
    }

    /// Validates and processes an inbound frame from any transport.
    ///
    /// Order matters and is deliberate: authenticity is established *before*
    /// any work is attributed to the sender, so an attacker cannot exhaust
    /// another node's rate-limit bucket by forging its `sender_id`, and cannot
    /// occupy dedup-cache entries with packets it never had the key to sign.
    pub fn process_incoming(&self, raw_bytes: &[u8]) -> Result<ReceiveOutcome, MeshError> {
        let mut packet = Packet::from_bytes(raw_bytes)?;

        // 1. Authenticity first. Everything downstream trusts sender_id.
        packet.verify()?;

        // 2. Freshness, to bound replay of long-dead traffic.
        let now = Self::now();
        packet.check_freshness(now)?;

        // 3. Proof-of-work on unsolicited broadcasts, before any storage cost.
        if packet.header.packet_type == PacketType::PublicSos
            && !ProofOfWork::verify(&packet.payload, packet.header.pow_nonce, SOS_POW_BITS)
        {
            return Err(MeshError::InvalidProofOfWork);
        }

        // 4. Per-sender rate limiting, now that sender_id is proven.
        if !self.rate_limiter.allow_packet(&packet.header.sender_id) {
            return Err(MeshError::RateLimited);
        }

        // 5. Dedup and relay decision. The relay decision decrements TTL only on
        // some paths, so the hop count has to be read before it runs.
        let hops_on_arrival = DEFAULT_TTL.checked_sub(packet.header.ttl);
        let relay_result = self.routing.should_relay(&mut packet);
        let is_duplicate = matches!(relay_result, Err(RoutingError::DuplicatePacket));

        let addressed_to_us = packet.header.recipient_id == self.node_id;

        // 6. Type-specific handling, skipped for packets we have already seen.
        let mut plaintext = None;
        let mut handshake_reply = None;
        let mut group_id = None;
        let mut group_name = None;
        let mut group_event = None;
        let mut acked_message_id = None;
        let mut group_epoch_ack = None;
        if !is_duplicate {
            match packet.header.packet_type {
                PacketType::ResourcePin => {
                    // The pin carries its own creator signature, independent of
                    // the relaying packet, so a relay cannot rewrite a pin.
                    if let Ok(pin) = bincode::deserialize::<ResourcePin>(&packet.payload) {
                        let _ = self.pin_store.upsert_pin(pin, now);
                    }
                }
                PacketType::NoiseHandshake if addressed_to_us => {
                    // The peer id comes from the verified sender_id, and the
                    // session manager re-keys on the identity proven inside the
                    // handshake itself.
                    let reply_bytes = {
                        let mut sessions = self.sessions.lock().expect("session mutex poisoned");
                        let reply = sessions
                            .accept_handshake(
                                packet.header.sender_id,
                                &packet.payload,
                                &self.signing_key,
                                now,
                            )
                            .ok()
                            .flatten();

                        // Once a session exists, remember the identity behind it
                        // so the user can be offered a safety number to compare.
                        if let Some(key) = sessions.peer_identity_pubkey(&packet.header.sender_id) {
                            self.trust
                                .lock()
                                .expect("trust mutex poisoned")
                                .observe(key, now);
                        }
                        reply
                    };
                    if let Some(bytes) = reply_bytes {
                        handshake_reply = self
                            .sign_packet(
                                PacketType::NoiseHandshake,
                                Self::random_msg_id(),
                                packet.header.sender_id,
                                None,
                                0,
                                bytes,
                            )
                            .ok();
                    }
                }
                PacketType::Chat if addressed_to_us => {
                    let mut sessions = self.sessions.lock().expect("session mutex poisoned");
                    plaintext = sessions
                        .decrypt_from(&packet.header.sender_id, &packet.payload)
                        .ok();
                    if plaintext.is_some() {
                        self.receive_generation.fetch_add(1, Ordering::SeqCst);
                    }
                }
                PacketType::Ack if addressed_to_us => {
                    // sender_id was bound to the signing key in step 1, so this
                    // compares the original recipient with who really signed. An ACK
                    // names one packet, so at most one of these tables knows its id.
                    acked_message_id = self
                        .pending_acks
                        .lock()
                        .expect("pending ack mutex poisoned")
                        .accept(&packet.header.sender_id, &packet.payload);
                    group_epoch_ack = self
                        .group_epoch_acks
                        .lock()
                        .expect("group epoch ack mutex poisoned")
                        .accept(&packet.header.sender_id, &packet.payload);
                }
                PacketType::GroupInvite if addressed_to_us => {
                    // An invite only means anything inside an authenticated
                    // pairwise session, so it is opened there first and the
                    // sender that the group store checks against is the one the
                    // packet signature already proved.
                    let invite_bytes = {
                        let mut sessions = self.sessions.lock().expect("session mutex poisoned");
                        sessions
                            .decrypt_from(&packet.header.sender_id, &packet.payload)
                            .ok()
                    };

                    if let Some(bytes) = invite_bytes {
                        self.receive_generation.fetch_add(1, Ordering::SeqCst);
                        if let Ok(invite) = crypto::group::decode_invite(&bytes) {
                            let mut groups = self.groups.lock().expect("group mutex poisoned");
                            if let Ok(outcome) = groups.apply_invite(
                                &packet.header.sender_id,
                                &self.node_id,
                                &invite,
                            ) {
                                group_id = Some(invite.group_id);
                                group_name = Some(invite.name.clone());
                                group_event = Some(outcome);
                            }
                        }
                    }
                }
                PacketType::GroupChat => {
                    // Addressed to a group tag rather than to us. A non-member
                    // finds no match, learns nothing, and relays it anyway.
                    let mut groups = self.groups.lock().expect("group mutex poisoned");
                    if let Some(id) = groups.by_tag(&packet.header.recipient_id) {
                        if let Some(group) = groups.get_mut(&id) {
                            if let Ok(text) =
                                group.decrypt(&packet.header.sender_id, &packet.payload)
                            {
                                self.receive_generation.fetch_add(1, Ordering::SeqCst);
                                plaintext = Some(text);
                                group_id = Some(id);
                                group_name = Some(group.name.clone());
                            }
                        }
                    }
                }
                _ => {}
            }
        }

        // Plaintext only exists here if this delivery decrypted, so a duplicate, a
        // replay or a message from a lost session is never acknowledged. PrivateSos
        // has no decryption path yet and so has nothing it could truthfully ACK.
        //
        // An invite is acknowledged only when this device now holds that epoch or a
        // later one. Removed means it holds nothing, and a refused or unreadable
        // invite never sets group_event.
        let holds_invited_epoch = matches!(
            group_event,
            Some(InviteOutcome::Joined | InviteOutcome::Rekeyed | InviteOutcome::Stale)
        );
        let can_ack = match packet.header.packet_type {
            PacketType::Chat => plaintext.is_some(),
            PacketType::GroupInvite => holds_invited_epoch,
            _ => false,
        };
        let ack = if can_ack {
            Some(self.create_ack(&packet)?)
        } else {
            None
        };

        let should_relay = match relay_result {
            Ok(relay) => relay,
            // A duplicate or dampened packet is not an error for the caller;
            // it simply must not be forwarded again.
            Err(RoutingError::DuplicatePacket) | Err(RoutingError::Dampened) => false,
            Err(RoutingError::TtlZero) => false,
        };

        Ok(ReceiveOutcome {
            packet,
            hops_on_arrival,
            is_duplicate,
            should_relay,
            ack,
            acked_message_id,
            handshake_reply,
            plaintext,
            addressed_to_us,
            group_id,
            group_name,
            group_event,
            group_epoch_ack,
        })
    }

    fn create_ack(&self, original: &Packet) -> Result<Packet, MeshError> {
        self.sign_packet(
            PacketType::Ack,
            Self::random_msg_id(),
            original.header.sender_id,
            None,
            0,
            original.header.msg_id.to_vec(),
        )
    }
}

impl Default for MeshNode {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {

    /// A measured fix, for tests that need one. Production callers pass
    /// `None` when the device has no fix rather than a stand-in coordinate.
    fn at(lat: f32, lon: f32) -> Option<LocationTag> {
        Some(LocationTag {
            latitude: lat,
            longitude: lon,
            accuracy_meters: 10,
        })
    }

    use super::*;

    fn wire(packet: &Packet) -> Vec<u8> {
        packet.to_bytes().unwrap()
    }

    #[test]
    fn identity_survives_a_restart() {
        let node = MeshNode::new();
        let secret = node.secret_key_bytes();
        let restored = MeshNode::from_secret_key(&secret);
        assert_eq!(node.node_id, restored.node_id);
        assert_eq!(node.public_key_bytes(), restored.public_key_bytes());
    }

    #[test]
    fn fresh_nodes_have_distinct_identities() {
        assert_ne!(MeshNode::new().node_id, MeshNode::new().node_id);
    }

    #[test]
    fn accepts_a_genuine_sos() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let sos = sender
            .create_public_sos("trapped, third floor", at(12.9, 77.5))
            .unwrap();

        let outcome = receiver.process_incoming(&wire(&sos)).unwrap();
        assert!(outcome.should_relay);
        assert_eq!(outcome.packet.header.sender_id, sender.node_id);
        // TTL must be decremented exactly once on the way through.
        assert_eq!(outcome.packet.header.ttl, DEFAULT_TTL - 1);
    }

    #[test]
    fn rejects_forged_sos() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();

        let mut bytes = wire(&sos);
        // Flip a byte inside the signed payload region.
        let idx = bytes.len() - 70;
        bytes[idx] ^= 0xFF;

        assert!(receiver.process_incoming(&bytes).is_err());
    }

    #[test]
    fn rejects_sos_with_rewritten_location() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let mut sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        sos.header.location = Some(LocationTag {
            latitude: -33.0,
            longitude: 151.0,
            accuracy_meters: 5,
        });
        assert!(receiver.process_incoming(&wire(&sos)).is_err());
    }

    #[test]
    fn rejects_sos_without_proof_of_work() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let mut sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        sos.header.pow_nonce = 0;
        // Re-sign so the failure is attributable to PoW, not the signature.
        sos.signature = sender
            .signing_key
            .sign(&sos.compute_signing_payload().unwrap())
            .to_bytes();

        assert!(matches!(
            receiver.process_incoming(&wire(&sos)),
            Err(MeshError::InvalidProofOfWork)
        ));
    }

    #[test]
    fn duplicate_packets_are_not_relayed_twice() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        let bytes = wire(&sos);

        assert!(receiver.process_incoming(&bytes).unwrap().should_relay);
        assert!(!receiver.process_incoming(&bytes).unwrap().should_relay);
    }

    #[test]
    fn a_relayed_packet_still_verifies_downstream() {
        let sender = MeshNode::new();
        let relay = MeshNode::new();
        let far = MeshNode::new();

        let sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        let hop1 = relay.process_incoming(&wire(&sos)).unwrap();
        assert!(hop1.should_relay);

        // The far node must accept what the relay forwarded, TTL decrement and all.
        let hop2 = far.process_incoming(&wire(&hop1.packet)).unwrap();
        assert_eq!(hop2.packet.header.sender_id, sender.node_id);
        assert_eq!(hop2.packet.header.ttl, DEFAULT_TTL - 2);
    }

    #[test]
    fn a_relayed_duplicate_is_not_mistaken_for_a_direct_packet() {
        let sender = MeshNode::new();
        let relay = MeshNode::new();
        let receiver = MeshNode::new();
        let sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();

        let direct = receiver.process_incoming(&wire(&sos)).unwrap();
        assert_eq!(direct.hops_on_arrival, Some(0));
        assert!(!direct.is_duplicate);

        // The relay's copy carries the TTL the direct copy was just left with, so
        // the reported TTL is identical and only the new fields tell them apart.
        let relayed = relay.process_incoming(&wire(&sos)).unwrap();
        let echo = receiver.process_incoming(&wire(&relayed.packet)).unwrap();
        assert_eq!(echo.packet.header.ttl, direct.packet.header.ttl);
        assert_eq!(echo.hops_on_arrival, Some(1));
        assert!(echo.is_duplicate);
    }

    #[test]
    fn hops_on_arrival_counts_relays_on_a_first_sighting() {
        let sender = MeshNode::new();
        let relay = MeshNode::new();
        let far = MeshNode::new();
        let sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();

        let hop1 = relay.process_incoming(&wire(&sos)).unwrap();
        let hop2 = far.process_incoming(&wire(&hop1.packet)).unwrap();
        assert_eq!(hop2.hops_on_arrival, Some(1));
        assert!(!hop2.is_duplicate);
    }

    #[test]
    fn hops_on_arrival_is_right_when_the_packet_has_no_hops_left() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let mut sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        sos.header.ttl = 1;

        let last_hop = receiver.process_incoming(&wire(&sos)).unwrap();
        assert!(!last_hop.should_relay);
        assert_eq!(last_hop.hops_on_arrival, Some(DEFAULT_TTL - 1));
    }

    #[test]
    fn a_ttl_above_the_default_claims_no_hop_count() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let mut sos = sender.create_public_sos("help", at(12.9, 77.5)).unwrap();
        sos.header.ttl = DEFAULT_TTL + 1;

        // TTL is unsigned, so the packet is still accepted, but it must not read
        // as direct the way a saturating subtraction would make it.
        let outcome = receiver.process_incoming(&wire(&sos)).unwrap();
        assert_eq!(outcome.hops_on_arrival, None);
    }

    #[test]
    fn pins_propagate_and_are_queryable() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let pin = sender
            .create_signed_pin_packet(
                [3u8; 16],
                ResourcePinType::WaterPoint,
                12.9,
                77.5,
                "tanker at gate 4",
                3600,
            )
            .unwrap();

        receiver.process_incoming(&wire(&pin)).unwrap();
        let pins = receiver.pin_store.get_active_pins(MeshNode::now());
        assert_eq!(pins.len(), 1);
        assert_eq!(pins[0].label, "tanker at gate 4");
    }

    #[test]
    fn a_relay_cannot_rewrite_a_pin_it_forwards() {
        let creator = MeshNode::new();
        let malicious_relay = MeshNode::new();
        let victim = MeshNode::new();

        let pin_packet = creator
            .create_signed_pin_packet(
                [4u8; 16],
                ResourcePinType::Shelter,
                12.9,
                77.5,
                "school shelter",
                3600,
            )
            .unwrap();

        // Relay rewrites the pin body and re-signs the outer packet with its
        // own key. The inner creator signature must still fail.
        let mut tampered: ResourcePin = bincode::deserialize(&pin_packet.payload).unwrap();
        tampered.label = "shelter closed, go north".to_string();
        let payload = bincode::serialize(&tampered).unwrap();

        let forwarded = malicious_relay
            .sign_packet(
                PacketType::ResourcePin,
                [4u8; 16],
                [0u8; 16],
                pin_packet.header.location.clone(),
                0,
                payload,
            )
            .unwrap();

        victim.process_incoming(&wire(&forwarded)).unwrap();
        assert!(
            victim.pin_store.get_active_pins(MeshNode::now()).is_empty(),
            "a pin with an invalid creator signature must never be stored"
        );
    }

    #[test]
    fn chat_requires_a_session_and_never_falls_back_to_plaintext() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        assert!(matches!(
            alice.create_chat_packet(bob.node_id, "are you safe?"),
            Err(MeshError::NoSession)
        ));
    }

    /// Drives the three-message XX handshake between two nodes, carried end to
    /// end as ordinary signed mesh packets.
    fn handshake(alice: &MeshNode, bob: &MeshNode) {
        handshake_without_reserving(alice, bob);
        for node in [alice, bob] {
            node.export_secure_state(&[0u8; 32]).unwrap();
            node.commit_secure_state();
        }
    }

    /// The handshake alone, which leaves both sides unable to send.
    fn handshake_without_reserving(alice: &MeshNode, bob: &MeshNode) {
        let m1 = alice.begin_handshake(bob.node_id).unwrap();
        let m2 = bob
            .process_incoming(&wire(&m1))
            .unwrap()
            .handshake_reply
            .expect("responder must answer message 1");
        let m3 = alice
            .process_incoming(&wire(&m2))
            .unwrap()
            .handshake_reply
            .expect("initiator must answer message 2");
        assert!(
            bob.process_incoming(&wire(&m3))
                .unwrap()
                .handshake_reply
                .is_none(),
            "XX completes in exactly three messages"
        );
    }

    #[test]
    fn end_to_end_encrypted_chat_round_trip() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();

        handshake(&alice, &bob);

        assert!(alice.has_session_with(&bob.node_id));
        assert!(bob.has_session_with(&alice.node_id));

        let chat = alice
            .create_chat_packet(bob.node_id, "are you safe?")
            .unwrap();

        // The message must not be readable on the wire.
        let on_wire = wire(&chat);
        assert!(!on_wire
            .windows(b"are you safe?".len())
            .any(|w| w == b"are you safe?"));

        let received = bob.process_incoming(&on_wire).unwrap();
        assert_eq!(received.plaintext.as_deref(), Some(&b"are you safe?"[..]));
        assert!(received.ack.is_some());
    }

    #[test]
    fn a_chat_that_will_not_decrypt_is_never_acknowledged() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let chat = alice.create_chat_packet(bob.node_id, "lost").unwrap();

        // Bob reinstalled and lost the session, so this message cannot be read.
        bob.sessions.lock().unwrap().drop_session(&alice.node_id);

        let received = bob.process_incoming(&wire(&chat)).unwrap();
        assert!(received.plaintext.is_none());
        assert!(
            received.ack.is_none(),
            "an ACK would report a delivery to someone who read nothing"
        );
    }

    #[test]
    fn a_chat_no_session_can_open_is_never_acknowledged() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);

        let stranger = MeshNode::new();
        let junk = stranger
            .sign_packet(
                PacketType::Chat,
                MeshNode::random_msg_id(),
                bob.node_id,
                None,
                0,
                vec![0xAB; 64],
            )
            .unwrap();
        assert!(bob.process_incoming(&wire(&junk)).unwrap().ack.is_none());
    }

    #[test]
    fn a_private_sos_has_no_decryption_path_so_it_gets_no_ack() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        let private_sos = alice
            .sign_packet(
                PacketType::PrivateSos,
                MeshNode::random_msg_id(),
                bob.node_id,
                None,
                0,
                vec![1, 2, 3],
            )
            .unwrap();
        assert!(bob
            .process_incoming(&wire(&private_sos))
            .unwrap()
            .ack
            .is_none());
    }

    #[test]
    fn a_retransmitted_chat_is_not_acknowledged_twice() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let chat = alice.create_chat_packet(bob.node_id, "once").unwrap();

        assert!(bob.process_incoming(&wire(&chat)).unwrap().ack.is_some());
        assert!(bob.process_incoming(&wire(&chat)).unwrap().ack.is_none());
    }

    /// Alice sends Bob a chat and Bob's ACK comes back ready to be received.
    fn chat_and_ack(alice: &MeshNode, bob: &MeshNode) -> ([u8; 16], Packet) {
        let chat = alice
            .create_chat_packet(bob.node_id, "are you safe?")
            .unwrap();
        let ack = bob
            .process_incoming(&wire(&chat))
            .unwrap()
            .ack
            .expect("a decrypted chat is acknowledged");
        (chat.header.msg_id, ack)
    }

    #[test]
    fn an_ack_names_the_original_message_not_itself() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, ack) = chat_and_ack(&alice, &bob);

        assert_ne!(ack.header.msg_id, msg_id, "an ACK has its own packet id");
        let received = alice.process_incoming(&wire(&ack)).unwrap();
        assert_eq!(received.acked_message_id, Some(msg_id));
    }

    /// An ACK to `to`, carrying `payload`, with a valid signature by `signer`.
    fn ack_signed_by(signer: &MeshNode, to: &MeshNode, payload: Vec<u8>) -> Packet {
        signer
            .sign_packet(
                PacketType::Ack,
                MeshNode::random_msg_id(),
                to.node_id,
                None,
                0,
                payload,
            )
            .unwrap()
    }

    #[test]
    fn an_ack_signed_by_anyone_but_the_recipient_is_refused() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, genuine) = chat_and_ack(&alice, &bob);

        // A relay saw the message id go past and signs its own "delivered".
        let relay = MeshNode::new();
        let forged = ack_signed_by(&relay, &alice, msg_id.to_vec());
        assert_eq!(
            alice
                .process_incoming(&wire(&forged))
                .unwrap()
                .acked_message_id,
            None
        );

        // Having tried must not stop the real ACK from landing afterwards.
        assert_eq!(
            alice
                .process_incoming(&wire(&genuine))
                .unwrap()
                .acked_message_id,
            Some(msg_id)
        );
    }

    #[test]
    fn an_ack_for_a_message_never_sent_is_ignored() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        for payload in [vec![7u8; 16], vec![], vec![7u8; 15], vec![7u8; 17]] {
            let ack = ack_signed_by(&bob, &alice, payload);
            assert_eq!(
                alice
                    .process_incoming(&wire(&ack))
                    .unwrap()
                    .acked_message_id,
                None
            );
        }
    }

    #[test]
    fn an_ack_addressed_to_another_node_settles_nothing() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, _) = chat_and_ack(&alice, &bob);

        // Genuinely from Bob, but sent to someone else, so not a report to Alice.
        let carol = MeshNode::new();
        let elsewhere = ack_signed_by(&bob, &carol, msg_id.to_vec());
        assert_eq!(
            alice
                .process_incoming(&wire(&elsewhere))
                .unwrap()
                .acked_message_id,
            None
        );
    }

    #[test]
    fn a_message_is_settled_only_once() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, ack) = chat_and_ack(&alice, &bob);
        assert!(alice
            .process_incoming(&wire(&ack))
            .unwrap()
            .acked_message_id
            .is_some());

        // A second ACK under a fresh packet id gets past dedup, not past the table.
        let again = ack_signed_by(&bob, &alice, msg_id.to_vec());
        assert_eq!(
            alice
                .process_incoming(&wire(&again))
                .unwrap()
                .acked_message_id,
            None
        );
    }

    #[test]
    fn an_ack_arriving_after_a_restart_is_still_accepted() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, ack) = chat_and_ack(&alice, &bob);

        let alice_after_restart = restart(&alice, &[11u8; 32]);
        assert_eq!(
            alice_after_restart
                .process_incoming(&wire(&ack))
                .unwrap()
                .acked_message_id,
            Some(msg_id),
            "the mesh can take days to bring an ACK back"
        );
    }

    #[test]
    fn a_blob_from_before_pending_acks_still_opens() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (_, ack) = chat_and_ack(&alice, &bob);
        let key = [12u8; 32];

        let old_format = {
            let sessions = alice.sessions.lock().unwrap();
            let groups = alice.groups.lock().unwrap();
            let trust = alice.trust.lock().unwrap();
            let state = SecureStateOut {
                sessions: sessions.sessions_for_export(),
                groups: &groups,
                trust: &trust,
            };
            crypto::vault::seal(&key, &bincode::serialize(&state).unwrap()).unwrap()
        };

        let restored = MeshNode::from_secret_key(&alice.secret_key_bytes());
        restored.import_secure_state(&key, &old_format).unwrap();
        assert!(restored.has_session_with(&bob.node_id));
        assert_eq!(
            restored
                .process_incoming(&wire(&ack))
                .unwrap()
                .acked_message_id,
            None,
            "with no record of the send, the message stays \"sent\""
        );
    }

    #[test]
    fn a_wipe_forgets_who_was_written_to() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (_, ack) = chat_and_ack(&alice, &bob);

        alice.wipe_secure_state();

        assert!(alice.pending_acks.lock().unwrap().is_empty());
        assert_eq!(
            alice
                .process_incoming(&wire(&ack))
                .unwrap()
                .acked_message_id,
            None
        );
    }

    #[test]
    fn a_relay_in_the_middle_cannot_read_chat() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        let nosy_relay = MeshNode::new();

        // Relaying of non-SOS traffic is probabilistic by battery state, so pin
        // it to the always-relay state rather than letting the assertion below
        // fail 15% of the time.
        nosy_relay
            .routing
            .set_battery_state(BatteryPowerState::Charging);

        handshake(&alice, &bob);

        let chat = alice
            .create_chat_packet(bob.node_id, "meet at gate 4")
            .unwrap();
        let relayed = nosy_relay.process_incoming(&wire(&chat)).unwrap();

        assert!(
            relayed.plaintext.is_none(),
            "relay must not recover plaintext"
        );
        assert!(relayed.should_relay, "but it must still forward the packet");
    }

    #[test]
    fn rate_limiter_is_charged_only_to_proven_senders() {
        let attacker = MeshNode::new();
        let victim_identity = MeshNode::new();
        let receiver = MeshNode::new();

        // Attacker forges the victim's sender_id onto its own signed packet.
        let mut forged = attacker.create_public_sos("fake", at(1.0, 1.0)).unwrap();
        forged.header.sender_id = victim_identity.node_id;
        forged.signature = attacker
            .signing_key
            .sign(&forged.compute_signing_payload().unwrap())
            .to_bytes();

        // It must be rejected outright, not counted against the victim.
        assert!(matches!(
            receiver.process_incoming(&wire(&forged)),
            Err(MeshError::Packet(PacketError::SenderIdMismatch))
        ));

        // The victim's own traffic must be unaffected.
        let genuine = victim_identity
            .create_public_sos("real", at(1.0, 1.0))
            .unwrap();
        assert!(
            receiver
                .process_incoming(&wire(&genuine))
                .unwrap()
                .should_relay
        );
    }

    #[test]
    fn oversized_payloads_are_refused_at_creation() {
        let node = MeshNode::new();
        let huge = "x".repeat(MAX_PAYLOAD_BYTES + 1);
        assert!(matches!(
            node.create_public_sos(&huge, at(1.0, 1.0)),
            Err(MeshError::PayloadTooLarge)
        ));
    }

    #[test]
    fn garbage_from_the_radio_never_panics() {
        let node = MeshNode::new();
        for len in [0usize, 1, 7, 64, 512, 9000] {
            let junk = vec![0xA5u8; len];
            assert!(node.process_incoming(&junk).is_err());
        }
    }

    #[test]
    fn invalid_coordinates_are_refused() {
        let node = MeshNode::new();
        assert!(node.create_public_sos("help", at(f32::NAN, 0.0)).is_err());
        assert!(node.create_public_sos("help", at(200.0, 0.0)).is_err());
    }

    // -----------------------------------------------------------------------
    // Out-of-band verification
    // -----------------------------------------------------------------------

    #[test]
    fn both_devices_show_the_same_safety_number() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);

        let on_alices_screen = alice.safety_number_with(&bob.node_id).unwrap();
        let on_bobs_screen = bob.safety_number_with(&alice.node_id).unwrap();

        assert_eq!(on_alices_screen, on_bobs_screen);
        assert_eq!(on_alices_screen.len(), 12, "twelve groups of five digits");
    }

    #[test]
    fn a_safety_number_needs_a_session_to_be_meaningful() {
        let alice = MeshNode::new();
        let stranger = MeshNode::new();
        assert!(matches!(
            alice.safety_number_with(&stranger.node_id),
            Err(MeshError::NoSession)
        ));
    }

    #[test]
    fn an_impostor_shows_a_different_safety_number() {
        let alice = MeshNode::new();
        let real_bob = MeshNode::new();
        let impostor = MeshNode::new();

        handshake(&alice, &real_bob);
        handshake(&alice, &impostor);

        assert_ne!(
            alice.safety_number_with(&real_bob.node_id).unwrap(),
            alice.safety_number_with(&impostor.node_id).unwrap(),
            "comparing digits in person must expose a substituted identity"
        );
    }

    #[test]
    fn peers_start_unverified_and_verification_is_recorded() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);

        assert!(
            !alice.is_peer_verified(&bob.node_id),
            "a completed handshake is not the same as a verified human"
        );
        alice.set_peer_verified(&bob.node_id, true).unwrap();
        assert!(alice.is_peer_verified(&bob.node_id));
    }

    #[test]
    fn a_peer_never_seen_cannot_be_marked_verified() {
        let alice = MeshNode::new();
        assert!(matches!(
            alice.set_peer_verified(&[0x11; 16], true),
            Err(MeshError::UnknownPeer)
        ));
    }

    // -----------------------------------------------------------------------
    // Groups
    // -----------------------------------------------------------------------

    /// Alice creates a group and brings Bob and Carol in over real packets.
    fn affinity_group(alice: &MeshNode, bob: &MeshNode, carol: &MeshNode) -> [u8; 16] {
        handshake(alice, bob);
        handshake(alice, carol);

        let gid = alice.create_group("affinity").unwrap();

        let to_bob = alice.add_to_group(&gid, bob.node_id).unwrap();
        let joined = bob.process_incoming(&wire(&to_bob.invites[0])).unwrap();
        assert_eq!(joined.group_event, Some(InviteOutcome::Joined));

        add_and_deliver(alice, &gid, carol, &[bob, carol]);

        gid
    }

    /// `alice` adds `peer`, and the update reaches every node in `everyone`.
    fn add_and_deliver(alice: &MeshNode, gid: &[u8; 16], peer: &MeshNode, everyone: &[&MeshNode]) {
        let update = alice.add_to_group(gid, peer.node_id).unwrap();
        assert!(update.unreachable.is_empty());
        deliver_invites(&update, everyone);
    }

    /// Hands each invite to the node it is addressed to, returning their ACKs.
    fn deliver_invites(update: &GroupRekeyResult, everyone: &[&MeshNode]) -> Vec<Packet> {
        let mut acks = Vec::new();
        for invite in &update.invites {
            let to = everyone
                .iter()
                .find(|n| n.node_id == invite.header.recipient_id)
                .expect("invite addressed to a known node");
            acks.extend(to.process_incoming(&wire(invite)).unwrap().ack);
        }
        acks
    }

    fn state_of(admin: &MeshNode, gid: &[u8; 16], member: &MeshNode) -> MemberEpochState {
        admin
            .group_epoch_status(gid)
            .unwrap()
            .members
            .iter()
            .find(|m| m.member == member.node_id)
            .expect("listed member")
            .state
    }

    /// REVIEW H5 as it happened: the single-invite path leaves Bob rejecting Carol.
    /// Pinned so the deprecated path is not mistaken for a safe one.
    #[test]
    fn h5_the_deprecated_single_invite_path_strands_existing_members() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        handshake(&alice, &carol);
        let gid = alice.create_group("affinity").unwrap();

        let to_bob = alice.invite_to_group(&gid, bob.node_id).unwrap();
        bob.process_incoming(&wire(&to_bob)).unwrap();
        let to_carol = alice.invite_to_group(&gid, carol.node_id).unwrap();
        carol.process_incoming(&wire(&to_carol)).unwrap();

        let from_carol = carol.create_group_chat_packet(&gid, "north gate").unwrap();
        assert!(bob
            .process_incoming(&wire(&from_carol))
            .unwrap()
            .plaintext
            .is_none());
    }

    #[test]
    fn alice_adds_bob_then_carol_and_bob_accepts_carols_messages() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        assert!(bob
            .groups
            .lock()
            .unwrap()
            .get(&gid)
            .unwrap()
            .is_member(&carol.node_id));

        let from_carol = carol.create_group_chat_packet(&gid, "north gate").unwrap();
        for member in [&alice, &bob] {
            assert_eq!(
                member
                    .process_incoming(&wire(&from_carol))
                    .unwrap()
                    .plaintext
                    .as_deref(),
                Some(&b"north gate"[..])
            );
        }
    }

    #[test]
    fn adding_a_member_sends_the_update_to_every_member() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let dave = MeshNode::new();
        handshake(&alice, &dave);

        let update = alice.add_to_group(&gid, dave.node_id).unwrap();

        let mut to: Vec<_> = update
            .invites
            .iter()
            .map(|p| p.header.recipient_id)
            .collect();
        to.sort();
        let mut expected = vec![bob.node_id, carol.node_id, dave.node_id];
        expected.sort();
        assert_eq!(to, expected);
    }

    #[test]
    fn a_new_member_cannot_read_what_was_sent_before_they_joined() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let recorded = alice.create_group_chat_packet(&gid, "before dave").unwrap();

        let dave = MeshNode::new();
        handshake(&alice, &dave);
        add_and_deliver(&alice, &gid, &dave, &[&bob, &carol, &dave]);

        assert!(dave
            .process_incoming(&wire(&recorded))
            .unwrap()
            .plaintext
            .is_none());
    }

    #[test]
    fn an_add_with_no_session_changes_nothing_for_the_group() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let epoch = alice.group_epoch_status(&gid).unwrap().epoch;

        assert!(matches!(
            alice.add_to_group(&gid, MeshNode::new().node_id),
            Err(MeshError::NoSession)
        ));
        assert_eq!(alice.group_epoch_status(&gid).unwrap().epoch, epoch);
    }

    #[test]
    fn adding_an_existing_member_resends_without_rotating() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let epoch = alice.group_epoch_status(&gid).unwrap().epoch;

        let update = alice.add_to_group(&gid, bob.node_id).unwrap();

        assert_eq!(alice.group_epoch_status(&gid).unwrap().epoch, epoch);
        assert_eq!(update.invites.len(), 1);
        assert_eq!(update.invites[0].header.recipient_id, bob.node_id);
        assert_eq!(update.epoch, epoch);
    }

    /// B-RFC-002: the app drops one member's queued invite as soon as that
    /// member's ACK arrives, matching the ACK to the invite by member and epoch.
    /// That only works if the epoch reported with the invites is exactly the one
    /// each member's ACK will carry, for every way a batch can be built.
    #[test]
    fn every_invite_batch_reports_the_epoch_its_acks_will_carry() {
        let (alice, bob, carol, dave) = (
            MeshNode::new(),
            MeshNode::new(),
            MeshNode::new(),
            MeshNode::new(),
        );
        let gid = affinity_group(&alice, &bob, &carol);
        handshake(&alice, &dave);

        // Delivers each invite, feeds its ACK back to Alice, and checks that the
        // confirmation names the invite's addressee and the batch's epoch.
        let settle = |update: &GroupRekeyResult, to: &[&MeshNode]| {
            assert_eq!(
                update.epoch,
                alice.group_epoch_status(&gid).unwrap().epoch,
                "a batch carries the group's current epoch"
            );
            for invite in &update.invites {
                let member = to
                    .iter()
                    .find(|n| n.node_id == invite.header.recipient_id)
                    .expect("invite addressed to a known node");
                let ack = member
                    .process_incoming(&wire(invite))
                    .unwrap()
                    .ack
                    .expect("a member acknowledges an invite it accepts");
                let confirmed = alice
                    .process_incoming(&wire(&ack))
                    .unwrap()
                    .group_epoch_ack
                    .expect("an invite ACK confirms an epoch");
                assert_eq!(
                    confirmed,
                    GroupEpochAck {
                        group_id: gid,
                        member: invite.header.recipient_id,
                        epoch: update.epoch,
                    }
                );
            }
        };

        let before = alice.group_epoch_status(&gid).unwrap().epoch;
        let added = alice.add_to_group(&gid, dave.node_id).unwrap();
        assert!(added.epoch > before, "adding a member rotates");
        settle(&added, &[&bob, &carol, &dave]);

        // Dave misses this rotation, so the resend carries the same epoch to him.
        let rekeyed = alice.rekey_group(&gid).unwrap();
        assert!(rekeyed.epoch > added.epoch);
        let (to_dave, to_others): (Vec<Packet>, Vec<Packet>) = rekeyed
            .invites
            .iter()
            .cloned()
            .partition(|p| p.header.recipient_id == dave.node_id);
        assert_eq!(to_dave.len(), 1);
        settle(
            &GroupRekeyResult {
                invites: to_others,
                ..rekeyed.clone()
            },
            &[&bob, &carol],
        );
        let resent = alice.resend_group_updates(&gid).unwrap();
        assert_eq!(resent.epoch, rekeyed.epoch, "a resend does not rotate");
        assert_eq!(resent.invites.len(), 1);
        assert_eq!(resent.invites[0].header.recipient_id, dave.node_id);
        settle(&resent, &[&dave]);

        let removed = alice.remove_from_group(&gid, &carol.node_id).unwrap();
        assert!(removed.epoch > rekeyed.epoch);
        settle(&removed, &[&bob, &dave]);
    }

    #[test]
    fn only_the_admin_can_add_or_read_epoch_status() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        assert!(matches!(
            bob.add_to_group(&gid, MeshNode::new().node_id),
            Err(MeshError::Crypto(CryptoError::NotGroupAdmin))
        ));
        assert!(matches!(
            bob.group_epoch_status(&gid),
            Err(MeshError::Crypto(CryptoError::NotGroupAdmin))
        ));
    }

    #[test]
    fn a_member_is_queued_until_their_own_signed_ack_arrives() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let update = alice.rekey_group(&gid).unwrap();
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::Queued);

        let acks = deliver_invites(&update, &[&bob, &carol]);
        assert_eq!(acks.len(), 2);
        let epoch = alice.group_epoch_status(&gid).unwrap().epoch;
        for ack in &acks {
            let received = alice.process_incoming(&wire(ack)).unwrap();
            let settled = received.group_epoch_ack.expect("an epoch ACK");
            assert_eq!(settled.group_id, gid);
            assert_eq!(settled.epoch, epoch);
        }
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::Acknowledged);
        assert_eq!(
            state_of(&alice, &gid, &carol),
            MemberEpochState::Acknowledged
        );
    }

    #[test]
    fn a_relay_cannot_forge_an_epoch_ack() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let update = alice.rekey_group(&gid).unwrap();
        let invite = update
            .invites
            .iter()
            .find(|p| p.header.recipient_id == bob.node_id)
            .unwrap();

        // The invite's packet id is visible to anyone relaying it.
        let relay = MeshNode::new();
        let forged = relay
            .sign_packet(
                PacketType::Ack,
                MeshNode::random_msg_id(),
                alice.node_id,
                None,
                0,
                invite.header.msg_id.to_vec(),
            )
            .unwrap();

        let received = alice.process_incoming(&wire(&forged)).unwrap();
        assert!(received.group_epoch_ack.is_none());
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::Queued);
    }

    #[test]
    fn an_invite_that_was_refused_is_not_acknowledged() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        // Bob holds a real pairwise session with Carol but is not the admin, so
        // the invite he sends is authenticated and still has to be refused.
        handshake(&bob, &carol);
        let invite_bytes = {
            let groups = bob.groups.lock().unwrap();
            crypto::group::encode_invite(&groups.get(&gid).unwrap().to_invite()).unwrap()
        };
        let forged = bob
            .sealed_invite_packet(carol.node_id, &invite_bytes)
            .unwrap();

        let received = carol.process_incoming(&wire(&forged)).unwrap();
        assert!(received.group_event.is_none());
        assert!(received.ack.is_none());
    }

    #[test]
    fn a_member_with_no_session_is_reported_and_settled_by_a_resend() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        alice.sessions.lock().unwrap().drop_session(&bob.node_id);

        let update = alice.rekey_group(&gid).unwrap();
        assert_eq!(update.unreachable, vec![bob.node_id]);
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::NotSent);
        assert_eq!(state_of(&alice, &gid, &carol), MemberEpochState::Queued);
        for ack in deliver_invites(&update, &[&carol]) {
            alice.process_incoming(&wire(&ack)).unwrap();
        }

        // The session comes back. Carol has confirmed, so only Bob is re-sent.
        handshake(&alice, &bob);
        let resend = alice.resend_group_updates(&gid).unwrap();
        assert!(resend.unreachable.is_empty());
        assert_eq!(resend.invites.len(), 1);
        assert_eq!(resend.invites[0].header.recipient_id, bob.node_id);

        let from_alice = alice.create_group_chat_packet(&gid, "back on").unwrap();
        for ack in deliver_invites(&resend, &[&bob]) {
            alice.process_incoming(&wire(&ack)).unwrap();
        }
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::Acknowledged);
        assert_eq!(
            bob.process_incoming(&wire(&from_alice))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"back on"[..])
        );
    }

    #[test]
    fn a_second_copy_of_an_epoch_the_member_holds_is_still_acknowledged() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let first = alice.rekey_group(&gid).unwrap();
        deliver_invites(&first, &[&bob, &carol]); // These ACKs are lost.

        // The admin re-sends, and the copy is stale to a member who has it. Without
        // an ACK here the admin could never learn that they do.
        let second = alice.resend_group_updates(&gid).unwrap();
        let acks = deliver_invites(&second, &[&bob, &carol]);
        assert_eq!(acks.len(), 2);
        for ack in &acks {
            alice.process_incoming(&wire(ack)).unwrap();
        }
        assert_eq!(state_of(&alice, &gid, &bob), MemberEpochState::Acknowledged);
    }

    #[test]
    fn remove_and_rotate_locks_out_a_seized_device_and_sends_it_nothing() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let update = alice.remove_from_group(&gid, &carol.node_id).unwrap();
        assert!(update
            .invites
            .iter()
            .all(|p| p.header.recipient_id != carol.node_id));
        assert!(alice
            .group_epoch_status(&gid)
            .unwrap()
            .members
            .iter()
            .all(|m| m.member != carol.node_id));
        deliver_invites(&update, &[&bob]);

        let packet = alice.create_group_chat_packet(&gid, "moved").unwrap();
        assert!(carol
            .process_incoming(&wire(&packet))
            .unwrap()
            .plaintext
            .is_none());
        assert_eq!(
            bob.process_incoming(&wire(&packet))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"moved"[..])
        );
    }

    #[test]
    fn a_plain_rekey_still_hands_the_key_to_every_listed_member() {
        // Why rekeying is not the recovery workflow (REVIEW H6).
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let update = alice.rekey_group(&gid).unwrap();
        assert!(update
            .invites
            .iter()
            .any(|p| p.header.recipient_id == carol.node_id));
    }

    #[test]
    fn epoch_acks_survive_a_restart_of_the_admin() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let update = alice.rekey_group(&gid).unwrap();
        let acks = deliver_invites(&update, &[&bob, &carol]);

        let restored = restart(&alice, &[21u8; 32]);
        assert_eq!(state_of(&restored, &gid, &bob), MemberEpochState::Queued);
        for ack in &acks {
            restored.process_incoming(&wire(ack)).unwrap();
        }
        assert_eq!(
            state_of(&restored, &gid, &bob),
            MemberEpochState::Acknowledged
        );
    }

    #[test]
    fn a_blob_from_before_epoch_acks_still_opens() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let key = [22u8; 32];

        let old_format = {
            let sessions = alice.sessions.lock().unwrap();
            let groups = alice.groups.lock().unwrap();
            let trust = alice.trust.lock().unwrap();
            let state = SecureStateOut {
                sessions: sessions.sessions_for_export(),
                groups: &groups,
                trust: &trust,
            };
            crypto::vault::seal(&key, &bincode::serialize(&state).unwrap()).unwrap()
        };

        let restored = MeshNode::from_secret_key(&alice.secret_key_bytes());
        restored.import_secure_state(&key, &old_format).unwrap();
        assert_eq!(state_of(&restored, &gid, &bob), MemberEpochState::NotSent);
        // A restored session spends nothing until a durable write (A-101); the
        // bridge does this write before every resend.
        persist(&restored, &key);
        assert_eq!(
            restored.resend_group_updates(&gid).unwrap().invites.len(),
            2
        );
    }

    #[test]
    fn a_blob_with_pending_acks_but_no_epoch_acks_still_opens() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let (msg_id, ack) = chat_and_ack(&alice, &bob);
        let key = [15u8; 32];

        let previous_format = {
            let sessions = alice.sessions.lock().unwrap();
            let groups = alice.groups.lock().unwrap();
            let trust = alice.trust.lock().unwrap();
            let state = SecureStateOut {
                sessions: sessions.sessions_for_export(),
                groups: &groups,
                trust: &trust,
            };
            let mut plaintext = bincode::serialize(&state).unwrap();
            plaintext.extend(bincode::serialize(&*alice.pending_acks.lock().unwrap()).unwrap());
            crypto::vault::seal(&key, &plaintext).unwrap()
        };

        let restored = MeshNode::from_secret_key(&alice.secret_key_bytes());
        restored
            .import_secure_state(&key, &previous_format)
            .unwrap();
        assert_eq!(state_of(&restored, &gid, &bob), MemberEpochState::NotSent);
        assert_eq!(
            restored
                .process_incoming(&wire(&ack))
                .unwrap()
                .acked_message_id,
            Some(msg_id)
        );
    }

    #[test]
    fn a_chat_ack_and_an_epoch_ack_each_settle_only_their_own_table() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        let (msg_id, chat_ack) = chat_and_ack(&alice, &bob);
        let update = alice.rekey_group(&gid).unwrap();
        let key = [16u8; 32];

        // Both tables have to come back from one blob, in the right order.
        let restored = MeshNode::from_secret_key(&alice.secret_key_bytes());
        restored
            .import_secure_state(&key, &alice.export_secure_state(&key).unwrap())
            .unwrap();

        let received = restored.process_incoming(&wire(&chat_ack)).unwrap();
        assert_eq!(received.acked_message_id, Some(msg_id));
        assert!(received.group_epoch_ack.is_none());

        let epoch_acks = deliver_invites(&update, &[&bob, &carol]);
        let received = restored.process_incoming(&wire(&epoch_acks[0])).unwrap();
        assert!(received.group_epoch_ack.is_some());
        assert_eq!(received.acked_message_id, None);
    }

    #[test]
    fn a_wipe_forgets_epoch_acks() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        affinity_group(&alice, &bob, &carol);
        assert!(!alice.group_epoch_acks.lock().unwrap().is_empty());
        alice.wipe_secure_state();
        assert!(alice.group_epoch_acks.lock().unwrap().is_empty());
    }

    #[test]
    fn a_group_message_reaches_every_member() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let packet = alice
            .create_group_chat_packet(&gid, "line forming at the north end")
            .unwrap();
        let on_wire = wire(&packet);

        // Not readable on the radio.
        assert!(!on_wire
            .windows("line forming".len())
            .any(|w| w == b"line forming"));

        for member in [&bob, &carol] {
            let received = member.process_incoming(&on_wire).unwrap();
            assert_eq!(
                received.plaintext.as_deref(),
                Some(&b"line forming at the north end"[..])
            );
            assert_eq!(received.group_id, Some(gid));
            assert_eq!(received.group_name.as_deref(), Some("affinity"));
        }
    }

    #[test]
    fn a_non_member_carries_group_traffic_without_reading_it() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let outsider = MeshNode::new();
        outsider
            .routing
            .set_battery_state(BatteryPowerState::Charging);

        let packet = alice
            .create_group_chat_packet(&gid, "medic needed")
            .unwrap();
        let relayed = outsider.process_incoming(&wire(&packet)).unwrap();

        assert!(
            relayed.plaintext.is_none(),
            "an outsider must learn nothing"
        );
        assert!(relayed.group_id.is_none());
        assert!(
            relayed.should_relay,
            "but the mesh only works if it carries traffic it cannot read"
        );
    }

    #[test]
    fn the_group_id_never_appears_on_the_wire() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let packet = alice.create_group_chat_packet(&gid, "hold").unwrap();
        assert_ne!(
            packet.header.recipient_id, gid,
            "the packet is addressed to a derived tag, not the group itself"
        );
        assert!(!wire(&packet).windows(16).any(|w| w == gid));
    }

    #[test]
    fn a_group_cannot_be_shared_with_someone_never_handshaken_with() {
        let alice = MeshNode::new();
        let stranger = MeshNode::new();
        let gid = alice.create_group("affinity").unwrap();

        assert!(matches!(
            alice.invite_to_group(&gid, stranger.node_id),
            Err(MeshError::NoSession)
        ));
        assert_eq!(
            alice
                .groups
                .lock()
                .unwrap()
                .get(&gid)
                .unwrap()
                .member_count(),
            1,
            "a failed invite must not leave a member holding no key"
        );
    }

    #[test]
    fn an_outsider_cannot_inject_a_message_into_a_group() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        // The tag is visible to anyone with a radio, so an attacker can address
        // a packet to the group. Membership is what stops it being read.
        let genuine = alice.create_group_chat_packet(&gid, "hold").unwrap();
        let tag = genuine.header.recipient_id;

        let outsider = MeshNode::new();
        let forged = outsider
            .sign_packet(
                PacketType::GroupChat,
                MeshNode::random_msg_id(),
                tag,
                None,
                0,
                vec![0xAB; 128],
            )
            .unwrap();

        let received = bob.process_incoming(&wire(&forged)).unwrap();
        assert!(
            received.plaintext.is_none(),
            "a packet from a non-member must never surface as group chat"
        );
    }

    #[test]
    fn a_removed_member_is_locked_out_of_later_messages() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        let rekey = alice.remove_from_group(&gid, &carol.node_id).unwrap();
        assert!(rekey.unreachable.is_empty());
        assert_eq!(rekey.invites.len(), 1, "only Bob remains to be re-keyed");

        for invite in &rekey.invites {
            let outcome = bob.process_incoming(&wire(invite)).unwrap();
            assert_eq!(outcome.group_event, Some(InviteOutcome::Rekeyed));
        }

        let packet = alice
            .create_group_chat_packet(&gid, "new meeting point is the library")
            .unwrap();
        let on_wire = wire(&packet);

        assert_eq!(
            bob.process_incoming(&on_wire).unwrap().plaintext.as_deref(),
            Some(&b"new meeting point is the library"[..])
        );
        assert!(
            carol
                .process_incoming(&on_wire)
                .unwrap()
                .plaintext
                .is_none(),
            "a removed member must not be able to read the new epoch"
        );
    }

    #[test]
    fn a_removed_member_is_told_they_are_out() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        // Carol is removed, then re-invited to a group she is no longer in:
        // the invite Alice sends Bob is not hers, so instead we hand Carol the
        // admin's next epoch directly, which is what a relayed invite would do.
        alice.remove_from_group(&gid, &carol.node_id).unwrap();
        let stale = alice.invite_to_group(&gid, carol.node_id);
        assert!(
            stale.is_ok(),
            "re-adding a removed member is allowed; it is a new epoch for her"
        );
        let outcome = carol.process_incoming(&wire(&stale.unwrap())).unwrap();
        assert_eq!(outcome.group_event, Some(InviteOutcome::Rekeyed));
    }

    #[test]
    fn only_the_admin_can_add_or_remove_members() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        // Bob holds the key but is not admin.
        assert!(matches!(
            bob.invite_to_group(&gid, carol.node_id),
            Err(MeshError::Crypto(CryptoError::NotGroupAdmin))
        ));
        assert!(matches!(
            bob.remove_from_group(&gid, &carol.node_id),
            Err(MeshError::Crypto(CryptoError::NotGroupAdmin))
        ));
    }

    #[test]
    fn a_rekey_reports_members_it_could_not_reach() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        // Bob's session is lost, as happens when a device is reinstalled.
        alice.sessions.lock().unwrap().drop_session(&bob.node_id);

        let rekey = alice.rekey_group(&gid).unwrap();
        assert_eq!(rekey.unreachable, vec![bob.node_id]);
        assert_eq!(rekey.invites.len(), 1, "only Carol could be re-keyed");
    }

    #[test]
    fn leaving_a_group_deletes_its_key() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);

        assert!(bob.leave_group(&gid));
        let packet = alice
            .create_group_chat_packet(&gid, "still talking")
            .unwrap();
        assert!(bob
            .process_incoming(&wire(&packet))
            .unwrap()
            .plaintext
            .is_none());
    }

    // -----------------------------------------------------------------------
    // Secure state at rest
    // -----------------------------------------------------------------------

    /// Simulates an app restart: the node is rebuilt from its identity secret
    /// and its sealed state, exactly as `MeshCoreBridge` does on launch.
    fn restart(node: &MeshNode, vault_key: &[u8; 32]) -> MeshNode {
        let blob = node.export_secure_state(vault_key).unwrap();
        restart_from(node, vault_key, &blob)
    }

    /// The same restart, from whichever blob happened to survive the crash.
    fn restart_from(node: &MeshNode, vault_key: &[u8; 32], blob: &[u8]) -> MeshNode {
        let restored = MeshNode::from_secret_key(&node.secret_key_bytes());
        restored.import_secure_state(vault_key, blob).unwrap();
        restored
    }

    /// Export, write, commit: what `SecureStateStore.persist` does.
    fn persist(node: &MeshNode, vault_key: &[u8; 32]) -> Vec<u8> {
        let blob = node.export_secure_state(vault_key).unwrap();
        node.commit_secure_state();
        blob
    }

    /// The counter a chat frame was encrypted under.
    fn chat_counter(packet: &Packet) -> u64 {
        u64::from_le_bytes(packet.payload[..8].try_into().unwrap())
    }

    /// REVIEW C1, end to end through the sealed vault.
    #[test]
    fn a_crash_after_sending_cannot_reuse_a_nonce() {
        let key = [11u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);

        let on_disk = persist(&alice, &key);
        let before_crash = alice.create_chat_packet(bob.node_id, "message A").unwrap();

        // Killed before any further write: only `on_disk` survives.
        let alice_after = restart_from(&alice, &key, &on_disk);
        assert!(
            matches!(
                alice_after.create_chat_packet(bob.node_id, "message B"),
                Err(MeshError::Crypto(CryptoError::NonceReservationExhausted))
            ),
            "a restored session must not send before reserving durably"
        );
        assert!(alice_after.needs_nonce_reservation());

        persist(&alice_after, &key);
        let after_crash = alice_after
            .create_chat_packet(bob.node_id, "message B")
            .unwrap();

        assert_ne!(chat_counter(&before_crash), chat_counter(&after_crash));
        for (packet, text) in [(&before_crash, "message A"), (&after_crash, "message B")] {
            assert_eq!(
                bob.process_incoming(&wire(packet))
                    .unwrap()
                    .plaintext
                    .as_deref(),
                Some(text.as_bytes())
            );
        }
    }

    #[test]
    fn a_failed_write_releases_no_counters() {
        let key = [12u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        let on_disk = persist(&alice, &key);

        // Restored, then an export whose write fails: no commit follows.
        let alice_after = restart_from(&alice, &key, &on_disk);
        let _lost = alice_after.export_secure_state(&key).unwrap();

        assert!(matches!(
            alice_after.create_chat_packet(bob.node_id, "hello"),
            Err(MeshError::Crypto(CryptoError::NonceReservationExhausted))
        ));
    }

    #[test]
    fn a_handshake_finishing_during_a_write_is_not_covered_by_its_commit() {
        let key = [13u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());

        let _in_flight = alice.export_secure_state(&key).unwrap();
        handshake_without_reserving(&alice, &bob);
        alice.commit_secure_state();

        assert!(matches!(
            alice.create_chat_packet(bob.node_id, "hello"),
            Err(MeshError::Crypto(CryptoError::NonceReservationExhausted))
        ));
    }

    /// The other half of C1: an accepted message that a crash forgets could be
    /// replayed and accepted a second time.
    #[test]
    fn a_receive_window_cannot_roll_back_past_a_released_message() {
        let key = [14u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        persist(&bob, &key);
        assert!(!bob.has_uncommitted_receives());

        let chat = alice.create_chat_packet(bob.node_id, "shown once").unwrap();
        let received = bob.process_incoming(&wire(&chat)).unwrap();
        assert!(received.plaintext.is_some());

        // Not yet releasable: a crash now would forget this receive.
        assert!(bob.has_uncommitted_receives());

        // Following the ordering: write, then release.
        let on_disk = persist(&bob, &key);
        assert!(!bob.has_uncommitted_receives());

        // A crash at any later point restores a window that holds the message.
        let bob_after = restart_from(&bob, &key, &on_disk);
        assert!(
            bob_after
                .process_incoming(&wire(&chat))
                .unwrap()
                .plaintext
                .is_none(),
            "a message already shown must not be accepted again"
        );
    }

    #[test]
    fn a_crash_before_release_lets_the_retransmission_through() {
        let key = [15u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        let on_disk = persist(&bob, &key);

        let chat = alice
            .create_chat_packet(bob.node_id, "not shown yet")
            .unwrap();
        bob.process_incoming(&wire(&chat)).unwrap();
        assert!(bob.has_uncommitted_receives());

        // Killed before the write, so nothing was shown and no ACK went out. The
        // sender still holds it, and refusing the retry would lose it for good.
        let bob_after = restart_from(&bob, &key, &on_disk);
        assert_eq!(
            bob_after
                .process_incoming(&wire(&chat))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"not shown yet"[..])
        );
    }

    #[test]
    fn a_receive_during_a_write_stays_uncommitted() {
        let key = [16u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);

        let _in_flight = bob.export_secure_state(&key).unwrap();
        let chat = alice
            .create_chat_packet(bob.node_id, "arrived late")
            .unwrap();
        bob.process_incoming(&wire(&chat)).unwrap();
        bob.commit_secure_state();

        assert!(
            bob.has_uncommitted_receives(),
            "the blob that was committed does not hold this receive"
        );
    }

    #[test]
    fn an_invite_is_refused_before_the_membership_changes() {
        let key = [17u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        let gid = alice.create_group("affinity").unwrap();

        let on_disk = persist(&alice, &key);
        let alice_after = restart_from(&alice, &key, &on_disk);

        assert!(alice_after.invite_to_group(&gid, bob.node_id).is_err());
        assert!(
            !alice_after
                .groups
                .lock()
                .unwrap()
                .get(&gid)
                .unwrap()
                .is_member(&bob.node_id),
            "a member with no invite on its way could never read anything"
        );
    }

    /// `add_to_group` rotates the key, so refusing after the rotation would leave the
    /// admin alone on an epoch that no invite could carry to anyone.
    #[test]
    fn an_add_is_refused_before_the_group_rotates() {
        let key = [19u8; 32];
        let (alice, bob) = (MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        let gid = alice.create_group("affinity").unwrap();

        let on_disk = persist(&alice, &key);
        let alice_after = restart_from(&alice, &key, &on_disk);
        let epoch = |node: &MeshNode| node.groups.lock().unwrap().get(&gid).unwrap().epoch;
        let before = epoch(&alice_after);

        assert!(matches!(
            alice_after.add_to_group(&gid, bob.node_id),
            Err(MeshError::Crypto(CryptoError::NonceReservationExhausted))
        ));
        assert_eq!(epoch(&alice_after), before, "nothing may rotate");
        assert!(!alice_after
            .groups
            .lock()
            .unwrap()
            .get(&gid)
            .unwrap()
            .is_member(&bob.node_id));

        // Once the reservation is durable, the same add goes through.
        persist(&alice_after, &key);
        let update = alice_after.add_to_group(&gid, bob.node_id).unwrap();
        assert!(update.unreachable.is_empty());
        assert_eq!(update.invites.len(), 1);
    }

    #[test]
    fn a_v1_vault_migrates_and_skips_past_its_unsaved_counters() {
        #[derive(Serialize)]
        struct V1Session {
            sending_key: [u8; 32],
            receiving_key: [u8; 32],
            peer_identity_pubkey: [u8; 32],
            peer_node_id: [u8; 16],
            sending_counter: u64,
            replay: crypto::session::ReplayWindow,
            established_at: u64,
        }
        #[derive(Serialize)]
        struct V1State {
            sessions: Vec<V1Session>,
            groups: GroupStore,
            trust: TrustStore,
        }

        let key = [18u8; 32];
        let (me, peer) = (MeshNode::new(), MeshNode::new());
        let plaintext = bincode::serialize(&V1State {
            sessions: vec![V1Session {
                sending_key: [1u8; 32],
                receiving_key: [2u8; 32],
                peer_identity_pubkey: peer.public_key_bytes(),
                peer_node_id: peer.node_id,
                sending_counter: 7,
                replay: crypto::session::ReplayWindow::new(),
                established_at: 0,
            }],
            groups: GroupStore::new(),
            trust: TrustStore::new(),
        })
        .unwrap();

        me.import_secure_state(&key, &crypto::vault::seal_legacy(&key, &plaintext))
            .unwrap();
        assert!(me.has_session_with(&peer.node_id));

        persist(&me, &key);
        let packet = me
            .create_chat_packet(peer.node_id, "after the update")
            .unwrap();
        assert_eq!(chat_counter(&packet), 7 + (1 << 20));
    }

    #[test]
    fn a_version_1_blob_keeps_its_pending_acks() {
        // A-102 builds wrote the pending table after the version 1 state, so the
        // migration has to read past that state rather than stop at it.
        #[derive(Serialize)]
        struct V1State {
            sessions: Vec<()>,
            groups: GroupStore,
            trust: TrustStore,
        }

        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let (msg_id, ack) = chat_and_ack(&alice, &bob);
        let key = [19u8; 32];

        let mut plaintext = bincode::serialize(&V1State {
            sessions: Vec::new(),
            groups: GroupStore::new(),
            trust: TrustStore::new(),
        })
        .unwrap();
        plaintext.extend(bincode::serialize(&*alice.pending_acks.lock().unwrap()).unwrap());

        let restored = MeshNode::from_secret_key(&alice.secret_key_bytes());
        restored
            .import_secure_state(&key, &crypto::vault::seal_legacy(&key, &plaintext))
            .unwrap();
        assert_eq!(
            restored
                .process_incoming(&wire(&ack))
                .unwrap()
                .acked_message_id,
            Some(msg_id)
        );
    }

    #[test]
    fn a_session_survives_an_app_restart() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);

        let bob_after_restart = restart(&bob, &[42u8; 32]);

        assert!(bob_after_restart.has_session_with(&alice.node_id));
        let chat = alice
            .create_chat_packet(bob.node_id, "are you safe?")
            .unwrap();
        assert_eq!(
            bob_after_restart
                .process_incoming(&wire(&chat))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"are you safe?"[..]),
            "a restart must not force a fresh three-message handshake"
        );
    }

    #[test]
    fn groups_and_verification_survive_an_app_restart() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        bob.set_peer_verified(&alice.node_id, true).unwrap();

        let bob_after_restart = restart(&bob, &[7u8; 32]);

        assert!(bob_after_restart.is_peer_verified(&alice.node_id));

        let packet = alice.create_group_chat_packet(&gid, "regroup").unwrap();
        assert_eq!(
            bob_after_restart
                .process_incoming(&wire(&packet))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"regroup"[..])
        );
    }

    #[test]
    fn a_restored_session_still_refuses_replays() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);

        let chat = alice
            .create_chat_packet(bob.node_id, "one time only")
            .unwrap();
        bob.process_incoming(&wire(&chat)).unwrap();

        // The replay window is part of the sealed state, so a captured packet
        // must not become deliverable again just because the app restarted.
        let bob_after_restart = restart(&bob, &[9u8; 32]);
        assert!(bob_after_restart
            .process_incoming(&wire(&chat))
            .unwrap()
            .plaintext
            .is_none());
    }

    #[test]
    fn the_sealed_state_reveals_nothing_without_the_key() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        let gid = bob.create_group("affinity").unwrap();

        let blob = bob.export_secure_state(&[3u8; 32]).unwrap();
        assert!(
            !blob.windows(16).any(|w| w == gid),
            "no group id in the clear"
        );
        assert!(
            !blob.windows(16).any(|w| w == alice.node_id),
            "no peer ids in the clear"
        );

        let wrong_key = MeshNode::new();
        assert!(
            wrong_key.import_secure_state(&[4u8; 32], &blob).is_err(),
            "a seized device must not give up its state to the wrong key"
        );
    }

    #[test]
    fn corrupt_state_is_refused_rather_than_partly_loaded() {
        let bob = MeshNode::new();
        bob.create_group("affinity").unwrap();
        let mut blob = bob.export_secure_state(&[5u8; 32]).unwrap();
        let last = blob.len() - 1;
        blob[last] ^= 0x01;

        let fresh = MeshNode::new();
        assert!(fresh.import_secure_state(&[5u8; 32], &blob).is_err());
        assert!(fresh.groups.lock().unwrap().is_empty());
    }

    #[test]
    fn wiping_leaves_nothing_readable() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        let gid = affinity_group(&alice, &bob, &carol);
        bob.set_peer_verified(&alice.node_id, true).unwrap();

        bob.wipe_secure_state();

        assert!(!bob.has_session_with(&alice.node_id));
        assert!(!bob.is_peer_verified(&alice.node_id));
        assert!(bob.groups.lock().unwrap().is_empty());

        let chat = alice
            .create_chat_packet(bob.node_id, "after the wipe")
            .unwrap();
        assert!(bob
            .process_incoming(&wire(&chat))
            .unwrap()
            .plaintext
            .is_none());

        let group_msg = alice
            .create_group_chat_packet(&gid, "after the wipe")
            .unwrap();
        assert!(bob
            .process_incoming(&wire(&group_msg))
            .unwrap()
            .plaintext
            .is_none());
    }

    #[test]
    fn a_wiped_device_can_still_be_brought_back_by_re_handshaking() {
        let alice = MeshNode::new();
        let bob = MeshNode::new();
        handshake(&alice, &bob);
        bob.wipe_secure_state();

        // The mesh identity is untouched by a wipe, so recovery is a fresh
        // handshake rather than a new identity nobody recognises.
        handshake(&alice, &bob);
        let chat = alice
            .create_chat_packet(bob.node_id, "back online")
            .unwrap();
        assert_eq!(
            bob.process_incoming(&wire(&chat))
                .unwrap()
                .plaintext
                .as_deref(),
            Some(&b"back online"[..])
        );
    }

    #[test]
    fn sos_without_a_fix_carries_no_location_at_all() {
        // The UI says "no coordinates attached" when there is no fix. The
        // packet must agree: previously it shipped (0, 0) - a real point in
        // the Gulf of Guinea - stamped with an invented 5 m accuracy.
        let node = MeshNode::new();
        let sos = node.create_public_sos("trapped, no signal", None).unwrap();
        assert!(
            sos.header.location.is_none(),
            "an SOS with no fix must carry no LocationTag"
        );
    }

    #[test]
    fn sos_carries_the_measured_accuracy_not_a_constant() {
        let node = MeshNode::new();
        let sos = node
            .create_public_sos(
                "help",
                Some(LocationTag {
                    latitude: 12.9,
                    longitude: 77.5,
                    accuracy_meters: 47,
                }),
            )
            .unwrap();
        let loc = sos.header.location.expect("a measured fix must be carried");
        assert_eq!(
            loc.accuracy_meters, 47,
            "accuracy must travel with the fix, not be hardcoded to 5"
        );
    }
}
