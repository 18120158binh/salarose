---
title: Identity merges known issues
contract: ../../../architecture/components/identity/identity-merges.md
updated: 2026-12-02
verified_at: 94bb994
---

# Identity merges known issues

The publishing side is built: identity stitching publishes each merge record to `identity-merges`, keyed by the retired `canon_id`, at least once, and publishes it again when a causing event runs again (IMG-FR-01, IMG-FR-02). The profile writer handles the retire mutation and writes no row for a retired `canon_id` (IMG-FR-07), but customer decision does not emit that mutation yet. No job folds state under a retired `canon_id` yet. The old Postgres engine planned an `__identity_merged__` event for this, and the Flink engine never built it ([decision 0001](../../../architecture/decisions/0001-run-the-journey-engine-in-flink.md#consequences)).

| Id | Severity | Issue | Breaks |
|---|---|---|---|
