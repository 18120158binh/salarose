---
title: Campaign management known issues
contract: ../../features/campaign-management.md
updated: 2026-12-02
verified_at: 94bb994
---

# Campaign management known issues

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| CMP-KI-01 | Blocking | An event metric definition has no archived state | CMP-FR-03, CMP-FR-21, CMP-FR-22, CMP-FR-23 |
| CMP-KI-02 | Blocking | A metric definition stores no originating journey, so the metrics page cannot say which journey made it | CMP-FR-22 |
| CMP-KI-03 | Risk | The schema still cascades an event delete to its metric definitions | CMP-FR-21 |

## CMP-KI-01. An event metric definition has no archived state

- **Symptom.** `/v2/data/metrics` lists both kinds of metric, and staff can archive and unarchive a dataset metric, but not a metric derived from events.
- **Cause.** `import_metric_definitions` has `archived_at`, but `user_metric_definitions` in `infra/db/schema.sql` (from line 262) has `processing_mode` and `enabled` and no column that marks a definition archived. The journey builder's and the segment editor's pickers have nothing to filter on.
- **Evidence.** Read from the schema, `studio/app/v2/data/metrics/page.tsx`, and `studio/src/features/data-import/model/metricsServer.ts` at `94bb994`.
- **Fix direction.** A migration adds an archived marker, such as `archived_at`, to `user_metric_definitions`. Archive and unarchive check the uses in the same transaction as the publish lock that CMP-FR-03 uses. The pickers and the publish step read the marker.

## CMP-KI-02. A metric definition stores no originating journey

- **Symptom.** The metrics page cannot show "Made by Studio when journey X was published".
- **Cause.** `user_metric_definitions` has `created_by`, which names the user, but it has no column for the campaign whose publish created the definition, and publish in `shared/lib/db.ts` writes none.
- **Evidence.** Read from the schema.
- **Fix direction.** Add a nullable `created_by_campaign_id`, written once by the publish or segment save that creates the definition. Definitions created before it show "Unknown".

## CMP-KI-03. The schema still cascades an event delete to its metric definitions

- **Symptom.** Studio refuses to delete an event that has metric definitions. A delete that bypasses studio still removes every metric definition on it and their `user_metrics` rows.
- **Cause.** `deleteUserEvent` in `shared/lib/db.ts` (line 1603) refuses the delete while a use exists, but `user_metric_definitions.user_event_id` still references `user_events(id)` with `ON DELETE CASCADE` in `infra/db/schema.sql` (line 266).
- **Evidence.** Read from the schema and the code at `94bb994`.
- **Fix direction.** Drop the cascade in a migration.
- **Related.** The same defect breaks CAT-FR-08. See [CAT-KI-01](event-catalog.md#cat-ki-01-the-schema-still-cascades-an-event-delete-to-its-metric-definitions). Fixing one fixes both.
