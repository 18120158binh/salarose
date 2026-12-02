"""Tests for checkpoint_age.py against Flink 2.2 REST responses in fixtures/ (REC-FR-12 acceptance criteria)."""

import contextlib
import copy
import io
import json
import os
import sys
import unittest
import urllib.error
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import checkpoint_age

FIXTURES = Path(__file__).parent / "fixtures"
OVERVIEW = json.loads((FIXTURES / "jobs-overview.json").read_text())
CHECKPOINTS = json.loads((FIXTURES / "checkpoints.json").read_text())
RUNNING_JID = "8f3a2c1d4e5b6a7980a1b2c3d4e5f601"
ACKED_MS = CHECKPOINTS["latest"]["completed"]["latest_ack_timestamp"]
URL = "http://customer-decision-job-rest:8081"


def minutes_after_ack(minutes):
    return ACKED_MS + minutes * 60000


class FakeFlink:
    """Answers GETs from the fixtures and records every URL asked for."""

    def __init__(self, checkpoints=CHECKPOINTS, overview=OVERVIEW, down=False):
        self.responses = {
            f"{URL}/jobs/overview": overview,
            f"{URL}/jobs/{RUNNING_JID}/checkpoints": checkpoints,
        }
        self.down = down
        self.requested = []

    def __call__(self, url):
        self.requested.append(url)
        if self.down:
            raise urllib.error.URLError("connection refused")
        return self.responses[url]


def run(fake, now_ms, *extra):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = checkpoint_age.main([URL, *extra], fetch=fake, now_ms=now_ms)
    return code, out.getvalue() + err.getvalue()


class CheckpointAgeTest(unittest.TestCase):
    def test_checkpoint_61_minutes_old_refuses_the_rollout(self):
        code, output = run(FakeFlink(), minutes_after_ack(61))
        self.assertEqual(code, 1)
        self.assertIn("FAIL", output)
        self.assertIn("older than 60 min", output)
        self.assertIn("Stop the deploy", output)

    def test_checkpoint_59_minutes_old_lets_the_rollout_go_on(self):
        code, output = run(FakeFlink(), minutes_after_ack(59))
        self.assertEqual(code, 0, output)
        self.assertIn("checkpoint 1321 completed 59.0 min ago", output)

    def test_the_check_only_reads_and_never_touches_the_running_job(self):
        fake = FakeFlink()
        run(fake, minutes_after_ack(61))
        self.assertEqual(
            fake.requested,
            [f"{URL}/jobs/overview", f"{URL}/jobs/{RUNNING_JID}/checkpoints"],
        )

    def test_finished_jobs_are_not_checked(self):
        fake = FakeFlink()
        run(fake, minutes_after_ack(1))
        self.assertNotIn(
            f"{URL}/jobs/0b1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e/checkpoints", fake.requested
        )

    def test_a_job_without_a_completed_checkpoint_refuses_the_rollout(self):
        checkpoints = copy.deepcopy(CHECKPOINTS)
        checkpoints["latest"]["completed"] = None
        code, output = run(FakeFlink(checkpoints=checkpoints), minutes_after_ack(1))
        self.assertEqual(code, 1)
        self.assertIn("no completed checkpoint", output)

    def test_an_unreachable_jobmanager_refuses_the_rollout(self):
        code, output = run(FakeFlink(down=True), minutes_after_ack(1))
        self.assertEqual(code, 1)
        self.assertIn("cannot read /jobs/overview", output)

    def test_a_jobmanager_with_no_running_job_refuses_the_rollout(self):
        overview = {
            "jobs": [job for job in OVERVIEW["jobs"] if job["state"] != "RUNNING"]
        }
        code, output = run(FakeFlink(overview=overview), minutes_after_ack(1))
        self.assertEqual(code, 1)
        self.assertIn("no running job", output)

    def test_max_age_can_be_tightened(self):
        code, _ = run(FakeFlink(), minutes_after_ack(31), "--max-age-minutes", "30")
        self.assertEqual(code, 1)


if __name__ == "__main__":
    unittest.main()
