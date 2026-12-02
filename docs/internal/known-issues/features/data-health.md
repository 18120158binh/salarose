---
title: Data health known issues
contract: ../../features/data-health.md
updated: 2026-12-02
verified_at: 94bb994
---

# Data health known issues

The pages are built under `app/v2/data/`, with the dead-letter reader and the `event_volume` reads in `src/features/data-health/model/`. Paths are relative to `studio/`.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| DHL-KI-01 | Risk | Each dead-letter read waits about 3 seconds for its consumer group to form | DHL-NFR-02 |
| DHL-KI-02 | Departure | An editor with preview access gets the side sheet, not the event detail page | DHL-FR-02 |

## DHL-KI-01. Each dead-letter read waits about 3 seconds for its consumer group to form

- **Symptom.** A page of the dead-letter browser, and opening one record's content, each take at least about 3 seconds, so a page cannot load within DHL-NFR-02's 3 seconds.
- **Cause.** `createDeadLetterReader` in `src/features/data-health/model/deadLetterReader.ts` gives each read a new consumer group, as DHL-FR-08 asks, because kafkajs cannot assign partitions by hand. The broker holds the first join of a new group for `group.initial.rebalance.delay.ms`, 3000 ms by default. The AWS Free Plan cluster's `Kafka` resource in `infra/k8s/data/kafka.yaml` does not set it.
- **Evidence.** Inferred from the broker default and the manifest. Not measured on the cluster.
- **Fix.** Set `group.initial.rebalance.delay.ms: 0` in the `Kafka` resource's `config`. The reader's groups each have one member, so the delay buys nothing. The change rolls the single broker, so it waits for the owner's go-ahead.

## DHL-KI-02. An editor with preview access gets the side sheet, not the event detail page

- **Symptom.** On `/v2/data/events`, an admin's row opens `/v2/data/events/[id]`. Every editor's row opens the read-only side sheet, including an editor whose preview flag is true, who should get the detail page.
- **Cause.** `app/v2/data/events/page.tsx` passes `openDetail={admin}` to `EventCatalog`. The preview check `isPreviewViewer` exists in `src/shared/auth/preview.ts`, but the page does not call it. Every admin is a preview viewer, so admins are right.
- **Evidence.** Read from the code at `94bb994`.
- **Fix.** Pass `openDetail` from `isPreviewViewer`.
