"""THR-0006 session-resume uncertainty and reconciliation tests."""
from __future__ import annotations

import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from session_state_model import SessionStateModel, StateConflict


class SessionStateModelTests(unittest.TestCase):
    def setUp(self):
        self.model = SessionStateModel()
        self.model.register_session("session-1", "runtime-A")

    def test_capability_is_not_dispatch_or_success(self):
        self.model.record_capability("session-1", supports_resume=True)
        s = self.model.sessions["session-1"]
        self.assertTrue(s.capability_resume)
        self.assertEqual(s.dispatch_state, "not_requested")
        self.assertEqual(s.observed_state, "not_checked")
        self.assertEqual(len(self.model.events_of("ResumeDispatchResult")), 0)

    def test_dispatch_unknown_is_not_success_and_blocks_new_session(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="unknown",
        )
        s = self.model.sessions["session-1"]
        self.assertEqual(s.dispatch_state, "unknown")
        self.assertEqual(s.observed_state, "unknown")
        self.assertFalse(self.model.can_start_new_session("session-1"))

    def test_duplicate_action_id_cannot_dispatch_twice(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="accepted",
        )
        with self.assertRaises(StateConflict):
            self.model.dispatch_resume(
                "session-1", action_id="action-1",
                process_run_id="run-2", result="accepted",
            )
        self.assertEqual(len(self.model.events_of("ResumeDispatchResult")), 1)

    def test_stale_stopped_query_does_not_clear_unknown(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="unknown",
        )
        self.model.verify_session(
            "session-1", query_id="query-1", process_run_id="run-1",
            source_runtime_id="runtime-A", result="stopped",
            fresh=False, authoritative=True,
        )
        self.assertEqual(self.model.sessions["session-1"].observed_state, "unknown")
        self.assertFalse(self.model.can_start_new_session("session-1"))

    def test_wrong_runtime_query_does_not_clear_unknown(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="unknown",
        )
        self.model.verify_session(
            "session-1", query_id="query-2", process_run_id="run-1",
            source_runtime_id="runtime-B", result="stopped",
            fresh=True, authoritative=True,
        )
        self.assertEqual(self.model.sessions["session-1"].observed_state, "unknown")

    def test_fresh_authoritative_stopped_observation_allows_new_session(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="unknown",
        )
        self.model.verify_session(
            "session-1", query_id="query-3", process_run_id="run-1",
            source_runtime_id="runtime-A", result="stopped",
            fresh=True, authoritative=True,
        )
        self.assertTrue(self.model.can_start_new_session("session-1"))

    def test_human_reconciliation_requires_evidence(self):
        with self.assertRaises(ValueError):
            self.model.reconcile_human(
                "session-1", reconciliation_id="human-1",
                checker="operator", checked_at="2026-12-11T15:00:00Z",
                evidence="", decision="confirmed_stopped",
            )
        self.model.reconcile_human(
            "session-1", reconciliation_id="human-2",
            checker="operator", checked_at="2026-12-11T15:01:00Z",
            evidence="Runtime process list and session status checked",
            decision="confirmed_stopped",
        )
        event = self.model.events_of("SessionUnknownStateReconciled")[-1]
        self.assertEqual(event["checker"], "operator")
        self.assertEqual(event["checked_at"], "2026-12-11T15:01:00Z")
        self.assertTrue(event["evidence"])
        self.assertTrue(self.model.can_start_new_session("session-1"))

    def test_event_sequence_is_append_only_and_fact_types_are_separate(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="accepted",
        )
        self.model.verify_session(
            "session-1", query_id="query-4", process_run_id="run-1",
            source_runtime_id="runtime-A", result="running",
            fresh=True, authoritative=True,
        )
        types = [e["event_type"] for e in self.model.events]
        self.assertEqual(types, [
            "SessionRegistered",
            "RuntimeCapabilityObserved",
            "ResumeDispatchResult",
            "SessionVerificationObserved",
        ])
        self.assertEqual(
            [e["event_sequence"] for e in self.model.events],
            list(range(1, len(self.model.events) + 1)),
        )
        self.assertEqual(len({e["event_id"] for e in self.model.events}), len(self.model.events))

    def test_timeout_or_unknown_verification_never_proves_stopped(self):
        self.model.record_capability("session-1", supports_resume=True)
        self.model.dispatch_resume(
            "session-1", action_id="action-1",
            process_run_id="run-1", result="accepted",
        )
        self.model.verify_session(
            "session-1", query_id="query-timeout", process_run_id="run-1",
            source_runtime_id="runtime-A", result="unknown",
            fresh=True, authoritative=True,
        )
        self.assertEqual(self.model.sessions["session-1"].observed_state, "unknown")
        self.assertFalse(self.model.can_start_new_session("session-1"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
