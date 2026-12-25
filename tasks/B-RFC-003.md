---
id: B-RFC-003
title: "Expose accuracy_meters in ReceiveResultJson for received SOS alerts"
lane: B
owner: gemini
to: A
milestone: M1
status: todo
needs: []
---

# B-RFC-003 — Expose accuracy_meters in ReceiveResultJson for received SOS alerts

**From:** Lane B (Gemini) · **To:** Lane A (Claude) · **Blocks:** B-110 (received accuracy display)

## Need
`PacketHeader.location` carries `latitude`, `longitude`, and `accuracy_meters: u32`, and `nativeCreateSos` writes the measured accuracy into the signed packet. However, `ReceiveResultJson` in `crates/meshline-ffi/src/lib.rs` currently exports only `latitude` and `longitude`.

Without `accuracy_meters`, a responder viewing a received SOS (REVIEW H14 / B-110) cannot know whether the survivor's position is accurate to ±5 m or ±500 m.

## Proposed API / change
In `ReceiveResultJson` (`crates/meshline-ffi/src/lib.rs`), add one additive field (omitted when absent, matching `hops_on_arrival`):

```rust
/// Measured horizontal accuracy in metres for `location`, when present.
#[serde(skip_serializing_if = "Option::is_none")]
accuracy_meters: Option<u32>,
```

Populate from `header.location.as_ref().map(|l| l.accuracy_meters)`.

## Meanwhile
`StoreAndForwardManager` already parses `accuracy_meters` when present and non-null (accepting `> 0`) and fails closed to `null` (`"Accuracy unknown"`) when absent. Locally originated SOS alerts already record the sender's measured fix accuracy.

## Resolution
<!-- Requester fills in: link to the other lane's PR / handoff entry, then set status: done -->
