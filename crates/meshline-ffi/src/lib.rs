//! JNI bindings for `meshline-core`.
//!
//! Two rules govern everything in this file:
//!
//! 1. **Never unwind into the JVM.** A Rust panic crossing the FFI boundary is
//!    undefined behaviour, so every exported function wraps its body in
//!    `catch_unwind` and degrades to a null/false return instead.
//! 2. **Never invent a fallback.** If the node is uninitialised or a session is
//!    missing, these functions return null. The Kotlin side is expected to treat
//!    that as a hard failure, not to substitute plaintext.

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;

use meshline_core::{
    node_id_from_pubkey, BatteryPowerState, GroupEpochStatus, GroupRekeyResult, InviteOutcome,
    LocationTag, MemberEpochState, MeshNode, Packet, PacketType, ReceiveOutcome, ResourcePinType,
};

static NODE_INSTANCE: Mutex<Option<MeshNode>> = Mutex::new(None);

/// Runs `body`, converting any panic into `fallback` so nothing unwinds into
/// the JVM.
fn guard<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or(fallback)
}

/// Borrows the initialised node, or returns `fallback` if there is none.
macro_rules! with_node {
    ($fallback:expr, |$node:ident| $body:expr) => {{
        let guard_lock = match NODE_INSTANCE.lock() {
            Ok(g) => g,
            Err(_) => return $fallback,
        };
        match guard_lock.as_ref() {
            Some($node) => $body,
            None => return $fallback,
        }
    }};
}

fn to_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn bool_out(value: bool) -> jboolean {
    if value {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

fn from_hex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok())
        .collect()
}

fn node_id_from_hex(s: &str) -> Option<[u8; 16]> {
    let bytes = from_hex(s)?;
    if bytes.len() != 16 {
        return None;
    }
    let mut id = [0u8; 16];
    id.copy_from_slice(&bytes);
    Some(id)
}

fn read_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(|v| v.into())
}

fn byte_array_out(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn string_out(env: &mut JNIEnv, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn json_out<T: Serialize>(env: &mut JNIEnv, value: &T) -> jstring {
    match serde_json::to_string(value) {
        Ok(s) => string_out(env, &s),
        Err(_) => std::ptr::null_mut(),
    }
}

// ---------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------

/// Initialises the mesh node.
///
/// Pass the previously stored 32-byte identity secret to keep a stable mesh
/// identity, or an empty/null array on first run. Returns the secret actually in
/// use so the caller can persist it to platform-protected storage; returns null
/// on failure.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    secret: JByteArray,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let existing: Option<[u8; 32]> = if secret.is_null() {
            None
        } else {
            match env.convert_byte_array(&secret) {
                Ok(bytes) if bytes.len() == 32 => {
                    let mut key = [0u8; 32];
                    key.copy_from_slice(&bytes);
                    Some(key)
                }
                _ => None,
            }
        };

        let node = match existing {
            Some(key) => MeshNode::from_secret_key(&key),
            None => MeshNode::new(),
        };
        let secret_bytes = node.secret_key_bytes();

        match NODE_INSTANCE.lock() {
            Ok(mut slot) => *slot = Some(node),
            Err(_) => return std::ptr::null_mut(),
        }

        byte_array_out(&mut env, &secret_bytes)
    })
}

/// True once [`nativeInit`] has succeeded.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeIsReady(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard(JNI_FALSE, || match NODE_INSTANCE.lock() {
        Ok(slot) => {
            if slot.is_some() {
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        }
        Err(_) => JNI_FALSE,
    })
}

/// This node's 32-byte hex mesh id.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeNodeIdHex(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let hex = with_node!(std::ptr::null_mut(), |node| to_hex(&node.node_id));
        string_out(&mut env, &hex)
    })
}

/// This node's Ed25519 public key, for out-of-band contact exchange (QR code).
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativePublicKey(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let key = with_node!(std::ptr::null_mut(), |node| node.public_key_bytes());
        byte_array_out(&mut env, &key)
    })
}

// ---------------------------------------------------------------------------
// Outbound
// ---------------------------------------------------------------------------

#[no_mangle]
/// `has_location` is false when the device had no fix. Zero is a real
/// coordinate, so absence has to be carried explicitly rather than encoded as
/// (0, 0); `accuracy_m` is the fix's own measured accuracy, not a constant.
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCreateSos(
    mut env: JNIEnv,
    _class: JClass,
    message: JString,
    has_location: jboolean,
    lat: f32,
    lon: f32,
    accuracy_m: jint,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let msg = match read_string(&mut env, &message) {
            Some(m) => m,
            None => return std::ptr::null_mut(),
        };
        let location = if has_location != 0 {
            Some(LocationTag {
                latitude: lat,
                longitude: lon,
                accuracy_meters: accuracy_m.max(0) as u32,
            })
        } else {
            None
        };
        let packet = with_node!(std::ptr::null_mut(), |node| node
            .create_public_sos(&msg, location)
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCreatePin(
    mut env: JNIEnv,
    _class: JClass,
    pin_id_bytes: JByteArray,
    pin_type_val: jint,
    lat: f32,
    lon: f32,
    label: JString,
    expires_in_secs: jlong,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let label_str = match read_string(&mut env, &label) {
            Some(l) => l,
            None => return std::ptr::null_mut(),
        };
        let raw_id = match env.convert_byte_array(&pin_id_bytes) {
            Ok(b) if b.len() == 16 => b,
            _ => return std::ptr::null_mut(),
        };
        let mut pin_id = [0u8; 16];
        pin_id.copy_from_slice(&raw_id);

        let pin_type = match pin_type_val {
            1 => ResourcePinType::WaterPoint,
            2 => ResourcePinType::Shelter,
            3 => ResourcePinType::MedicalStation,
            4 => ResourcePinType::Hazard,
            5 => ResourcePinType::Roadblock,
            _ => return std::ptr::null_mut(),
        };
        if expires_in_secs <= 0 {
            return std::ptr::null_mut();
        }

        let packet = with_node!(std::ptr::null_mut(), |node| node
            .create_signed_pin_packet(
                pin_id,
                pin_type,
                lat,
                lon,
                &label_str,
                expires_in_secs as u64,
            )
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Builds an encrypted chat packet. Returns null when no Noise session exists
/// with the recipient — the caller must run a handshake first. There is no
/// plaintext fallback by design.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCreateChat(
    mut env: JNIEnv,
    _class: JClass,
    recipient_id_hex: JString,
    message: JString,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let recipient = match read_string(&mut env, &recipient_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(r) => r,
            None => return std::ptr::null_mut(),
        };
        let msg = match read_string(&mut env, &message) {
            Some(m) => m,
            None => return std::ptr::null_mut(),
        };

        let packet = with_node!(std::ptr::null_mut(), |node| node
            .create_chat_packet(recipient, &msg)
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Starts a Noise-XX handshake, returning message 1 as a signed mesh packet.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeBeginHandshake(
    mut env: JNIEnv,
    _class: JClass,
    peer_id_hex: JString,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };
        let packet = with_node!(std::ptr::null_mut(), |node| node
            .begin_handshake(peer)
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

fn packet_id_hex(raw: &[u8]) -> Option<String> {
    Packet::from_bytes(raw)
        .ok()
        .map(|p| to_hex(&p.header.msg_id))
}

/// The canonical id of a packet this device just built, as hex. History and the
/// outbox key on it so a later ACK can find the message. Does not verify the
/// signature, so it says nothing about a packet that came from the radio; those
/// get their id from `nativeProcessIncoming`.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativePacketId(
    mut env: JNIEnv,
    _class: JClass,
    raw_packet: JByteArray,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let bytes = match env.convert_byte_array(&raw_packet) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };
        match packet_id_hex(&bytes) {
            Some(id) => string_out(&mut env, &id),
            None => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeHasSession(
    mut env: JNIEnv,
    _class: JClass,
    peer_id_hex: JString,
) -> jboolean {
    guard(JNI_FALSE, || {
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return JNI_FALSE,
        };
        let has = with_node!(JNI_FALSE, |node| node.has_session_with(&peer));
        if has {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

// ---------------------------------------------------------------------------
// Out-of-band verification
// ---------------------------------------------------------------------------

/// The safety number to compare with a peer, as twelve space-separated groups
/// of five digits. Null when there is no session, because a safety number
/// without an authenticated key would be a number about nobody.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeSafetyNumber(
    mut env: JNIEnv,
    _class: JClass,
    peer_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };
        let groups = with_node!(std::ptr::null_mut(), |node| node.safety_number_with(&peer));

        match groups {
            Ok(g) => string_out(&mut env, &g.join(" ")),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Records the user's decision after comparing safety numbers in person.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeSetPeerVerified(
    mut env: JNIEnv,
    _class: JClass,
    peer_id_hex: JString,
    verified: jboolean,
) -> jboolean {
    guard(JNI_FALSE, || {
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return JNI_FALSE,
        };
        let result = with_node!(JNI_FALSE, |node| node
            .set_peer_verified(&peer, verified == JNI_TRUE));
        bool_out(result.is_ok())
    })
}

#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeIsPeerVerified(
    mut env: JNIEnv,
    _class: JClass,
    peer_id_hex: JString,
) -> jboolean {
    guard(JNI_FALSE, || {
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return JNI_FALSE,
        };
        bool_out(with_node!(JNI_FALSE, |node| node.is_peer_verified(&peer)))
    })
}

// ---------------------------------------------------------------------------
// Groups
// ---------------------------------------------------------------------------

#[derive(Serialize)]
struct GroupJson {
    group_id: String,
    name: String,
    epoch: u32,
    admin_id: String,
    /// True when this device may add or remove members.
    is_admin: bool,
    members: Vec<String>,
    created_at: u64,
}

/// The packets a membership change produced, plus the members it could not
/// reach. The caller must surface `unreachable` rather than assuming a rekey
/// landed everywhere.
#[derive(Serialize)]
struct RekeyJson {
    /// The same packets as `invites`, in the same order. Kept for builds that
    /// predate `invites` (B-RFC-002).
    invite_packets_hex: Vec<String>,
    /// One entry per packet, saying who it is for, so the app can drop a single
    /// member's invite when that member's `group_epoch_ack` arrives instead of
    /// waiting for the whole group.
    invites: Vec<InviteJson>,
    unreachable: Vec<String>,
}

/// One member's invite. `epoch` is the epoch the packet carries: a
/// `group_epoch_ack` from `member_id` for this epoch or a later one settles it.
#[derive(Serialize)]
struct InviteJson {
    member_id: String,
    epoch: u32,
    packet_hex: String,
}

/// A member's confirmation of an epoch. Unlike `invite_packets_hex`, this is
/// evidence the member holds the key.
#[derive(Serialize)]
struct GroupEpochAckJson {
    group_id: String,
    member_id: String,
    epoch: u32,
}

/// One member's standing on the current epoch.
#[derive(Serialize)]
struct MemberEpochJson {
    member_id: String,
    acked_epoch: Option<u32>,
    /// "Acknowledged", "Queued" (built, nothing heard back), or "NotSent".
    state: &'static str,
}

#[derive(Serialize)]
struct GroupEpochStatusJson {
    group_id: String,
    epoch: u32,
    members: Vec<MemberEpochJson>,
}

fn member_epoch_state_name(state: MemberEpochState) -> &'static str {
    match state {
        MemberEpochState::Acknowledged => "Acknowledged",
        MemberEpochState::Queued => "Queued",
        MemberEpochState::NotSent => "NotSent",
    }
}

fn group_epoch_status_json(status: &GroupEpochStatus) -> GroupEpochStatusJson {
    GroupEpochStatusJson {
        group_id: to_hex(&status.group_id),
        epoch: status.epoch,
        members: status
            .members
            .iter()
            .map(|m| MemberEpochJson {
                member_id: to_hex(&m.member),
                acked_epoch: m.acked_epoch,
                state: member_epoch_state_name(m.state),
            })
            .collect(),
    }
}

/// Both packet lists come from one pass, so they can never disagree. A packet
/// that cannot be serialised is never sent, so its member is reported as
/// unreachable rather than silently dropped from both lists.
fn rekey_json(result: &GroupRekeyResult) -> RekeyJson {
    let mut invite_packets_hex = Vec::with_capacity(result.invites.len());
    let mut invites = Vec::with_capacity(result.invites.len());
    let mut unreachable: Vec<String> = result.unreachable.iter().map(|m| to_hex(m)).collect();
    for packet in &result.invites {
        let member_id = to_hex(&packet.header.recipient_id);
        match packet.to_bytes() {
            Ok(bytes) => {
                let packet_hex = to_hex(&bytes);
                invite_packets_hex.push(packet_hex.clone());
                invites.push(InviteJson {
                    member_id,
                    epoch: result.epoch,
                    packet_hex,
                });
            }
            Err(_) => unreachable.push(member_id),
        }
    }
    RekeyJson {
        invite_packets_hex,
        invites,
        unreachable,
    }
}

/// Creates a group with this device as admin. Returns its id as hex.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCreateGroup(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let name = match read_string(&mut env, &name) {
            Some(n) => n,
            None => return std::ptr::null_mut(),
        };
        let created = with_node!(std::ptr::null_mut(), |node| node.create_group(&name));

        match created {
            Ok(id) => string_out(&mut env, &to_hex(&id)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Adds a peer under a new key and epoch. Returns the invites for every member,
/// old and new, and the members that could not be reached. Null when this device
/// is not the group's admin or has no session with the peer, in which case nothing
/// changed.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeAddToGroup(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
    peer_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };

        let result = with_node!(std::ptr::null_mut(), |node| node.add_to_group(&group, peer));

        match result {
            Ok(r) => json_out(&mut env, &rekey_json(&r)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Builds the current epoch's invite again for every member who has not confirmed
/// it. Same result shape as a rekey.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeResendGroupUpdates(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let result = with_node!(std::ptr::null_mut(), |node| node
            .resend_group_updates(&group));

        match result {
            Ok(r) => json_out(&mut env, &rekey_json(&r)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Each other member's standing on the current epoch. Null unless this device is
/// the group's admin.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeGroupEpochStatusJson(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let status = with_node!(std::ptr::null_mut(), |node| node.group_epoch_status(&group));

        match status {
            Ok(s) => json_out(&mut env, &group_epoch_status_json(&s)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Deprecated in favour of `nativeAddToGroup`: existing members never hear about
/// this add. Adds a peer to a group, returning the invite packet to transmit. Null
/// when this device is not the group's admin or has no session with the peer.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeInviteToGroup(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
    peer_id_hex: JString,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };

        let packet = with_node!(std::ptr::null_mut(), |node| node
            .invite_to_group(&group, peer)
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Builds an encrypted group message. Null when this device holds no key for
/// the group, which must be treated as "not sent".
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCreateGroupChat(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
    message: JString,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let msg = match read_string(&mut env, &message) {
            Some(m) => m,
            None => return std::ptr::null_mut(),
        };

        let packet = with_node!(std::ptr::null_mut(), |node| node
            .create_group_chat_packet(&group, &msg)
            .and_then(|p| p.to_bytes().map_err(Into::into)));

        match packet {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Removes a member and rotates the group key. Returns the invites carrying the
/// new key, and the members that could not be reached.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeRemoveFromGroup(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
    peer_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let peer = match read_string(&mut env, &peer_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(p) => p,
            None => return std::ptr::null_mut(),
        };

        let result = with_node!(std::ptr::null_mut(), |node| node
            .remove_from_group(&group, &peer));

        match result {
            Ok(r) => json_out(&mut env, &rekey_json(&r)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// Rotates a group key without changing membership. Every listed member gets the
/// new key, so this is not the recovery for a seized device.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeRekeyGroup(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return std::ptr::null_mut(),
        };
        let result = with_node!(std::ptr::null_mut(), |node| node.rekey_group(&group));

        match result {
            Ok(r) => json_out(&mut env, &rekey_json(&r)),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeLeaveGroup(
    mut env: JNIEnv,
    _class: JClass,
    group_id_hex: JString,
) -> jboolean {
    guard(JNI_FALSE, || {
        let group = match read_string(&mut env, &group_id_hex)
            .as_deref()
            .and_then(node_id_from_hex)
        {
            Some(g) => g,
            None => return JNI_FALSE,
        };
        bool_out(with_node!(JNI_FALSE, |node| node.leave_group(&group)))
    })
}

/// Every group this device belongs to.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeGroupsJson(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let json = with_node!(std::ptr::null_mut(), |node| {
            let groups = match node.groups.lock() {
                Ok(g) => g,
                Err(_) => return std::ptr::null_mut(),
            };
            groups
                .all()
                .iter()
                .map(|g| GroupJson {
                    group_id: to_hex(&g.group_id),
                    name: g.name.clone(),
                    epoch: g.epoch,
                    admin_id: to_hex(&g.admin),
                    is_admin: g.is_admin(&node.node_id),
                    members: g.members.iter().map(|m| to_hex(m)).collect(),
                    created_at: g.created_at,
                })
                .collect::<Vec<_>>()
        });

        json_out(&mut env, &json)
    })
}

// ---------------------------------------------------------------------------
// Secure state at rest
// ---------------------------------------------------------------------------

/// Seals sessions, group keys, and verification decisions under a 32-byte key
/// the caller keeps in the Android Keystore.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeExportState(
    mut env: JNIEnv,
    _class: JClass,
    vault_key: JByteArray,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let key = match read_vault_key(&mut env, &vault_key) {
            Some(k) => k,
            None => return std::ptr::null_mut(),
        };
        let blob = with_node!(std::ptr::null_mut(), |node| node.export_secure_state(&key));

        match blob {
            Ok(bytes) => byte_array_out(&mut env, &bytes),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// The blob from the last `nativeExportState` is durably stored: its nonce
/// reservations may be spent and the receives it holds cannot roll back. Calling
/// this for a write that did not reach the disk would allow nonce reuse.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeCommitState(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || {
        if let Ok(slot) = NODE_INSTANCE.lock() {
            if let Some(node) = slot.as_ref() {
                node.commit_secure_state();
            }
        }
    })
}

/// True when a session should get a durable nonce reservation before sending.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeNeedsNonceReservation(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard(JNI_FALSE, || {
        bool_out(with_node!(JNI_FALSE, |node| node.needs_nonce_reservation()))
    })
}

/// True when something has been received that a crash would forget.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeHasUncommittedReceives(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard(JNI_FALSE, || {
        bool_out(with_node!(JNI_FALSE, |node| node.has_uncommitted_receives()))
    })
}

/// Restores state sealed by `nativeExportState`. False means the blob could not
/// be opened, in which case the node keeps whatever it already had — a fresh
/// state — rather than a partially restored one.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeImportState(
    mut env: JNIEnv,
    _class: JClass,
    vault_key: JByteArray,
    blob: JByteArray,
) -> jboolean {
    guard(JNI_FALSE, || {
        let key = match read_vault_key(&mut env, &vault_key) {
            Some(k) => k,
            None => return JNI_FALSE,
        };
        let bytes = match env.convert_byte_array(&blob) {
            Ok(b) => b,
            Err(_) => return JNI_FALSE,
        };
        bool_out(with_node!(JNI_FALSE, |node| node
            .import_secure_state(&key, &bytes)
            .is_ok()))
    })
}

/// Forgets every session, group key, and verification on this device.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeWipeSecureState(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || {
        if let Ok(slot) = NODE_INSTANCE.lock() {
            if let Some(node) = slot.as_ref() {
                node.wipe_secure_state();
            }
        }
    })
}

fn read_vault_key(env: &mut JNIEnv, key: &JByteArray) -> Option<[u8; 32]> {
    match env.convert_byte_array(key) {
        Ok(bytes) if bytes.len() == 32 => {
            let mut out = [0u8; 32];
            out.copy_from_slice(&bytes);
            Some(out)
        }
        _ => None,
    }
}

// ---------------------------------------------------------------------------
// Inbound
// ---------------------------------------------------------------------------

#[derive(Serialize)]
struct ReceiveResultJson {
    /// Always true when this object is returned; verification failures return null.
    verified: bool,
    packet_type: &'static str,
    sender_id: String,
    msg_id: String,
    timestamp: u64,
    ttl: u8,
    /// Relays before this node, from the TTL the packet arrived with. Left out,
    /// not null, when the TTL is above the default, so a reader treats it like an
    /// older core: unknown. Unsigned, so a claim by the last transmitter.
    #[serde(skip_serializing_if = "Option::is_none")]
    hops_on_arrival: Option<u8>,
    /// True when this device had already seen the packet's id.
    is_duplicate: bool,
    addressed_to_us: bool,
    should_relay: bool,
    latitude: Option<f32>,
    longitude: Option<f32>,
    /// Hex of the packet to rebroadcast, when `should_relay` is set.
    relay_packet_hex: Option<String>,
    /// Hex of an ACK to transmit back to the sender.
    ack_packet_hex: Option<String>,
    /// The message of ours this ACK confirms, when it was signed by the node that
    /// message went to. Mark this delivered; `msg_id` is the ACK packet's own id.
    acked_message_id: Option<String>,
    /// Hex of the next handshake message to transmit back.
    handshake_reply_hex: Option<String>,
    /// Decrypted text: private chat addressed to us, or a group message this
    /// device holds the key for.
    plaintext: Option<String>,
    /// Public SOS text. Broadcast SOS is intentionally unencrypted so any
    /// responder in range can read it.
    sos_text: Option<String>,
    /// Set when the packet belonged to a group this device is a member of.
    group_id: Option<String>,
    group_name: Option<String>,
    /// "Joined", "Rekeyed", "Removed", or "Stale" when an invite changed this
    /// device's membership.
    group_event: Option<&'static str>,
    /// Set when a member confirmed a group epoch this device sent them as admin.
    group_epoch_ack: Option<GroupEpochAckJson>,
}

fn packet_type_name(t: PacketType) -> &'static str {
    match t {
        PacketType::PublicSos => "PublicSos",
        PacketType::PrivateSos => "PrivateSos",
        PacketType::Chat => "Chat",
        PacketType::Ack => "Ack",
        PacketType::ResourcePin => "ResourcePin",
        PacketType::NoiseHandshake => "NoiseHandshake",
        PacketType::GroupInvite => "GroupInvite",
        PacketType::GroupChat => "GroupChat",
    }
}

fn invite_outcome_name(outcome: &InviteOutcome) -> &'static str {
    match outcome {
        InviteOutcome::Joined => "Joined",
        InviteOutcome::Rekeyed => "Rekeyed",
        InviteOutcome::Removed => "Removed",
        InviteOutcome::Stale => "Stale",
    }
}

fn receive_result_json(outcome: ReceiveOutcome) -> ReceiveResultJson {
    let header = &outcome.packet.header;
    let sos_text = if header.packet_type == PacketType::PublicSos {
        String::from_utf8(outcome.packet.payload.clone()).ok()
    } else {
        None
    };

    ReceiveResultJson {
        verified: true,
        packet_type: packet_type_name(header.packet_type),
        sender_id: to_hex(&header.sender_id),
        msg_id: to_hex(&header.msg_id),
        timestamp: header.timestamp,
        ttl: header.ttl,
        hops_on_arrival: outcome.hops_on_arrival,
        is_duplicate: outcome.is_duplicate,
        addressed_to_us: outcome.addressed_to_us,
        should_relay: outcome.should_relay,
        latitude: header.location.as_ref().map(|l| l.latitude),
        longitude: header.location.as_ref().map(|l| l.longitude),
        relay_packet_hex: if outcome.should_relay {
            outcome.packet.to_bytes().ok().map(|b| to_hex(&b))
        } else {
            None
        },
        ack_packet_hex: outcome
            .ack
            .as_ref()
            .and_then(|p| p.to_bytes().ok())
            .map(|b| to_hex(&b)),
        acked_message_id: outcome.acked_message_id.as_ref().map(|m| to_hex(m)),
        handshake_reply_hex: outcome
            .handshake_reply
            .as_ref()
            .and_then(|p| p.to_bytes().ok())
            .map(|b| to_hex(&b)),
        plaintext: outcome.plaintext.and_then(|p| String::from_utf8(p).ok()),
        sos_text,
        group_id: outcome.group_id.as_ref().map(|g| to_hex(g)),
        group_name: outcome.group_name.clone(),
        group_event: outcome.group_event.as_ref().map(invite_outcome_name),
        group_epoch_ack: outcome.group_epoch_ack.as_ref().map(|a| GroupEpochAckJson {
            group_id: to_hex(&a.group_id),
            member_id: to_hex(&a.member),
            epoch: a.epoch,
        }),
    }
}

/// Verifies and processes an inbound frame.
///
/// Returns a JSON description of what to do next, or null if the packet failed
/// authentication. A null return means "drop it" — never "trust it anyway".
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeProcessIncoming(
    mut env: JNIEnv,
    _class: JClass,
    raw_packet: JByteArray,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let bytes = match env.convert_byte_array(&raw_packet) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };

        let outcome = with_node!(std::ptr::null_mut(), |node| node.process_incoming(&bytes));
        let outcome = match outcome {
            Ok(o) => o,
            Err(_) => return std::ptr::null_mut(),
        };

        json_out(&mut env, &receive_result_json(outcome))
    })
}

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

#[derive(Serialize)]
struct PinJson {
    pin_id: String,
    pin_type: &'static str,
    latitude: f32,
    longitude: f32,
    label: String,
    created_at: u64,
    expires_at: u64,
    creator_id: String,
}

#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeActivePinsJson(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();

        let pins = with_node!(std::ptr::null_mut(), |node| node
            .pin_store
            .get_active_pins(now));

        let json: Vec<PinJson> = pins
            .into_iter()
            .map(|p| PinJson {
                pin_id: to_hex(&p.pin_id),
                pin_type: match p.pin_type {
                    ResourcePinType::WaterPoint => "WaterPoint",
                    ResourcePinType::Shelter => "Shelter",
                    ResourcePinType::MedicalStation => "MedicalStation",
                    ResourcePinType::Hazard => "Hazard",
                    ResourcePinType::Roadblock => "Roadblock",
                },
                latitude: p.latitude,
                longitude: p.longitude,
                label: p.label,
                created_at: p.created_at,
                expires_at: p.expires_at,
                creator_id: to_hex(&node_id_from_pubkey(&p.creator_pubkey)),
            })
            .collect();

        json_out(&mut env, &json)
    })
}

/// Feeds battery telemetry into the duty-cycle dampener.
#[no_mangle]
pub extern "system" fn Java_org_meshline_app_bridge_MeshCoreBridge_nativeUpdateBattery(
    _env: JNIEnv,
    _class: JClass,
    battery_level: jint,
    is_charging: jboolean,
) {
    guard((), || {
        let state = if is_charging == JNI_TRUE {
            BatteryPowerState::Charging
        } else if battery_level <= 20 {
            BatteryPowerState::LowPowerSaver
        } else {
            BatteryPowerState::Normal
        };

        if let Ok(slot) = NODE_INSTANCE.lock() {
            if let Some(node) = slot.as_ref() {
                node.routing.set_battery_state(state);
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use meshline_core::packet::schema::MAX_PACKET_BYTES;

    #[test]
    fn hex_round_trips() {
        let bytes = [0x00u8, 0x0f, 0xa5, 0xff];
        assert_eq!(to_hex(&bytes), "000fa5ff");
        assert_eq!(from_hex("000fa5ff").unwrap(), bytes);
    }

    #[test]
    fn hex_rejects_malformed_input() {
        assert!(from_hex("abc").is_none(), "odd length");
        assert!(from_hex("zz").is_none(), "non-hex digits");
    }

    #[test]
    fn node_id_requires_exactly_sixteen_bytes() {
        assert!(node_id_from_hex(&"ab".repeat(16)).is_some());
        assert!(node_id_from_hex(&"ab".repeat(15)).is_none());
        assert!(node_id_from_hex(&"ab".repeat(17)).is_none());
    }

    #[test]
    fn a_created_packet_reports_the_id_it_carries() {
        let node = MeshNode::new();
        let sos = node.create_public_sos("help", None).unwrap();
        assert_eq!(
            packet_id_hex(&sos.to_bytes().unwrap()),
            Some(to_hex(&sos.header.msg_id))
        );
    }

    #[test]
    fn garbage_has_no_packet_id() {
        assert_eq!(packet_id_hex(&[]), None);
        assert_eq!(packet_id_hex(&[0xA5; 64]), None);
    }

    #[test]
    fn receive_json_reports_hops_and_duplicates() {
        let sender = MeshNode::new();
        let relay = MeshNode::new();
        let receiver = MeshNode::new();
        let sos = sender.create_public_sos("help", None).unwrap();
        let on_wire = sos.to_bytes().unwrap();

        let direct = receiver.process_incoming(&on_wire).unwrap();
        let json = serde_json::to_value(receive_result_json(direct)).unwrap();
        assert_eq!(json["hops_on_arrival"], 0);
        assert_eq!(json["is_duplicate"], false);

        let relayed = relay.process_incoming(&on_wire).unwrap();
        let echo = receiver
            .process_incoming(&relayed.packet.to_bytes().unwrap())
            .unwrap();
        let json = serde_json::to_value(receive_result_json(echo)).unwrap();
        assert_eq!(json["hops_on_arrival"], 1);
        assert_eq!(json["is_duplicate"], true);
    }

    #[test]
    fn receive_json_omits_an_unknown_hop_count() {
        let sender = MeshNode::new();
        let receiver = MeshNode::new();
        let mut sos = sender.create_public_sos("help", None).unwrap();
        sos.header.ttl = u8::MAX;

        // Omitted rather than null: `has` then `getInt` in the app would throw on
        // a JSON null and drop the SOS, for anyone who edited this unsigned byte.
        let outcome = receiver.process_incoming(&sos.to_bytes().unwrap()).unwrap();
        let json = serde_json::to_value(receive_result_json(outcome)).unwrap();
        assert!(json.get("hops_on_arrival").is_none());
    }

    /// A completed XX handshake with nonce reservations written, so both sides
    /// can encrypt to each other.
    fn handshake(a: &MeshNode, b: &MeshNode) {
        let m1 = a.begin_handshake(b.node_id).unwrap();
        let m2 = b
            .process_incoming(&m1.to_bytes().unwrap())
            .unwrap()
            .handshake_reply
            .unwrap();
        let m3 = a
            .process_incoming(&m2.to_bytes().unwrap())
            .unwrap()
            .handshake_reply
            .unwrap();
        b.process_incoming(&m3.to_bytes().unwrap()).unwrap();
        for node in [a, b] {
            node.export_secure_state(&[0u8; 32]).unwrap();
            node.commit_secure_state();
        }
    }

    /// B-RFC-002: the app matches a member's `group_epoch_ack` to that member's
    /// queued invite by `member_id` and `epoch`, so both JSON shapes must use the
    /// same strings and number, and each entry must describe its own packet.
    #[test]
    fn rekey_json_names_the_member_and_epoch_of_every_invite() {
        let (alice, bob, carol) = (MeshNode::new(), MeshNode::new(), MeshNode::new());
        handshake(&alice, &bob);
        handshake(&alice, &carol);
        let gid = alice.create_group("g").unwrap();
        for invite in alice.add_to_group(&gid, bob.node_id).unwrap().invites {
            bob.process_incoming(&invite.to_bytes().unwrap()).unwrap();
        }

        let update = alice.add_to_group(&gid, carol.node_id).unwrap();
        let json = serde_json::to_value(rekey_json(&update)).unwrap();
        let epoch = alice.group_epoch_status(&gid).unwrap().epoch;

        let invites = json["invites"].as_array().unwrap();
        let legacy = json["invite_packets_hex"].as_array().unwrap();
        assert_eq!(invites.len(), 2, "one invite each for Bob and Carol");
        assert_eq!(legacy.len(), invites.len());
        let mut members = Vec::new();
        for (invite, legacy_hex) in invites.iter().zip(legacy) {
            assert_eq!(
                invite["packet_hex"], *legacy_hex,
                "same packets, same order"
            );
            assert_eq!(invite["epoch"], epoch);
            let bytes = from_hex(invite["packet_hex"].as_str().unwrap()).unwrap();
            let packet = Packet::from_bytes(&bytes).unwrap();
            assert_eq!(invite["member_id"], to_hex(&packet.header.recipient_id));
            members.push(invite["member_id"].as_str().unwrap().to_owned());
        }
        members.sort();
        let mut expected = vec![to_hex(&bob.node_id), to_hex(&carol.node_id)];
        expected.sort();
        assert_eq!(members, expected);
        assert_eq!(json["unreachable"], serde_json::json!([]));

        let to_carol = invites
            .iter()
            .find(|i| i["member_id"] == to_hex(&carol.node_id))
            .unwrap();
        let bytes = from_hex(to_carol["packet_hex"].as_str().unwrap()).unwrap();
        let ack = carol.process_incoming(&bytes).unwrap().ack.unwrap();
        let receipt = alice.process_incoming(&ack.to_bytes().unwrap()).unwrap();
        let receipt = serde_json::to_value(receive_result_json(receipt)).unwrap();
        let confirmed = &receipt["group_epoch_ack"];
        assert_eq!(confirmed["group_id"], to_hex(&gid));
        assert_eq!(confirmed["member_id"], to_carol["member_id"]);
        assert_eq!(confirmed["epoch"], to_carol["epoch"]);
    }

    /// A packet that cannot be serialised is never sent, so its member must show
    /// up as unreachable, not vanish from the result.
    #[test]
    fn an_invite_that_cannot_be_serialised_is_reported_unreachable() {
        let mut oversized = MeshNode::new().create_public_sos("x", None).unwrap();
        oversized.header.recipient_id = [0x22; 16];
        oversized.payload = vec![0; MAX_PACKET_BYTES as usize + 1];
        assert!(oversized.to_bytes().is_err());

        let result = GroupRekeyResult {
            invites: vec![oversized],
            epoch: 4,
            unreachable: vec![[0x11; 16]],
        };
        let json = serde_json::to_value(rekey_json(&result)).unwrap();
        assert_eq!(json["invites"], serde_json::json!([]));
        assert_eq!(json["invite_packets_hex"], serde_json::json!([]));
        assert_eq!(
            json["unreachable"],
            serde_json::json!([to_hex(&[0x11; 16]), to_hex(&[0x22; 16])])
        );
    }

    #[test]
    fn guard_converts_panic_into_fallback() {
        let value = guard(-1, || panic!("boom"));
        assert_eq!(value, -1, "panics must never cross the JNI boundary");
    }
}
