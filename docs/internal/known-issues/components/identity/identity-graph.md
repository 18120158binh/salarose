---
title: Identity graph known issues
contract: ../../../architecture/components/identity/identity-graph.md
updated: 2026-12-02
verified_at: 1e59e806
---

# Identity graph known issues

The graph is built in Postgres ([decision 0060](../../../architecture/decisions/0060-store-the-identity-graph-in-postgres-and-cache-it-in-the-stitcher.md)): `identity_identifiers`, `identity_sets`, and `identity_merges`, with the merge rules, the limits, merge chains, and replay. Identity stitching resolves every event through it, publishes each merge record to `identity-merges`, and reads the topic back so that a device's cached `canon_id` takes the winner at its next event. Stitching passes only `user_id` and `domain_userid` to the graph. `identity_graph` is still written, one row per `domain_userid`, for the readers that have not moved to the new tables.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| IDG-KI-01 | Gap | Nothing reads the graph by `canon_id`. Profile lookups, the import applier, the segment pass, and customer lookup still read `identity_graph`. | IDG-FR-11, IDG-FR-15 |
| IDG-KI-02 | Gap | `email` and `phone` are not passed to the graph by identity stitching, so the conflict rule and their limits never apply to events. | IDG-FR-13 |
| IDG-KI-03 | Risk | `domain_userid` has no bound in a set. The limits table says the resolver's bound of 200 entries applies, but that bound went with the per-device structure. A set's `domain_userid` count grows with every device that logs in to the account. | IDG-FR-13 |
| IDG-KI-04 | Risk | A merge recorded before a crash can miss `identity-merges`. When the job replays the causing event, the graph finds the merge already recorded and publishes it again. If the lookup of the event's recorded merges fails during that replay, the event takes the fallback `canon_id`, nothing is published, and nothing replays it again. It needs a crash and then a failed read on that one lookup. | IDG-FR-03, IDG-NFR-03 |
