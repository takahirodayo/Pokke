"""PR-01〜PR-07対応テスト（THR-0007重点レビュー）。

Why: 復元遷移検証なし・照合ActionId不一致・append失敗時の原子性不足・
マニフェスト型すり抜け・未知イベント黙殺・成果物sha未照合という穴を、
実験モデルで塞いだことを固定する。仕様Fix・製品実装GOではない。
鍵なしハッシュ再計算型改ざんは真正性保証にならないため、ここでは
「検出できない」ことを明示テストとして残す。
"""
import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from coordinator import Coordinator, Member, _hash_obj  # noqa: E402
from core import EventStore, FakeRuntime, WorkState  # noqa: E402

MEMBERS = [Member("author", "design", "rt-a", "model-a"),
           Member("reviewer", "review", "rt-b", "model-b")]


def make():
    coord = Coordinator(EventStore())
    for m in MEMBERS:
        coord.register_member(Member(m.member_id, m.role, m.runtime_id, m.model_id))
    return coord


def store_with(events):
    store = EventStore()
    for i, (etype, work_id, payload) in enumerate(events, 1):
        store.append(f"evt-{i:06d}", etype, work_id, payload)
    return store


class TestRestoreValidation(unittest.TestCase):
    def test_completed_to_in_progress_rejected(self):
        store = store_with([
            ("WorkCreated", "w1", {"assignee": "author", "instruction": "x"}),
            ("WorkStateChanged", "w1", {"to": "in_progress"}),
            ("WorkStateChanged", "w1", {"to": "completed"}),
            ("WorkStateChanged", "w1", {"to": "in_progress"}),
        ])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_dispatch_unknown_without_started_rejected(self):
        store = store_with([
            ("WorkCreated", "w1", {"assignee": "author", "instruction": "x"}),
            ("DispatchUnknown", "w1", {"action_id": "a1"}),
        ])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_resolution_action_id_mismatch_rejected(self):
        store = store_with([
            ("WorkCreated", "w1", {"assignee": "author", "instruction": "x"}),
            ("DispatchStarted", "w1", {"action_id": "a1"}),
            ("DispatchUnknown", "w1", {"action_id": "a1"}),
            ("DispatchUnknownResolved", "w1",
             {"action_id": "OTHER", "outcome": "failed", "evidence": "e", "resolved_by": "human"}),
        ])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_unknown_event_not_silently_ignored(self):
        store = store_with([("SomethingNew", None, {"x": 1})])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_missing_payload_key_is_validation_error(self):
        store = store_with([("WorkCreated", "w1", {"assignee": "author"})])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_deliverable_sha_mismatch_rejected(self):
        store = store_with([
            ("WorkCreated", "w1", {"assignee": "author", "instruction": "x"}),
            ("DeliverableSubmitted", "w1",
             {"deliverable_id": "d1", "author": "author", "version": 1,
              "content": "tampered", "sha256": "0" * 64}),
        ])
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_round_completed_without_opinions_rejected(self):
        coord = make()
        coord.create_work("w1", "author", "x")
        coord.submit_deliverable("d1", "w1", "author", "body")
        coord.start_round("r1", "d1", ["reviewer"])
        coord._emit("RoundCompleted", "w1",
                    {"round_id": "r1", "no_revision_reason": "skip"}, correlation_id="r1")
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(coord.store, MEMBERS)

    def test_correction_and_run_and_swap_and_context_restored(self):
        coord = make()
        coord.create_request("req1", "msg1", "author", "依頼")
        coord.send_correction("msg2", "msg1", "author", "訂正")
        coord.add_private_history("author", "自分の履歴")
        coord.share_workspace("spec", "共有本文", shared_ref_for=["reviewer"])
        coord.swap_model("author", "model-a2")
        coord.run_member_sequentially(
            "reviewer", FakeRuntime("fake", detects={"e1"}),
            {"embedded_errors": ["e1"]}, forbidden_fragments=["自分の履歴"])
        restored = Coordinator.reconstruct(coord.store, MEMBERS)
        self.assertEqual(restored.messages["msg2"]["kind"], "correction")
        self.assertEqual(restored.contexts["author"].private_history, ["自分の履歴"])
        self.assertEqual(restored.shared_workspace["spec"], "共有本文")
        self.assertEqual(restored.contexts["reviewer"].shared_refs, ["spec"])
        self.assertEqual(restored.members["author"].model_id, "model-a2")
        # ProcessRunId連番が復元され、次実行で再利用されない
        rec = restored.run_member_sequentially(
            "reviewer", FakeRuntime("fake"), {"embedded_errors": []}, [])
        self.assertEqual(rec["process_run_id"], "proc-000002")


class TestAtomicity(unittest.TestCase):
    def failing_store_coord(self):
        coord = make()
        coord.create_work("w1", "author", "x")
        coord.set_work_state("w1", WorkState.IN_PROGRESS)
        original = coord.store.append_many

        def boom(*a, **k):
            raise RuntimeError("append failed (simulated)")

        coord.store.append_many = boom
        return coord, original

    def test_append_failure_rolls_back_dispatch(self):
        coord, original = self.failing_store_coord()
        with self.assertRaises(RuntimeError):
            coord.begin_dispatch("w1", "a1")
        # Why: メモリだけ進んで再起動でActionId再利用可能に戻る穴を塞ぐ
        self.assertNotIn("a1", coord.used_action_ids)
        self.assertIsNone(coord.works["w1"].action_id)
        coord.store.append_many = original
        coord.begin_dispatch("w1", "a1")  # 永続化できれば成立する
        self.assertIn("a1", coord.used_action_ids)

    def test_append_failure_rolls_back_work_state(self):
        coord, _ = self.failing_store_coord()
        with self.assertRaises(RuntimeError):
            coord.set_work_state("w1", WorkState.INTERRUPTED)
        self.assertEqual(coord.works["w1"].state, WorkState.IN_PROGRESS)

    def test_append_failure_rolls_back_deliverable(self):
        coord, _ = self.failing_store_coord()
        with self.assertRaises(RuntimeError):
            coord.submit_deliverable("d1", "w1", "author", "body")
        self.assertNotIn("d1", coord.deliverables)


    def test_nested_multi_event_command_is_all_or_nothing(self):
        coord = make()
        coord.create_work("w1", "author", "x")
        coord.set_work_state("w1", WorkState.IN_PROGRESS)
        coord.submit_deliverable("d1", "w1", "author", "version one")
        coord.start_round("r1", "d1", ["reviewer"])
        coord.submit_opinion("r1", "reviewer", "reviewed")
        before = len(coord.store.load())
        before_event_seq = coord._event_seq
        def fail_second(ordinal):
            if ordinal == 2:
                raise RuntimeError("fail second event in command batch")
        coord.store.before_insert_hook = fail_second
        with self.assertRaises(RuntimeError):
            coord.complete_round_with_revision("r1", "version two")
        self.assertEqual(len(coord.store.load()), before)
        self.assertEqual(coord.deliverables["d1"].latest()["version"], 1)
        self.assertIsNone(coord.rounds["r1"].revision_version)
        self.assertEqual(coord._event_seq, before_event_seq)
        coord.store.before_insert_hook = None
        self.assertEqual(coord.complete_round_with_revision("r1", "version two"), 2)
        self.assertEqual(coord.deliverables["d1"].latest()["content"], "version two")

    def test_commit_ack_loss_is_reconciled_without_memory_rollback(self):
        coord = make()
        coord.store.after_commit_hook = lambda: (_ for _ in ()).throw(
            OSError("simulated commit acknowledgement loss"))
        coord.create_work("w1", "author", "x")
        self.assertIn("w1", coord.works)
        self.assertEqual(len(coord.store.load()), 1)
        self.assertEqual(coord.store.load()[0]["event_type"], "WorkCreated")


class TestManifestStrict(unittest.TestCase):
    def manifest(self):
        coord = make()
        coord.create_work("w1", "author", "x")
        return coord.export_manifest()

    def test_count_bool_rejected(self):
        m = self.manifest()
        m["count"] = True
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_entry_missing_key_rejected_not_keyerror(self):
        m = self.manifest()
        del m["entries"][0]["payload"]
        m["manifest_sha256"] = _hash_obj(m["entries"])
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_entry_payload_not_object_rejected(self):
        m = self.manifest()
        m["entries"][0]["payload"] = ["not", "object"]
        m["entries"][0]["sha256"] = _hash_obj(
            [m["entries"][0]["seq"], m["entries"][0]["event_id"],
             m["entries"][0]["event_type"], m["entries"][0]["work_id"],
             m["entries"][0]["payload"]])
        m["manifest_sha256"] = _hash_obj(m["entries"])
        with self.assertRaises(ValueError):
            Coordinator.import_manifest(m, MEMBERS)

    def test_recomputed_hash_tamper_not_detected_without_signature(self):
        # Why: 鍵なしSHAは破損検出限定。ハッシュ再計算型改ざんは
        # 検出できないことを明示し、真正性を主張しない（PR-05）。
        m = self.manifest()
        m["entries"][0]["payload"]["instruction"] = "改ざん後"
        e = m["entries"][0]
        e["sha256"] = _hash_obj([e["seq"], e["event_id"], e["event_type"],
                                 e["work_id"], e["payload"]])
        m["manifest_sha256"] = _hash_obj(m["entries"])
        restored = Coordinator.import_manifest(m, MEMBERS)
        self.assertEqual(restored.works["w1"].instruction, "改ざん後")

    def test_manifest_roundtrip_still_works(self):
        m = copy.deepcopy(self.manifest())
        restored = Coordinator.import_manifest(m, MEMBERS)
        self.assertIn("w1", restored.works)


if __name__ == "__main__":
    unittest.main()
