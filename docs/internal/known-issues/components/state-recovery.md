---
title: State recovery known issues
contract: ../../architecture/components/state-recovery.md
updated: 2026-12-02
verified_at: 94bb994
---

# State recovery known issues

Java paths are relative to `event-processor/src/main/java/com/cdp/platform/`. Each job's manifest is in `infra/k8s/apps/flink-*/`, and `infra/k8s/apps/flink-common/common.yaml` holds what they share.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| REC-KI-05 | Risk | No copy of the raw events outlives Kafka's retention | REC-FR-08, REC-FR-13, REC-FR-14, REC-FR-15, REC-NFR-03 |
| REC-KI-06 | Risk | A push to the deploy branch outside the deploy skill rolls without the checkpoint age check | REC-FR-12 |
| REC-KI-07 | Risk | The CI restore test restores the base branch's savepoints, not production's | REC-FR-06 |
| REC-KI-08 | Risk | A deploy refused because the Flink REST API cannot be read alerts no operator | REC-FR-12 |

## REC-KI-05. No copy of the raw events outlives Kafka's retention

- **Symptom.** A job that loses every savepoint can rebuild only from what Kafka still holds, 72 hours at most, and from the Postgres projection. Journey progress older than that is lost.
- **Cause.** The lakehouse sink is not built, so nothing writes `raw_events`, `internal_events`, or `change_history`. The collector's and the API's topics keep 72 hours (`infra/k8s/data/kafka.yaml`). No rebuild run exists, so nothing records a cut, fires timers in event time, or raises a rebuild epoch.
- **Evidence.** Read from the manifests at `a29730c`.
- **Fix direction.** Build the [lakehouse sink](../../architecture/components/lakehouse.md), with its internal events and change history, then the rebuild run of [state recovery](../../architecture/components/state-recovery.md#rebuild-from-raw-events), with its cut, event-time timers, and rebuild epoch.

Tracked in #110.

## REC-KI-06. A push to the deploy branch outside the deploy skill rolls without the checkpoint age check

- **Symptom.** A merge or push to `deploy/aws-free-plan` that does not go through the `deploy` skill rolls each changed Flink job even when its last completed checkpoint is hours old.
- **Cause.** Only the `deploy` skill runs `.agents/skills/deploy/scripts/checkpoint_age.py`, before it pushes. A push to `deploy/aws-free-plan` starts `.github/workflows/build-images.yml`, which commits the new `newTag` to the overlay, and Argo CD syncs it. Nothing on that path reads the checkpoint age.
- **Evidence.** Read from the skill, `build-images.yml`, and the overlay at `c58e5d4`.
- **Fix direction.** Gate the path every rollout takes: run the same check where the cluster's REST API is reachable, such as an Argo CD PreSync hook in the `cdp` namespace, and fail the sync when a job's checkpoint is older than 1 hour.

## REC-KI-07. The CI restore test restores the base branch's savepoints, not production's

- **Symptom.** A change that the base branch's build restores, but the image running in production does not, passes CI and fails at the deploy's restore.
- **Cause.** The overlay on the deploy branch tags `flink-jobs` with `sha-d6d59d45c02c`, built before this repository's history began. `event-processor/scripts/restore-check.sh` cannot check out that commit, so for every job it warns and builds the old image from `BASE_REF` instead. CI then proves base to head, not production to head.
- **Evidence.** The `flink-restore` log of PR #176 (run 46809175413) warns for all five jobs and restores from `49c5bc5`.
- **Fix direction.** The next deploy from this history tags an image whose commit is in the repository, and the check then builds each job's running image again.

## REC-KI-08. A deploy refused because the Flink REST API cannot be read alerts no operator

- **Symptom.** When the checkpoint age check refuses a rollout because it cannot read a job's checkpoints, only the person running the deploy learns of it. A refusal for an old checkpoint does reach the operator, through the alert below.
- **Cause.** `.agents/skills/deploy/scripts/checkpoint_age.py` (`main`, line 83) prints the failing job and exits `1` when the newest completed checkpoint is older than 1 hour, missing, or unreadable, and the `deploy` skill tells the user. `FlinkCheckpointStalled` in `infra/k8s/apps/monitoring/pipeline-alerts.yaml:80` already fires, at `critical`, on a job whose last completed checkpoint is over 5 minutes old or that has none, so the old-checkpoint case pages long before 1 hour. Nothing fires when the REST API itself cannot be read, and nothing records a refused deploy.
- **Evidence.** Read from the script, the skill, and the alert rules at `94bb994`. Whether `FlinkCheckpointStalled` reaches the on-call operator can only be checked on the cluster.
- **Fix direction.** Have the gate in REC-KI-06's fix raise an alert when it fails, whatever the reason.
