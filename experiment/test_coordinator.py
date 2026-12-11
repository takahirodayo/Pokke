"""Second-stage acceptance tests for the Fake Runtime harness.

Run: python experiment/test_coordinator.py
All failure cases are expected outcomes; this script itself exits non-zero only
when the Coordinator fails to detect/handle one of them.
"""
from __future__ import annotations

import hashlib
import json
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from coordinator import RuntimeFailure, execute_parallel, execute_runtime

RESULT_PATH = pathlib.Path(__file__).resolve().parent / "result.json"


class RecordingResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.records = []

    def addSuccess(self, test):
        super().addSuccess(test)
        self.records.append({"test": test.id(), "status": "passed"})

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self.records.append({"test": test.id(), "status": "failed", "detail": self._exc_info_to_string(err, test)})

    def addError(self, test, err):
        super().addError(test, err)
        self.records.append({"test": test.id(), "status": "error", "detail": self._exc_info_to_string(err, test)})


class CoordinatorPhase2Tests(unittest.TestCase):
    def test_nonzero_exit_is_rejected_without_retry(self):
        with self.assertRaises(RuntimeFailure) as caught:
            execute_runtime("fault-nonzero", {"request": "test"}, fault="nonzero")
        self.assertEqual(caught.exception.kind, "nonzero_exit")
        self.assertEqual(caught.exception.returncode, 7)
        self.assertEqual(caught.exception.launch_count, 1)

    def test_malformed_json_is_rejected(self):
        with self.assertRaises(RuntimeFailure) as caught:
            execute_runtime("fault-malformed", {"request": "test"}, fault="malformed")
        self.assertEqual(caught.exception.kind, "invalid_json")
        self.assertEqual(caught.exception.launch_count, 1)

    def test_design_output_is_actually_handed_to_review(self):
        request = {"request": "design a small test", "spec_snapshot": "spec-v1"}
        design = execute_runtime("design", request).response
        review_input = {
            "request": request["request"],
            "spec_snapshot": request["spec_snapshot"],
            "design_ref": design["output"],
        }
        review = execute_runtime("review", review_input).response
        self.assertEqual(review["input"]["design_ref"], design["output"])
        self.assertEqual(review["input"], review_input)

    def test_independent_review_receives_only_allowlisted_snapshot(self):
        independent_input = {
            "request": "review the requirement independently",
            "spec_snapshot": "requirement-v1",
            "context_snapshot_id": "snapshot-independent-001",
        }
        digest = hashlib.sha256(
            json.dumps(independent_input, sort_keys=True).encode("utf-8")
        ).hexdigest()
        result = execute_runtime("independent-review", independent_input).response
        self.assertEqual(set(result["input"]), {
            "request", "spec_snapshot", "context_snapshot_id"
        })
        self.assertNotIn("design_output", result["input"])
        self.assertNotIn("other_reviews", result["input"])
        self.assertEqual(
            hashlib.sha256(json.dumps(result["input"], sort_keys=True).encode("utf-8")).hexdigest(),
            digest,
        )

    def test_timeout_is_detected_and_not_retried(self):
        with self.assertRaises(RuntimeFailure) as caught:
            execute_runtime("fault-slow", {"request": "test"}, timeout=0.05, fault="slow")
        self.assertEqual(caught.exception.kind, "timeout")
        self.assertEqual(caught.exception.launch_count, 1)

    def test_duplicate_response_is_rejected(self):
        with self.assertRaises(RuntimeFailure) as caught:
            execute_runtime("fault-duplicate", {"request": "test"}, fault="duplicate")
        self.assertEqual(caught.exception.kind, "duplicate_response")
        self.assertEqual(caught.exception.launch_count, 1)

    def test_dispatch_unknown_is_recorded_without_retry(self):
        with self.assertRaises(RuntimeFailure) as caught:
            execute_runtime(
                "fault-response-loss", {"request": "test"},
                simulate_response_loss=True,
            )
        self.assertEqual(caught.exception.kind, "dispatch_unknown")
        self.assertEqual(caught.exception.launch_count, 1)

    def test_parallel_processes_overlap(self):
        results = execute_parallel([
            ("design-parallel", {"request": "design"}),
            ("review-parallel", {"request": "review"}),
        ])
        self.assertEqual(len(results), 2)
        overlap = max(r.started_at for r in results) < min(r.finished_at for r in results)
        self.assertTrue(overlap, "Fake Runtime processes did not overlap")

    def test_deterministic_response_is_reproducible(self):
        payload = {"request": "same input", "spec_snapshot": "same spec"}
        first = execute_runtime("reproducibility", payload).response
        second = execute_runtime("reproducibility", payload).response
        self.assertEqual(first, second)


def main() -> int:
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(CoordinatorPhase2Tests)
    runner = unittest.TextTestRunner(verbosity=2, resultclass=RecordingResult)
    result = runner.run(suite)
    records = getattr(result, "records", [])
    report = {
        "experiment": "THR-0006 Fake Runtime phase 2",
        "environment": {"python": sys.version.split()[0], "platform": sys.platform},
        "summary": {
            "tests": result.testsRun,
            "failures": len(result.failures),
            "errors": len(result.errors),
            "successful": result.wasSuccessful(),
        },
        "tests": records,
    }
    RESULT_PATH.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    raise SystemExit(main())
