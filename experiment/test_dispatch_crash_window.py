"""Real child-process crash-window experiment for THR-0006 (Linux CI)."""
from __future__ import annotations

import json
import pathlib
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parent


class DispatchCrashWindowTests(unittest.TestCase):
    def test_child_can_finish_after_coordinator_crashes_without_result_record(self):
        with tempfile.TemporaryDirectory(prefix="pokke-dispatch-unknown-") as tmp:
            tmp_path = pathlib.Path(tmp)
            event_log = tmp_path / "events.json"
            marker = tmp_path / "child-completed.txt"

            coordinator = subprocess.run(
                [
                    sys.executable,
                    str(ROOT / "dispatch_crash_parent.py"),
                    str(event_log),
                    str(marker),
                ],
                timeout=3,
                check=False,
            )

            self.assertEqual(coordinator.returncode, 91, "coordinator did not hit the deliberate crash point")
            self.assertTrue(event_log.exists(), "dispatch intent was not persisted")
            events = json.loads(event_log.read_text(encoding="utf-8"))
            self.assertEqual(len(events), 1)
            self.assertEqual(events[0]["event_type"], "ActionDispatchRequested")
            self.assertEqual(events[0]["action_id"], "action-crash-window-001")
            self.assertEqual(events[0]["process_run_id"], "process-run-crash-window-001")
            self.assertFalse(
                any(e["event_type"] == "ActionDispatchResult" for e in events),
                "crashed coordinator unexpectedly persisted a dispatch result",
            )

            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not marker.exists():
                time.sleep(0.02)

            self.assertTrue(
                marker.exists(),
                "child process did not complete after coordinator exited",
            )
            self.assertEqual(len(events), 1, "same ActionId must not be automatically retried")
            self.assertIn("completed after coordinator process exited", marker.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
