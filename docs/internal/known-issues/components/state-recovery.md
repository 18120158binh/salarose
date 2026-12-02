---
title: State recovery known issues
contract: ../../architecture/components/state-recovery.md
updated: 2026-12-02
verified_at: a29730c
---

# State recovery known issues

Java paths are relative to `event-processor/src/main/java/com/cdp/platform/`. Each job's manifest is in `infra/k8s/apps/flink-*/`, and `infra/k8s/apps/flink-common/common.yaml` holds what they share.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| REC-KI-05 | Risk | No copy of the raw events outlives Kafka's retention | REC-FR-08, REC-FR-13, REC-FR-14, REC-FR-15, REC-NFR-03 |
| REC-KI-06 | Risk | No deploy checks the age of the last completed checkpoint before it rolls | REC-FR-12 |
| REC-KI-07 | Risk | The CI restore test restores the base branch's savepoints, not production's | REC-FR-06 |

## REC-KI-05. No copy of the raw events outlives Kafka's retention

- **Symptom.** A job that loses every savepoint can rebuild only from what Kafka still holds, 72 hours at most, and from the Postgres projection. Journey progress older than that is lost.
- **Cause.** The lakehouse sink is not built, so nothing writes `raw_events`, `internal_events`, or `change_history`. The collector's and the API's topics keep 72 hours (`infra/k8s/data/kafka.yaml`). No rebuild run exists, so nothing records a cut, fires timers in event time, or raises a rebuild epoch.
- **Evidence.** Read from the manifests at `a29730c`.
- **Fix direction.** Build the [lakehouse sink](../../architecture/components/lakehouse.md), with its internal events and change history, then the rebuild run of [state recovery](../../architecture/components/state-recovery.md#rebuild-from-raw-events), with its cut, event-time timers, and rebuild epoch.

Tracked in #110.

## REC-KI-06. No deploy checks the age of the last completed checkpoint before it rolls

- **Symptom.** A deploy rolls a job whose checkpoints have failed for hours, and its savepoint, or the checkpoint it falls back to, can be that old.
- **Cause.** The `deploy` skill (`.agents/skills/deploy/SKILL.md`) checks after the rollout that checkpoints complete. Nothing before the rollout reads the last completed checkpoint's time. `infra/k8s/apps/monitoring/pipeline-alerts.yaml` alerts on failed checkpoints, not on their age at a deploy.
- **Evidence.** Read from the skill and the manifests at `218536f`.
- **Fix direction.** Before the rollout, read each job's latest completed checkpoint from the Flink REST API (`/jobs/<id>/checkpoints`), and stop the deploy when it is older than 1 hour.

## REC-KI-07. The CI restore test restores the base branch's savepoints, not production's

- **Symptom.** A change that the base branch's build restores, but the image running in production does not, passes CI and fails at the deploy's restore.
- **Cause.** The overlay on the deploy branch tags `flink-jobs` with `sha-d6d59d45c02c`, built before this repository's history began. `event-processor/scripts/restore-check.sh` cannot check out that commit, so for every job it warns and builds the old image from `BASE_REF` instead. CI then proves base to head, not production to head.
- **Evidence.** The `flink-restore` log of PR #176 (run 46809175413) warns for all five jobs and restores from `49c5bc5`.
- **Fix direction.** The next deploy from this history tags an image whose commit is in the repository, and the check then builds each job's running image again.
