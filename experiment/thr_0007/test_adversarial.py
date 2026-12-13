"""Adversarial boundary tests for THR-0007's isolated contract model.

These tests intentionally distinguish:
- behavior already exercised by the current model;
- known model gaps, marked expectedFailure so CI reports them without
  silently treating them as verified behavior.

This is test-only experiment code, not production Core or a design decision.
"""
import sqlite3
import tempfile
import unittest
from pathlib import Path

from experiment.thr_0007.core import (
    EventStore,
    MemberContext,
    Work,
    WorkState,
    strict_json_object,
)


class TestR1AndDispatchBoundaries(unittest.TestCase):
    def test_stop_confirmation_without_request_is_rejected(self):
        work = Work("w1", "member-a")
        with self.assertRaises(ValueError):
            work.confirm_stop()
        self.assertFalse(work.stop_confirmed)

    def test_repeated_stop_request_is_idempotent(self):
        work = Work("w1", "member-a")
        work.transition(WorkState.IN_PROGRESS)
        work.request_stop()
        work.request_stop()
        self.assertEqual(work.state, WorkState.IN_PROGRESS)
        self.assertTrue(work.stop_requested)

    @unittest.expectedFailure
    def test_action_id_is_unique_across_distinct_work_items(self):
        # System-wide ActionId uniqueness cannot be established by per-Work state.
        first = Work("w1", "member-a")
        second = Work("w2", "member-b")
        first.begin_dispatch("same-action-id")
        with self.assertRaises(ValueError):
            second.begin_dispatch("same-action-id")


class TestR3ContextBoundaries(unittest.TestCase):
    def test_snapshot_does_not_alias_private_history_list(self):
        context = MemberContext("member-a", ["private-a"], ["spec"])
        snapshot = context.build_snapshot({"spec": "shared"})
        snapshot["private_history"].append("mutated-outside")
        self.assertEqual(context.private_history, ["private-a"])

    def test_private_histories_remain_separate_between_members(self):
        shared = {"spec": "shared-only"}
        a = MemberContext("member-a", ["secret-a"], ["spec"])
        b = MemberContext("member-b", ["secret-b"], ["spec"])
        a_snapshot = a.build_snapshot(shared)
        b_snapshot = b.build_snapshot(shared)
        self.assertNotIn("secret-b", repr(a_snapshot))
        self.assertNotIn("secret-a", repr(b_snapshot))
        self.assertEqual(a_snapshot["shared"], b_snapshot["shared"])

    def test_private_history_can_be_excluded_explicitly(self):
        context = MemberContext("member-a", ["private-a"], ["spec"])
        snapshot = context.build_snapshot({"spec": "shared"}, include_private=False)
        self.assertEqual(snapshot["private_history"], [])


class TestR4DurabilityAndPayloadBoundaries(unittest.TestCase):
    def test_events_survive_close_and_reopen(self):
        with tempfile.TemporaryDirectory() as directory:
            db_path = str(Path(directory) / "trace.sqlite")
            first = EventStore(db_path)
            first.append("event-1", "WorkStateChanged", "w1", {"to": "in_progress"})
            first.conn.close()

            reopened = EventStore(db_path)
            self.assertEqual(
                reopened.reconstruct_work_states(),
                {"w1": "in_progress"},
            )
            reopened.conn.close()

    def test_sequence_is_monotonic_and_preserves_append_order(self):
        store = EventStore()
        seq1 = store.append("event-1", "Observed", "w1", {"n": 1})
        seq2 = store.append("event-2", "Observed", "w1", {"n": 2})
        events = store.load()
        self.assertLess(seq1, seq2)
        self.assertEqual([event["event_id"] for event in events], ["event-1", "event-2"])
        self.assertEqual([event["seq"] for event in events], [seq1, seq2])

    @unittest.expectedFailure
    def test_event_payload_must_be_a_json_object(self):
        # Current CHECK(json_valid(...)) accepts arrays/scalars as valid JSON.
        store = EventStore()
        with self.assertRaises(ValueError):
            store.append("event-array", "Observed", "w1", ["not", "an", "object"])

    @unittest.expectedFailure
    def test_insert_or_replace_cannot_bypass_append_only(self):
        # SQLite REPLACE can delete a conflicting row without firing DELETE
        # triggers unless recursive_triggers is enabled.
        store = EventStore()
        store.append("event-1", "Observed", "w1", {"value": "original"})
        with self.assertRaises(sqlite3.IntegrityError):
            store.conn.execute(
                "INSERT OR REPLACE INTO events(event_id,event_type,work_id,payload) "
                "VALUES(?,?,?,?)",
                ("event-1", "Observed", "w1", '{"value":"replaced"}'),
            )
        self.assertEqual(store.load()[0]["payload"], {"value": "original"})

    @unittest.expectedFailure
    def test_reconstruction_rejects_missing_required_state_field_cleanly(self):
        # A malformed but valid JSON object currently leaks a raw KeyError.
        store = EventStore()
        store.append("event-1", "WorkStateChanged", "w1", {})
        with self.assertRaises(ValueError):
            store.reconstruct_work_states()


class TestStrictJsonGaps(unittest.TestCase):
    @unittest.expectedFailure
    def test_duplicate_object_keys_are_rejected(self):
        # Python's default json.loads keeps the last duplicate key.
        with self.assertRaises(ValueError):
            strict_json_object('{"role":"planner","role":"reviewer"}')

    @unittest.expectedFailure
    def test_nonstandard_nan_constant_is_rejected(self):
        # Python's default decoder accepts NaN although it is not JSON syntax.
        with self.assertRaises(ValueError):
            strict_json_object('{"score":NaN}')


if __name__ == "__main__":
    unittest.main()
