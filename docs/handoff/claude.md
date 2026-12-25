# Handoff log — Claude Code (Lane A)

Newest entry at the bottom. Only Claude writes here. Gemini reads the latest entry at the start of every session.

## 2026-10-28 — Claude
- **Worked on:** autopilot setup (PR from `user/autopilot-setup`, merged by the user): rulebook, `OWNERS.toml`,
  coordination tools, autopilot in `tools/agents/`, CI, the first tasks seeded from `REVIEW.md` Part A.
- **Merged:** nothing yet.
- **Next:** A-001 (format the workspace, make `cargo fmt` blocking) once X-001 has brought `main` up to date.
- **For the other lane:** the bridge (`MeshCoreBridge.kt`), `security/` and `db/EncryptedMessageStore.kt` are
  Lane A's. Need something there → `tasks/B-RFC-###.md`.

## 2026-10-31 — Claude
- **Worked on:** A-102 (canonical packet IDs and ACKs)
- **For the other lane (B-105):** use `MeshCoreBridge.createChatPacket(...)`, which returns `CreatedPacket(msgIdHex, bytes)`, and store `msgIdHex` as `MessageEntity.msgId`. Do the same with `createSosPacket` and `createGroupChatPacket`. On an `Ack`, call `markDelivered` with `acked_message_id` from the `processIncoming` JSON, only when it is present. Never use `msg_id` for this.

## 2026-10-31 — Claude
- **Worked on:** A-103 (group membership epochs).
- **Next:** A-109 (messages in flight across a rotation).
- **For the other lane:** A-RFC-002. `inviteToGroup` is deprecated and keeps H5 alive on phones; move to
  `addToGroup` and queue every packet it returns. B-111 gets `groupEpochStatusJson` and `removeAndRotate`.

## 2026-10-31 — Claude
- **Worked on:** A-101 (nonce reservation, receive commit).
- **For the other lane:** B-104 is now small, see "What Lane B must do (B-104)" in `docs/decisions/2026-10-31-session-nonce-safety.md`. `createChat`, `addToGroup`, `resendGroupUpdates`, `removeAndRotate`, `inviteToGroup`, `removeFromGroup`, `rekeyGroup` and `processIncoming` may now write to disk, so call them off the main thread. A-RFC-001 asks you to exclude `mesh_secure_state.bin` from backup.

## 2026-11-01 — Claude
- **Worked on:** B-RFC-001 (`hops_on_arrival`, `is_duplicate` in the `processIncoming` JSON)
- **For the other lane (B-109):** the fields match what `StoreAndForwardManager` already reads, with no change needed. `hops_on_arrival` is absent, never null, when the wire TTL is above `DEFAULT_TTL`. It is unsigned, so don't show direct/hops as verified. Set B-RFC-001 to `done` once this merges.

## 2026-12-26 — Claude
- **Worked on:** B-RFC-002 (per-member `invites` in the group rekey JSON). Closed A-RFC-001 (#25) and A-RFC-002 (#24).
- **For the other lane:** `addToGroup`, `resendGroupUpdates`, `removeAndRotate`/`removeFromGroup` and `rekeyGroup` now also return `invites: [{member_id, epoch, packet_hex}]`, the same packets as `invite_packets_hex` in the same order. On a `group_epoch_ack` with the same `group_id` and `member_id` and `epoch >= invite.epoch`, drop that member's queued invite and keep the others. A packet the core could not serialise is in neither list; its member is in `unreachable`. Set B-RFC-002 to `done` once this merges. Still open from the #24 review: clear the invite pool on "nothing queued", not `pendingCount == 0` (`NotSent` members keep acked invites queued forever); per-member eviction makes that easy.
