---
title: Identifiers known issues
contract: ../../../architecture/components/identity/identifiers.md
updated: 2026-12-02
verified_at: 438f24af
---

# Identifiers known issues

The contract is partly built. Every identifier carries one of the four types, and each type derives its own root. Event ingestion normalizes `email` and `phone` from the data ingestion API and counts, by type, a value that does not fit, in the counter `droppedIdentifiers` with a `type` variable. Identity stitching links only `user_id` and `domain_userid`: email and phone links, and the guarded rule of IDN-FR-08, wait for the [identity graph](../../../architecture/components/identity/identity-graph.md). The import applier normalizes its own emails and phones by the import applier contract, which differs from this one on phone numbers. Java paths are relative to `event-processor/src/main/java/com/cdp/platform/`.

No known issues.
