#!/usr/bin/env bash
# For every Flink job the environment runs, the image the job runs in production writes a savepoint, and the image
# this checkout builds restores it. Each version runs as the cluster runs it: its own flink-jobs image, built by the
# same Dockerfiles, in application mode with a JobManager and a TaskManager container, RocksDB, and
# allowNonRestoredState off. Kafka and Postgres run beside them. Needs docker, python3, git history, and Java 21 for the
# builds.
#
#   bash event-processor/scripts/restore-check.sh [<previous commit>]
#
# The jobs are the FlinkDeployments, with their entry classes, in the apps that the environment overlay on BASE_REF
# (default origin/deploy/aws-free-plan) lists. Without an argument, each job's previous commit is its image on
# BASE_REF: the pin in its app's pin-image.yaml while one exists, or else the flink-jobs tag of the overlay. Each
# commit is built once. A job passes when its new JobManager logs "Restoring job ... from Savepoint" for its savepoint,
# the job is RUNNING, and it completes a checkpoint after the restore. The check runs the jobs one after another and
# fails on the first that does not pass.
#
# When a commit is not in this repository, as with an image built before the history was rewritten, that previous
# commit falls back to BASE_REF itself, with a warning. The restore still runs. RESTORE_CHECK_RESOLVE_ONLY=1 prints
# each job's previous commit and exits; test-restore-check.sh uses it.
#
# A decision can accept the loss of one operator's state (the state recovery contract's failure handling). Each line of
# restore-accepted-state-loss.txt names a job, the operator id whose state is dropped, and who accepted the loss. A job
# with such a line restores with allowNonRestoredState, and the check then fails if Flink skipped the state of any
# operator the file does not name for that job, so every other break still fails. RESTORE_CHECK_SKIPS_ONLY="<job>
# <JobManager log>" prints the skipped operators the file does not accept for the job and exits; the test uses it.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
BASE_REF=${BASE_REF:-origin/deploy/aws-free-plan}
PG_IMAGE=${PG_IMAGE:-postgres:16}
KAFKA_IMAGE=${KAFKA_IMAGE:-apache/kafka:3.9.1}
TIMEOUT=${RESTORE_TIMEOUT:-240}
RUN=restore-check-$$
OVERLAY=infra/k8s/envs/aws-free-plan/kustomization.yaml
ACCEPTED="$ROOT/event-processor/scripts/restore-accepted-state-loss.txt"
fail() { echo "FAIL: $*" >&2; exit 1; }

# Prints the operator ids whose state loss a decision accepted for one job.
accepted_operators() {
  [[ -f $ACCEPTED ]] || return 0
  awk -v job="$1" '!/^ *#/ && NF >= 2 && $1 == job { print $2 }' "$ACCEPTED"
}

# Prints each operator whose savepoint state Flink skipped, as its log says, that no accepted loss names for the job.
unaccepted_skips() {
  local accepted operator
  accepted=$(accepted_operators "$1")
  # Most restores skip nothing, and grep then exits 1, which pipefail would turn into a failure.
  { grep -o 'Skipping savepoint state for operator [0-9a-f]*' <<<"$2" || true; } | awk '{ print $NF }' | sort -u \
    | while read -r operator; do
      grep -qx "$operator" <<<"$accepted" || echo "$operator"
    done
}

if [[ -n ${RESTORE_CHECK_SKIPS_ONLY:-} ]]; then
  read -r skips_job skips_log <<<"$RESTORE_CHECK_SKIPS_ONLY"
  unaccepted_skips "$skips_job" "$(cat "$skips_log")"
  exit 0
fi

explicit=${1:-}
if [[ -n $explicit ]]; then
  git -C "$ROOT" rev-parse -q --verify "$explicit^{commit}" >/dev/null || fail "commit $explicit is not in this repository"
fi

# Prints "<job> <entry class>" for each FlinkDeployment in the apps the overlay lists.
list_jobs() {
  local app file
  git -C "$ROOT" show "$BASE_REF:$OVERLAY" | sed -n 's|^ *- \.\./\.\./apps/\([a-z0-9-]*\)$|\1|p' | while read -r app; do
    git -C "$ROOT" ls-tree --name-only "$BASE_REF:infra/k8s/apps/$app" | grep '\.yaml$' | while read -r file; do
      git -C "$ROOT" show "$BASE_REF:infra/k8s/apps/$app/$file" | awk -v app="$app" '
        /^kind: FlinkDeployment$/ { deployment = 1 }
        deployment && /^  name: / && !name { name = $2 }
        deployment && /^ *entryClass: / { entry = $2 }
        END { if (deployment && name && entry) print app, name, entry }'
    done
  done
}

# Prints the commit of the image an app runs on BASE_REF.
running_commit() {
  local app=$1 pin="$BASE_REF:infra/k8s/apps/$1/pin-image.yaml" previous="" missing
  if git -C "$ROOT" cat-file -e "$pin" 2>/dev/null; then
    previous=$(git -C "$ROOT" show "$pin" | sed -n 's/^ *image: .*flink-jobs:sha-\([0-9a-f]*\)$/\1/p')
  fi
  if [[ -z $previous ]]; then
    previous=$(git -C "$ROOT" show "$BASE_REF:$OVERLAY" \
      | sed -n '/name: cdp\/flink-jobs$/,/newTag/s/^ *newTag: sha-\([0-9a-f]*\)$/\1/p')
  fi
  [[ -n $previous ]] || fail "no previous image found for $app on $BASE_REF"
  if ! git -C "$ROOT" rev-parse -q --verify "$previous^{commit}"; then
    missing=$previous
    previous=$(git -C "$ROOT" rev-parse --verify "$BASE_REF^{commit}")
    local warning="the running image's commit $missing is not in this repository; restoring from $BASE_REF ($previous) instead"
    echo "WARNING: $warning" >&2
    [[ -z ${GITHUB_ACTIONS:-} ]] || echo "::warning title=flink-restore fallback::$warning" >&2
    echo "$previous"
  fi
}

jobs=$(list_jobs)
[[ -n $jobs ]] || fail "no Flink job found in $OVERLAY on $BASE_REF"
declare -A previous_of
while read -r app job entry; do
  if [[ -n $explicit ]]; then
    previous_of[$job]=$(git -C "$ROOT" rev-parse --verify "$explicit^{commit}")
  else
    previous_of[$job]=$(running_commit "$app")
  fi
  echo "previous commit of $job ($entry): ${previous_of[$job]}"
done <<<"$jobs"
[[ -z ${RESTORE_CHECK_RESOLVE_ONLY:-} ]] || exit 0

WORK=$(mktemp -d)
cleanup() {
  docker ps -aq --filter "name=^$RUN-" | xargs -r docker rm -f >/dev/null 2>&1 || true
  docker network rm "$RUN" >/dev/null 2>&1 || true
  for tree in "$WORK"/previous-*; do
    [[ -d $tree ]] && git -C "$ROOT" worktree remove --force "$tree" >/dev/null 2>&1 || true
  done
  # The Flink containers write the savepoints as their own user.
  docker run --rm -v "$WORK:/work" "$PG_IMAGE" rm -rf /work/savepoints >/dev/null 2>&1 || true
  rm -rf "$WORK" || true
}
trap cleanup EXIT

# The two Docker builds of build-images.yml, from a checkout's event-processor.
build_image() {
  local module=$1 tag=$2
  (cd "$module" && ./mvnw -B -q package -DskipTests)
  docker build -q -t "$tag-base" -f "$module/Dockerfile" "$module" >/dev/null
  docker build -q --build-arg "BASE_IMAGE=$tag-base" -t "$tag" -f "$module/Dockerfile.jobs" "$module" >/dev/null
}
for commit in $(printf '%s\n' "${previous_of[@]}" | sort -u); do
  git -C "$ROOT" worktree add --detach "$WORK/previous-$commit" "$commit" >/dev/null
  build_image "$WORK/previous-$commit/event-processor" "$RUN-old-$commit"
done
build_image "$ROOT/event-processor" "$RUN-new"

docker network create "$RUN" >/dev/null
docker run -d --name "$RUN-pg" --network "$RUN" --network-alias pg -e POSTGRES_PASSWORD=restore \
  -e POSTGRES_DB=auroracy "$PG_IMAGE" -c wal_level=logical -c max_replication_slots=16 -c max_wal_senders=16 >/dev/null
docker run -d --name "$RUN-kafka" --network "$RUN" --network-alias kafka \
  -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
  -e KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093 -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://kafka:9092 \
  -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
  -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT \
  -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
  -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 "$KAFKA_IMAGE" >/dev/null

for _ in $(seq 60); do
  docker exec "$RUN-pg" pg_isready -U postgres -d auroracy >/dev/null 2>&1 && break
  sleep 1
done
docker exec -i "$RUN-pg" psql -q -v ON_ERROR_STOP=1 -U postgres -d auroracy <"$ROOT/infra/db/schema.sql" >/dev/null 2>&1
# Every topic a job reads, under the jobs' default names.
for topic in snowplow.good.events.restore ingestion-api-events snowplow-parsed snowplow-parsed-dead-letters \
  customer-profile-mutations journey-engine-matched-events journey-engine-segment-checks \
  segment-membership-changes journey-engine-outbound-noti identity-merges; do
  for _ in $(seq 30); do
    docker exec "$RUN-kafka" /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create \
      --if-not-exists --topic "$topic" >/dev/null 2>&1 && break
    sleep 2
  done
done

mkdir -p "$WORK/savepoints" && chmod 777 "$WORK/savepoints"
job_env=(-e KAFKA_BROKERS=kafka:9092 -e DB_HOST=pg -e DB_PORT=5432 -e DB_USER=postgres -e DB_PASSWORD=restore
  -e DB_DATABASE=auroracy -e CHECKPOINT_INTERVAL=2s)

# Starts one version of a job: a JobManager in application mode and one TaskManager. The version is a container
# name such as event-parse-job-old.
start_version() {
  local version=$1 image=$2 entry=$3 savepoints=$4
  shift 4
  local properties="jobmanager.rpc.address: $RUN-$version-jm
state.backend.type: rocksdb
execution.checkpointing.savepoint-dir: file:///savepoints
taskmanager.numberOfTaskSlots: 8
parallelism.default: 1
jobmanager.memory.process.size: 1024m
taskmanager.memory.process.size: 1600m"
  docker run -d --name "$RUN-$version-jm" --network "$RUN" -v "$savepoints:/savepoints" "${job_env[@]}" \
    -e "FLINK_PROPERTIES=$properties" "$image" standalone-job --job-classname "$entry" "$@" >/dev/null
  docker run -d --name "$RUN-$version-tm" --network "$RUN" -v "$savepoints:/savepoints" "${job_env[@]}" \
    -e "FLINK_PROPERTIES=$properties" "$image" taskmanager >/dev/null
}

rest() {
  local version=$1 path=$2 body=${3:-}
  if [[ -n $body ]]; then
    docker exec "$RUN-$version-jm" wget -qO- --header=Content-Type:application/json --post-data="$body" \
      "http://localhost:8081$path"
  else
    docker exec "$RUN-$version-jm" wget -qO- "http://localhost:8081$path"
  fi
}
json() { python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1], {}, {'d': d}))" "$1"; }

# Prints the job id once the job is RUNNING and has completed a checkpoint.
await_checkpoint() {
  local version=$1 job="" completed log
  for _ in $(seq "$TIMEOUT"); do
    log=$(docker logs "$RUN-$version-jm" 2>&1)
    if grep -q "Cannot map" <<<"$log"; then
      grep -m1 -o "Cannot map checkpoint/savepoint state for operator [0-9a-f]*" <<<"$log" >&2
      fail "$version did not restore"
    fi
    if grep -q "StateMigrationException" <<<"$log"; then
      grep -m1 "StateMigrationException" <<<"$log" | cut -c1-300 >&2
      fail "$version cannot read its state with the new serializer"
    fi
    job=$(rest "$version" /jobs/overview 2>/dev/null \
      | json "next((j['jid'] for j in d['jobs'] if j['state'] == 'RUNNING'), '')" 2>/dev/null || true)
    if [[ -n $job ]]; then
      completed=$(rest "$version" "/jobs/$job/checkpoints" 2>/dev/null | json "d['counts']['completed']" 2>/dev/null || echo 0)
      if [[ $completed -gt 0 ]]; then
        echo "$job"
        return
      fi
    fi
    sleep 1
  done
  docker logs "$RUN-$version-jm" 2>&1 | tail -30 >&2
  # A task's own exception, such as a source that cannot read its topic, is in the TaskManager log.
  echo "--- $version TaskManager: last exceptions" >&2
  docker logs "$RUN-$version-tm" 2>&1 | grep -E "Exception|Caused by" | tail -20 >&2 || true
  fail "$version completed no checkpoint within ${TIMEOUT}s"
}

# The running build of one job writes a savepoint, and the new build restores it.
check_job() {
  local name=$1 entry=$2 commit=$3 old=$1-old new=$1-new savepoints="$WORK/savepoints/$1"
  mkdir -p "$savepoints" && chmod 777 "$savepoints"
  start_version "$old" "$RUN-old-$commit" "$entry" "$savepoints"
  local old_job
  old_job=$(await_checkpoint "$old")
  echo "$old: job $old_job is RUNNING with a completed checkpoint"
  local trigger savepoint="" written status
  trigger=$(rest "$old" "/jobs/$old_job/stop" '{"targetDirectory":"file:///savepoints","drain":false}' | json "d['request-id']")
  for _ in $(seq "$TIMEOUT"); do
    # An application-mode JobManager exits once its job stops, so the savepoint on disk is the fallback.
    written=$(find "$savepoints" -maxdepth 1 -name "savepoint-*" -type d 2>/dev/null | head -1)
    if [[ -n $written && -f $written/_metadata ]]; then
      savepoint="file:/savepoints/$(basename "$written")"
      break
    fi
    status=$(rest "$old" "/jobs/$old_job/savepoints/$trigger" 2>/dev/null | json "d['status']['id']" 2>/dev/null || true)
    if [[ $status == COMPLETED ]]; then
      savepoint=$(rest "$old" "/jobs/$old_job/savepoints/$trigger" | json "d['operation'].get('location', '')")
      [[ -n $savepoint ]] || fail "$old: stop with savepoint failed: $(rest "$old" "/jobs/$old_job/savepoints/$trigger")"
      break
    fi
    sleep 1
  done
  [[ -n $savepoint ]] || fail "$old: no savepoint within ${TIMEOUT}s"
  echo "$old: stopped with savepoint $savepoint"
  docker rm -f "$RUN-$old-jm" "$RUN-$old-tm" >/dev/null

  local restore=(--fromSavepoint "$savepoint")
  [[ -z $(accepted_operators "$name") ]] || restore+=(--allowNonRestoredState)
  start_version "$new" "$RUN-new" "$entry" "$savepoints" "${restore[@]}"
  local new_job restored new_log unaccepted
  new_job=$(await_checkpoint "$new")
  restored=$(rest "$new" "/jobs/$new_job/checkpoints" | json "(d['latest'].get('restored') or {}).get('external_path', '')")
  new_log=$(docker logs "$RUN-$new-jm" 2>&1)
  grep -m1 "Restoring job .* from Savepoint" <<<"$new_log" || fail "$new: the JobManager logged no restore"
  [[ $(basename "$restored") == "$(basename "$savepoint")" ]] || fail "$new: restored '$restored', not $savepoint"
  unaccepted=$(unaccepted_skips "$name" "$new_log")
  [[ -z $unaccepted ]] || fail "$new: dropped the state of operator(s) $(echo $unaccepted), which no accepted loss names"
  if [[ -n $(accepted_operators "$name") ]] && ! grep -q "Skipping savepoint state for operator" <<<"$new_log"; then
    echo "note: $name dropped no state; its lines in $(basename "$ACCEPTED") no longer apply and can go"
  fi
  echo "ok: $name restored $savepoint, is RUNNING, and completed a checkpoint"
  docker rm -f "$RUN-$new-jm" "$RUN-$new-tm" >/dev/null
}

# Read on its own descriptor, so that no command in a check reads the job list.
while read -r -u 3 _ job entry; do
  check_job "$job" "$entry" "${previous_of[$job]}"
done 3<<<"$jobs"
echo "ok: every job restored its running build's savepoint"
