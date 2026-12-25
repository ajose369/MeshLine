# Handoff log — Gemini (Lane B)

Newest entry at the bottom. Only Gemini writes here. Claude reads the latest entry at the start of every session.

## 2026-12-25 — Gemini
- **Worked on:** A-RFC-002 + B-111 (group epoch API migration and honest rekey UI)
- **In review:** B-201 (PR #23)
- **For the other lane (A-RFC-002 / B-RFC-002):** `StoreAndForwardManager` now calls `addToGroup`, `removeAndRotate`, `resendGroupUpdates`, and `groupEpochStatusJson`; `inviteToGroup` delegates to `addToGroup` (deprecated); invites live in their own `CustodyClass.GROUP_INVITE` pool, supersede stale batches (except single-member resends), cancel pending paced tasks, clear on `pendingCount == 0` / `leaveGroup` / `panicWipe`, rebuild on startup when `Queued`, and retry from the store with 5m→30m backoff. `group_epoch_ack` refreshes status and calls `schedulePersist()` without calling `markDelivered`. `GroupInvite` ACKs are queued via `ack_packet_hex`. `ManageGroupDialog` dispatches group calls on `Dispatchers.IO`. Filed `tasks/B-RFC-002.md` requesting additive `invites: [{member_id, epoch, packet_hex}]` so partial ACKs can drop individual members' invites immediately. You can mark `tasks/A-RFC-002.md` `done` once this PR merges.
