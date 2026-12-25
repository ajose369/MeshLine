---
id: B-RFC-002
title: "Include member_id and epoch per invite in group rekey JSON"
lane: B
owner: gemini
to: A
milestone: M1
status: todo
needs: [A-103]
---

# B-RFC-002 — Include member_id and epoch per invite in group rekey JSON

**From:** Lane B · **To:** Lane A · **Blocks:** immediate per-member invite eviction on partial epoch ACKs (PR #24 review follow-up)

## Need
In PR #24 (`A-RFC-002`), `StoreAndForwardManager` already drops all queued invites for a group when a rotation/resend supersedes the batch or when every member is `Acknowledged` (`pendingCount == 0`). However, when 1 of 5 members sends `group_epoch_ack`, `invite_packets_hex` is just an opaque array of encrypted packets, so the app cannot tell which packet belonged to that acknowledged member until the next resend.

## Proposed API / change
Keep `invite_packets_hex` unchanged for compatibility and add an additive `invites` array to `addToGroup`, `resendGroupUpdates`, `removeAndRotate`, `removeFromGroup`, and `rekeyGroup`:

```json
{
  "invite_packets_hex": ["..."],
  "invites": [
    { "member_id": "<hex>", "epoch": 3, "packet_hex": "..." }
  ],
  "unreachable": ["..."]
}
```

## Meanwhile
`StoreAndForwardManager` isolates invites in `CustodyClass.GROUP_INVITE`, cancels/replaces superseded batches (and pending paced tasks), and clears the group's entire invite pool once `pendingCount == 0`, on `leaveGroup`, or on `panicWipe`.

## Resolution
<!-- Requester fills in: link to the other lane's PR / handoff entry, then set status: done -->
