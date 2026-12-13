"""人間介入・Dispatch永続化とマニフェスト復元の検証（THR-0007）。

Why: 前回骨格では停止・承認・Dispatch状態がイベントに残らず、再構築で
失われた。ActionId一意性もWork単体では担保できなかった。ここでは
Coordinator全体での一意性、介入・Dispatchの復元、改ざん検出付き
バックアップ取り込みを決定的に検証する。仕様Fix・実装GOではない。
"""
import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from core import DispatchState, EventStore, WorkState  # noqa: E402
from coordinator import Coordinator, Member  # noqa: E402

MEMBERS = [Member("myuchan", "design", "litert", "model-a"),
           Member("chappy", "review", "litert", "model-b")]


def make():
    coord = Coordinator(EventStore())
    for m in MEMBERS:
        coord.register_member(Member(m.member_id, m.role, m.runtime_id, m.model_id))
    coord.create_work("w1", "myuchan", "設計案を作る")
    coord.create_work("w2", "chappy", "レビューする")
    return coord


class TestInterventionPersistence(unittest.TestCase):
    def test_action_id_unique_across_works(self):
        c = make(); c.begin_dispatch("w1", "act-1")
        with self.assertRaises(ValueError):
            c.begin_dispatch("w2", "act-1")

    def test_action_id_never_reused_after_not_executed(self):
        c = make(); c.begin_dispatch("w1", "act-1"); c.mark_dispatch_unknown("w1")
        c.resolve_unknown("w1", "not_executed", "ログ確認", "takahiro")
        with self.assertRaises(ValueError):
            c.begin_dispatch("w1", "act-1")
        c.begin_dispatch("w1", "act-2")  # 新規IDなら再Dispatch可（自動ではない）

    def test_dispatch_unknown_survives_reconstruct(self):
        c = make(); c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.begin_dispatch("w1", "act-1"); c.mark_dispatch_unknown("w1")
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.works["w1"].dispatch_state, DispatchState.UNKNOWN)
        self.assertFalse(r.works["w1"].can_resume())
        self.assertIn("act-1", r.used_action_ids)

    def test_resolve_unknown_survives_reconstruct(self):
        c = make(); c.begin_dispatch("w1", "act-1"); c.mark_dispatch_unknown("w1")
        c.resolve_unknown("w1", "succeeded", "成果物確認", "takahiro")
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.works["w1"].dispatch_state, DispatchState.SUCCEEDED)
        self.assertEqual(r.works["w1"].unknown_resolution["resolved_by"], "takahiro")

    def test_dispatch_result_survives_reconstruct(self):
        c = make(); c.begin_dispatch("w1", "act-1"); c.mark_dispatch_result("w1", False)
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.works["w1"].dispatch_state, DispatchState.FAILED)

    def test_stop_request_confirm_survive_reconstruct(self):
        c = make(); c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.request_stop("w1", "takahiro")
        self.assertEqual(c.works["w1"].state, WorkState.IN_PROGRESS)
        c.confirm_stop("w1", "myuchan")
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertTrue(r.works["w1"].stop_requested)
        self.assertTrue(r.works["w1"].stop_confirmed)
        self.assertEqual(r.works["w1"].state, WorkState.INTERRUPTED)

    def test_approval_rejection_survive_reconstruct(self):
        c = make(); c.approve_work("w1", "takahiro"); c.reject_work("w2", "takahiro", "根拠不足")
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.works["w1"].approval_state, "approved")
        self.assertEqual(r.works["w2"].rejection_reason, "根拠不足")

    def test_instruction_change_resets_approval_and_survives(self):
        c = make(); c.approve_work("w1", "takahiro")
        version = c.change_instruction("w1", "範囲を絞る", "takahiro")
        self.assertEqual(version, 2)
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.works["w1"].instruction, "範囲を絞る")
        self.assertEqual(r.works["w1"].instruction_version, 2)
        self.assertEqual(r.works["w1"].approval_state, "pending")

    def test_intervention_requires_actor(self):
        c = make()
        with self.assertRaises(ValueError):
            c.request_stop("w1", "  ")


class TestManifest(unittest.TestCase):
    def populated(self):
        c = make(); c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.begin_dispatch("w1", "act-1"); c.mark_dispatch_unknown("w1")
        c.submit_deliverable("d1", "w1", "myuchan", "設計案 v1")
        return c

    def test_manifest_roundtrip_restores_state(self):
        c = self.populated()
        r = Coordinator.import_manifest(c.export_manifest(), MEMBERS)
        self.assertEqual(r.works["w1"].dispatch_state, DispatchState.UNKNOWN)
        self.assertEqual(r.deliverables["d1"].latest()["content"], "設計案 v1")
        self.assertIn("act-1", r.used_action_ids)

    def test_manifest_tampered_payload_rejected(self):
        m = self.populated().export_manifest()
        m["entries"][0]["payload"]["instruction"] = "改ざん"
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_manifest_missing_entry_rejected(self):
        m = self.populated().export_manifest()
        m["entries"] = m["entries"][:-1]
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_manifest_count_mismatch_rejected(self):
        m = copy.deepcopy(self.populated().export_manifest()); m["count"] += 1
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_manifest_unknown_format_rejected(self):
        m = self.populated().export_manifest(); m["format"] = "other"
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_manifest_empty_roundtrip(self):
        c = Coordinator(EventStore())
        r = Coordinator.import_manifest(c.export_manifest(), MEMBERS)
        self.assertEqual(r.works, {})


if __name__ == "__main__":
    unittest.main()
