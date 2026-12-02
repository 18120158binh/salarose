#!/usr/bin/env python3
"""Refuses a rollout when a Flink job's last completed checkpoint is too old (REC-FR-12).

Reads each JobManager's REST API: `/jobs/overview` for its jobs, then `/jobs/<jid>/checkpoints` for every job
that is not in a terminal state. A job passes when `latest.completed.latest_ack_timestamp` is at most
`--max-age-minutes` old. A job with no completed checkpoint, or a JobManager that cannot be read, fails too:
the check cannot show that the state it would restore is fresh.

Exit status: 0 when every job passes, 1 when any fails, 2 on bad arguments. It only reads; it never stops,
cancels, or savepoints a job, so the running jobs keep running whatever it prints.

    python3 checkpoint_age.py http://localhost:8081 [http://localhost:8082 ...] [--max-age-minutes 60]
"""

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass

DEFAULT_MAX_AGE_MINUTES = 60
# JobStatus values in which a job holds no running state to roll.
TERMINAL_STATES = {"FINISHED", "CANCELED", "FAILED", "SUSPENDED"}


@dataclass(frozen=True)
class Verdict:
    url: str
    job: str
    ok: bool
    reason: str


def fetch_json(url, timeout=10):
    with urllib.request.urlopen(url, timeout=timeout) as response:
        return json.load(response)


def check_job(url, job, checkpoints, now_ms, max_age_ms):
    label = f"{job.get('name', '?')} ({job.get('jid', '?')})"
    completed = (checkpoints.get("latest") or {}).get("completed")
    if not completed or not isinstance(completed.get("latest_ack_timestamp"), int):
        return Verdict(url, label, False, "no completed checkpoint")
    age_ms = now_ms - completed["latest_ack_timestamp"]
    minutes = age_ms / 60000
    detail = f"checkpoint {completed.get('id', '?')} completed {minutes:.1f} min ago"
    if age_ms > max_age_ms:
        return Verdict(
            url, label, False, f"{detail}, older than {max_age_ms // 60000} min"
        )
    return Verdict(url, label, True, detail)


def check_cluster(url, now_ms, max_age_ms, fetch=fetch_json):
    base = url.rstrip("/")
    try:
        jobs = fetch(f"{base}/jobs/overview").get("jobs", [])
    except (urllib.error.URLError, OSError, ValueError) as error:
        return [Verdict(url, "-", False, f"cannot read /jobs/overview: {error}")]
    live = [job for job in jobs if job.get("state") not in TERMINAL_STATES]
    if not live:
        return [Verdict(url, "-", False, "no running job")]
    verdicts = []
    for job in live:
        try:
            checkpoints = fetch(f"{base}/jobs/{job['jid']}/checkpoints")
        except (urllib.error.URLError, OSError, ValueError, KeyError) as error:
            verdicts.append(
                Verdict(
                    url,
                    job.get("name", "?"),
                    False,
                    f"cannot read checkpoints: {error}",
                )
            )
            continue
        verdicts.append(check_job(url, job, checkpoints, now_ms, max_age_ms))
    return verdicts


def main(argv=None, fetch=fetch_json, now_ms=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "urls", nargs="+", help="Flink REST base URL of each JobManager"
    )
    parser.add_argument("--max-age-minutes", type=int, default=DEFAULT_MAX_AGE_MINUTES)
    args = parser.parse_args(argv)
    if args.max_age_minutes <= 0:
        parser.error("--max-age-minutes must be positive")
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    max_age_ms = args.max_age_minutes * 60000

    verdicts = [
        v for url in args.urls for v in check_cluster(url, now_ms, max_age_ms, fetch)
    ]
    for v in verdicts:
        print(f"{'ok  ' if v.ok else 'FAIL'} {v.url} {v.job}: {v.reason}")
    if all(v.ok for v in verdicts):
        print("All checkpoints are fresh. The rollout may go on.")
        return 0
    print(
        "Stop the deploy: do not roll any job. Tell the operator which job failed and why.",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())
