"""Coordinator-level adversarial tests for THR-0007.

These cases probe boundaries not covered by the current happy-path E2E suite.
Expected failures are deliberately retained as visible gaps; they are not
acceptance criteria or product decisions. Test-only experiment code.
"""
import unittest

from core import EventStore, WorkState
from coordinator import Coordinator, Member, Round


def make_coordinator(store=None):
    coord = Coordinator(store or EventStore())
    coord.register_member(Member("designer", "設計", "runtime-a", "model-a"))
    coord.register_member(Member("reviewer", "レビュー", "runtime-b", "model-b"))
    return coord


class TestCoordinatorIdentityAndLifecycleGaps(unittest.TestCase):
    @unittest.expectedFailure
    def test_request_id_cannot_be_reused_by_different_message(self):
        coord = make_coordinator()
        coord.create_request("req-1", "msg-1", "designer", "依頼A")
        with self.assertRaises(ValueError):
            coord.create_request("req-1", "msg-2", "designer", "依頼B")

    @unittest.expectedFailure
    def test_correction_requires_known_recipient(self):
        coord = make_coordinator()
        coord.create_request("req-1", "msg-1", "designer", "依頼")
        with self.assertRaises(ValueError):
            coord.send_correction("msg-2", "msg-1", "unknown-member", "訂正")

    @unittest.expectedFailure
    def test_round_id_cannot_be_overwritten(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案")
        coord.start_round("round-1", "del-1", ["reviewer"])
        with self.assertRaises(ValueError):
            coord.start_round("round-1", "del-1", ["reviewer"])

    @unittest.expectedFailure
    def test_completed_round_cannot_be_completed_again(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案 v1")
        rnd = coord.start_round("round-1", "del-1", ["reviewer"])
        coord.submit_opinion("round-1", "reviewer", "問題なし")
        coord.complete_round_no_revision("round-1", "理由")
        with self.assertRaises(ValueError):
            coord.complete_round_with_revision("round-1", "案 v2")
        self.assertEqual(coord.deliverables["del-1"].latest()["version"], 1)

    @unittest.expectedFailure
    def test_failed_event_append_does_not_leave_unrecorded_deliverable_version(self):
        class FailingStore:
            def append(self, *args, **kwargs):
                raise OSError("simulated disk full")

        coord = make_coordinator(FailingStore())
        with self.assertRaises(OSError):
            coord.submit_deliverable("del-1", "work-1", "designer", "案")
        self.assertNotIn("del-1", coord.deliverables)


class TestTraceReconstructionGaps(unittest.TestCase):
    @unittest.expectedFailure
    def test_reconstruction_rejects_deliverable_hash_mismatch(self):
        store = EventStore()
        coord = make_coordinator(store)
        coord.create_work("work-1", "designer", "作業")
        store.append(
            "evt-forged", "DeliverableSubmitted", "work-1",
            {
                "deliverable_id": "del-1",
                "author": "designer",
                "version": 1,
                "content": "original",
                "sha256": "0" * 64,
                "correlation_id": "work-1",
                "causation_event_id": None,
            },
        )
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, list(coord.members.values()))

    @unittest.expectedFailure
    def test_reconstruction_preserves_work_approval_and_instruction_version(self):
        store = EventStore()
        coord = make_coordinator(store)
        work = coord.create_work("work-1", "designer", "初期指示")
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)
        work.approve("human")
        work.change_instruction("改訂指示", "human")
        restored = Coordinator.reconstruct(store, list(coord.members.values()))
        self.assertEqual(restored.works["work-1"].instruction, "改訂指示")
        self.assertEqual(restored.works["work-1"].instruction_version, 2)
        self.assertEqual(restored.works["work-1"].approval_state, "pending")


class TestCoreCrossWorkDispatchGap(unittest.TestCase):
    @unittest.expectedFailure
    def test_action_id_is_unique_across_work_instances(self):
        from core import Work

        first = Work("work-1", "designer")
        second = Work("work-2", "reviewer")
        first.begin_dispatch("same-action")
        with self.assertRaises(ValueError):
            second.begin_dispatch("same-action")


if __name__ == "__main__":
    unittest.main()
