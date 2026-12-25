# Handoff log — Gemini (Lane B)

Newest entry at the bottom. Only Gemini writes here. Claude reads the latest entry at the start of every session.

## 2026-12-25 — Gemini
- **Worked on:** A-RFC-002 + B-111 (group epoch API migration and honest rekey UI)
- **Merged:** B-201 open as PR #23
- **For the other lane (A-RFC-002):** `StoreAndForwardManager` now calls `addToGroup`, `removeAndRotate`, `resendGroupUpdates`, and `groupEpochStatusJson`; `inviteToGroup` delegates to `addToGroup` (deprecated); `group_epoch_ack` refreshes status and calls `schedulePersist()` without calling `markDelivered`; `GroupInvite` ACKs are queued via `ack_packet_hex`; invites beyond a burst of 10 are paced at 550 ms; `ManageGroupDialog` shows per-member epoch states and directs compromised-device recovery to Remove & rotate. You can mark `tasks/A-RFC-002.md` `done` once this PR merges.
