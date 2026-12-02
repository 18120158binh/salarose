#!/usr/bin/env bash
# Checks which jobs restore-check.sh restores and how it picks each job's previous commit, in a throwaway git
# repository, without docker or a build. Needs git; CI runs it before the restore.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(mktemp -d)
trap 'rm -rf "$repo"' EXIT
git -C "$repo" init -q -b base
git -C "$repo" config user.email test@example.com
git -C "$repo" config user.name test
mkdir -p "$repo/event-processor/scripts" "$repo/infra/k8s/envs/aws-free-plan" "$repo/infra/k8s/apps/flink-common" \
  "$repo/infra/k8s/apps/flink-parse" "$repo/infra/k8s/apps/flink-sinks" "$repo/infra/k8s/apps/web"
cp "$here/restore-check.sh" "$repo/event-processor/scripts/"

deployment() {
  printf 'apiVersion: flink.apache.org/v1beta1\nkind: FlinkDeployment\nmetadata:\n  name: %s\nspec:\n  job:\n    entryClass: %s\n' \
    "$2" "$3" >"$repo/infra/k8s/apps/$1"
}
# flink-common is a component the overlay does not list, and web holds no FlinkDeployment.
deployment flink-common/common.yaml all-jobs ''
deployment flink-parse/event-parse-job.yaml event-parse-job com.example.EventParseJob
deployment flink-sinks/state-machine-job.yaml state-machine-job com.example.StateMachineJob
deployment flink-sinks/outbox-job.yaml outbox-job com.example.OutboxJob
printf 'apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: studio\n' >"$repo/infra/k8s/apps/web/studio.yaml"

commit() { git -C "$repo" add -A && git -C "$repo" commit -qm "$1" && git -C "$repo" rev-parse HEAD; }
overlay() {
  printf 'resources:\n  - ../../platform\n  - ../../apps/flink-sinks\n  - ../../apps/flink-parse\n  - ../../apps/web\n' \
    >"$repo/infra/k8s/envs/aws-free-plan/kustomization.yaml"
  printf 'images:\n  - name: cdp/flink-jobs\n    newName: registry/cdp/flink-jobs\n    newTag: sha-%s\n' "$1" \
    >>"$repo/infra/k8s/envs/aws-free-plan/kustomization.yaml"
}
resolve() { BASE_REF=base RESTORE_CHECK_RESOLVE_ONLY=1 GITHUB_ACTIONS='' bash "$repo/event-processor/scripts/restore-check.sh" "$@" 2>&1; }

failures=0
expect() {
  local name=$1 want=$2 got=$3
  if grep -qF -- "$want" <<<"$got"; then
    echo "ok: $name"
  else
    echo "FAIL: $name: want '$want' in:" >&2
    echo "$got" >&2
    failures=$((failures + 1))
  fi
}
reject() {
  local name=$1 unwanted=$2 got=$3
  if grep -qF -- "$unwanted" <<<"$got"; then
    echo "FAIL: $name: did not want '$unwanted' in:" >&2
    echo "$got" >&2
    failures=$((failures + 1))
  else
    echo "ok: $name"
  fi
}

running=$(commit "running image")

overlay "${running:0:12}"
commit "tag the running image" >/dev/null
out=$(resolve)
expect "a tag in the history resolves to its commit" "previous commit of event-parse-job (com.example.EventParseJob): $running" "$out"
expect "every FlinkDeployment of a listed app is restored" "previous commit of state-machine-job (com.example.StateMachineJob): $running" "$out"
expect "a second deployment in one app is restored" "previous commit of outbox-job (com.example.OutboxJob): $running" "$out"
reject "a component the overlay does not list is skipped" "all-jobs" "$out"
reject "an app without a FlinkDeployment is skipped" "studio" "$out"

echo pinned >"$repo/marker"
pinned=$(commit "an image pinned for event parse")
printf '    image: registry/cdp/flink-jobs:sha-%s\n' "${pinned:0:12}" >"$repo/infra/k8s/apps/flink-parse/pin-image.yaml"
commit "pin the parse image" >/dev/null
out=$(resolve)
expect "the pin wins over the overlay for its app" "previous commit of event-parse-job (com.example.EventParseJob): $pinned" "$out"
expect "the pin leaves other apps on the overlay" "previous commit of outbox-job (com.example.OutboxJob): $running" "$out"
git -C "$repo" rm -q "$repo/infra/k8s/apps/flink-parse/pin-image.yaml"

overlay d6d59d45c02c
head=$(commit "tag an image from a rewritten history")
out=$(resolve || true)
expect "a tag outside the history warns" "WARNING: the running image's commit d6d59d45c02c is not in this repository" "$out"
expect "a tag outside the history falls back to the base ref" "previous commit of state-machine-job (com.example.StateMachineJob): $head" "$out"

out=$(resolve "$running")
expect "a commit given as an argument applies to every job" "previous commit of outbox-job (com.example.OutboxJob): $running" "$out"
out=$(resolve d6d59d45c02c || true)
expect "a missing commit given as an argument fails" "FAIL: commit d6d59d45c02c is not in this repository" "$out"

printf 'resources:\n  - ../../apps/flink-parse\nimages: []\n' >"$repo/infra/k8s/envs/aws-free-plan/kustomization.yaml"
commit "no flink-jobs tag" >/dev/null
if out=$(resolve); then
  expect "no tag fails" "exit status 1" "exit status 0: $out"
else
  expect "no tag fails" "FAIL: no previous image found for flink-parse on base" "$out"
fi

printf 'resources:\n  - ../../apps/web\n' >"$repo/infra/k8s/envs/aws-free-plan/kustomization.yaml"
commit "no Flink job" >/dev/null
if out=$(resolve); then
  expect "no job fails" "exit status 1" "exit status 0: $out"
else
  expect "no job fails" "FAIL: no Flink job found" "$out"
fi

printf '# job operator accepted-by\nevent-parse-job aaaa1111 test: accepted\n' \
  >"$repo/event-processor/scripts/restore-accepted-state-loss.txt"
printf 'x Skipping savepoint state for operator aaaa1111.\n' >"$repo/accepted.log"
printf 'x Skipping savepoint state for operator aaaa1111.\nx Skipping savepoint state for operator bbbb2222.\n' \
  >"$repo/other.log"
skips() { RESTORE_CHECK_SKIPS_ONLY="$1 $repo/$2" bash "$repo/event-processor/scripts/restore-check.sh" 2>&1; }
out=$(skips event-parse-job accepted.log)
expect "an accepted operator's dropped state passes" "" "$out"
reject "an accepted operator is not reported" "aaaa1111" "$out"
out=$(skips event-parse-job other.log)
expect "another operator's dropped state is reported" "bbbb2222" "$out"
printf 'x Restoring job 1 from Savepoint\n' >"$repo/none.log"
if out=$(skips outbox-job none.log); then
  expect "a log with no skipped state passes" "" "$out"
  reject "a log with no skipped state prints nothing" "0" "$out"
else
  expect "a log with no skipped state exits 0" "exit status 0" "exit status $?: $out"
fi
out=$(skips outbox-job accepted.log)
expect "an acceptance holds only for its own job" "aaaa1111" "$out"

[[ $failures -eq 0 ]] || { echo "$failures failed" >&2; exit 1; }
