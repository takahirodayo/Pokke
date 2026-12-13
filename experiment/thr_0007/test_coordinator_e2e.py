"""Coordinator end-to-end骨格テスト（THR-0007検証ブランチ）。

Why: 個別契約が一連のワークフローとして成立するかを確認する。
Fake Runtimeは決定的であり、実モデル品質・判断独立性・スマホ性能は
証明しない。意味論は実験モデルの提案で、仕様Fix・実装GOではない。
"""
import os
import tempfile
import unittest

from core import DispatchState, EventStore, FakeRuntime, WorkState
from coordinator import Coordinator, Member, ModelSlot, parse_runtime_output


def make_coordinator(store=None):
    coord = Coordinator(store or EventStore())
    coord.register_member(Member("designer", "設計", "litert-lm", "model-a"))
    coord.register_member(Member("reviewer", "レビュー", "litert-lm", "model-b"))
    coord.register_member(Member("elder", "第三者レビュー", "llama-cpp", "model-c"))
    return coord


class TestEndToEnd(unittest.TestCase):
    def test_full_workflow_request_to_acceptance(self):
        # Why: 依頼→作成→独立見解→改訂→検証→人間受入が一連で通ること。
        coord = make_coordinator()
        coord.create_request("req-1", "msg-1", "designer", "設計して")
        coord.create_work("work-1", "designer", "設計案作成")
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)
        coord.submit_deliverable("del-1", "work-1", "designer", "設計案 v1 必須項目")
        coord.start_round("round-1", "del-1", ["reviewer", "elder"])
        coord.submit_opinion("round-1", "reviewer", "問題なし")
        coord.submit_opinion("round-1", "elder", "条件付きで問題なし")
        version = coord.complete_round_with_revision("round-1", "設計案 v2 必須項目")
        self.assertEqual(version, 2)
        self.assertTrue(coord.rounds["round-1"].is_complete)
        acceptance = coord.verify_and_accept("del-1", ["必須項目"], "takahiro")
        self.assertEqual(acceptance.human_decision, "accepted")
        coord.set_work_state("work-1", WorkState.COMPLETED)

    def test_request_idempotency_and_reuse_rejection(self):
        coord = make_coordinator()
        first = coord.create_request("req-1", "msg-1", "designer", "依頼")
        again = coord.create_request("req-1", "msg-1", "designer", "依頼")
        self.assertEqual(first, again)
        self.assertEqual(len(coord.requests), 1)
        with self.assertRaises(ValueError):
            coord.create_request("req-2", "msg-1", "designer", "別の依頼")

    def test_correction_does_not_auto_stop_work(self):
        # Why: 訂正受信だけで作業を自動中断しない。
        coord = make_coordinator()
        coord.create_request("req-1", "msg-1", "designer", "依頼")
        coord.create_work("work-1", "designer", "作業")
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)
        coord.send_correction("msg-2", "msg-1", "designer", "前提が変わった")
        self.assertEqual(coord.works["work-1"].state, WorkState.IN_PROGRESS)
        self.assertFalse(coord.works["work-1"].stop_requested)

    def test_independent_snapshot_excludes_other_opinions(self):
        # Why: 独立初期見解の入力に他者見解・件数を含めない。
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案")
        coord.start_round("round-1", "del-1", ["reviewer", "elder"])
        coord.submit_opinion("round-1", "reviewer", "秘密の見解XYZ")
        snapshot = coord.reviewer_snapshot("round-1", "elder")
        self.assertNotIn("秘密の見解XYZ", str(snapshot))
        self.assertNotIn("opinions", snapshot)

    def test_opinion_immutable_and_round_incomplete(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案")
        coord.start_round("round-1", "del-1", ["reviewer", "elder"])
        coord.submit_opinion("round-1", "reviewer", "見解")
        with self.assertRaises(ValueError):
            coord.submit_opinion("round-1", "reviewer", "書き換え")
        # Why: 必須未提出では改訂不要でも正常完了にできない。
        with self.assertRaises(ValueError):
            coord.complete_round_no_revision("round-1", "改訂不要")
        self.assertFalse(coord.rounds["round-1"].is_complete)
        coord.rounds["round-1"].end_incomplete("期限切れ")
        self.assertIsNotNone(coord.rounds["round-1"].ended_incomplete_reason)

    def test_no_revision_round_keeps_version(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案")
        coord.start_round("round-1", "del-1", ["reviewer"])
        coord.submit_opinion("round-1", "reviewer", "問題なし")
        coord.complete_round_no_revision("round-1", "指摘なしのため改訂不要")
        self.assertTrue(coord.rounds["round-1"].is_complete)
        self.assertEqual(coord.deliverables["del-1"].latest()["version"], 1)

    def test_human_intervention_mid_work(self):
        # Why: 指示変更・停止要求・停止確認・再開が分離して動くこと。
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "旧指示")
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)
        work = coord.works["work-1"]
        work.approve("takahiro")
        version = work.change_instruction("新指示", "takahiro")
        self.assertEqual(version, 2)
        self.assertEqual(work.approval_state, "pending")
        work.request_stop()
        self.assertEqual(work.state, WorkState.IN_PROGRESS)
        work.confirm_stop()
        self.assertEqual(work.state, WorkState.INTERRUPTED)
        self.assertTrue(work.can_resume())
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)

    def test_dispatch_unknown_blocks_resume_and_retry(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.set_work_state("work-1", WorkState.IN_PROGRESS)
        work = coord.works["work-1"]
        work.begin_dispatch("act-1")
        work.mark_dispatch_unknown()
        work.request_stop()
        work.confirm_stop()
        self.assertFalse(work.can_resume())
        self.assertFalse(work.can_auto_retry())
        work.resolve_unknown("not_executed", "照合証跡", "takahiro")
        self.assertTrue(work.can_resume())
        self.assertEqual(work.dispatch_state, DispatchState.NOT_DISPATCHED)

    def test_sequential_model_slot_single_loaded(self):
        slot = ModelSlot()
        slot.load("model-a")
        with self.assertRaises(ValueError):
            slot.load("model-b")
        slot.unload()
        slot.load("model-b")
        slot.unload()
        self.assertEqual((slot.load_count, slot.unload_count), (2, 2))

    def test_model_unload_failure_blocks_next(self):
        # Why: 解放失敗を成功扱いせず、次のモデル起動を止める。
        slot = ModelSlot()
        slot.load("model-a")
        slot.fail_next_unload = True
        with self.assertRaises(RuntimeError):
            slot.unload()
        self.assertEqual(slot.loaded_model, "model-a")
        with self.assertRaises(ValueError):
            slot.load("model-b")

    def test_sequential_run_records_trace_and_unloads(self):
        coord = make_coordinator()
        coord.contexts["reviewer"].private_history.append("自分の履歴")
        record = coord.run_member_sequentially(
            "reviewer", FakeRuntime("fake", detects={"e1"}),
            {"embedded_errors": ["e1", "e2"]}, forbidden_fragments=["他者の秘密"])
        self.assertEqual(record["result"]["found"], ["e1"])
        self.assertIsNone(coord.model_slot.loaded_model)
        self.assertTrue(any(t["event_type"] == "MemberRunCompleted" for t in coord.trace))

    def test_leak_blocks_dispatch_before_load(self):
        # Why: 漏えい検出時はモデルをロードせずDispatch前に止める。
        coord = make_coordinator()
        coord.contexts["reviewer"].private_history.append("他 者 の 秘 密")
        with self.assertRaises(ValueError):
            coord.run_member_sequentially(
                "reviewer", FakeRuntime("fake"),
                {"embedded_errors": []}, forbidden_fragments=["他者の秘密"])
        self.assertIsNone(coord.model_slot.loaded_model)
        self.assertEqual(coord.model_slot.load_count, 0)

    def test_model_swap_preserves_history_and_deliverable(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "案")
        coord.contexts["designer"].private_history.append("履歴")
        coord.swap_model("designer", "model-z")
        self.assertEqual(coord.members["designer"].model_id, "model-z")
        self.assertEqual(coord.deliverables["del-1"].latest()["content"], "案")
        self.assertEqual(coord.contexts["designer"].private_history, ["履歴"])

    def test_reconstruct_after_simulated_kill(self):
        # Why: Coordinatorを捨て、永続イベントだけから状態が戻ること。
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "events.db")
            store = EventStore(path)
            coord = make_coordinator(store)
            coord.create_request("req-1", "msg-1", "designer", "依頼")
            coord.create_work("work-1", "designer", "作業")
            coord.set_work_state("work-1", WorkState.IN_PROGRESS)
            coord.submit_deliverable("del-1", "work-1", "designer", "案 必須")
            coord.start_round("round-1", "del-1", ["reviewer"])
            coord.submit_opinion("round-1", "reviewer", "問題なし")
            coord.complete_round_no_revision("round-1", "改訂不要")
            coord.verify_and_accept("del-1", ["必須"], "takahiro")
            members = list(coord.members.values())
            store.close()

            reopened = EventStore(path)
            restored = Coordinator.reconstruct(reopened, members)
            self.assertEqual(restored.requests["req-1"]["body"], "依頼")
            self.assertEqual(restored.works["work-1"].state, WorkState.IN_PROGRESS)
            self.assertEqual(restored.deliverables["del-1"].latest()["content"], "案 必須")
            self.assertTrue(restored.rounds["round-1"].is_complete)
            self.assertEqual(restored.acceptances["del-1"].human_decision, "accepted")
            reopened.close()

    def test_acceptance_requires_content_ok(self):
        coord = make_coordinator()
        coord.create_work("work-1", "designer", "作業")
        coord.submit_deliverable("del-1", "work-1", "designer", "不足した案")
        with self.assertRaises(ValueError):
            coord.verify_and_accept("del-1", ["必須項目"], "takahiro")

    def test_runtime_output_strict_json(self):
        self.assertEqual(parse_runtime_output('{"ok": true}'), {"ok": True})
        for bad in ('{"ok": true} trailing', '[]', '{"a":1,"a":2}', '{"a":NaN}'):
            with self.assertRaises(Exception):
                parse_runtime_output(bad)

    def test_duplicate_member_and_unknown_recipient_rejected(self):
        coord = make_coordinator()
        with self.assertRaises(ValueError):
            coord.register_member(Member("designer", "設計", "r", "m"))
        with self.assertRaises(ValueError):
            coord.create_request("req-1", "msg-1", "nobody", "依頼")

    def test_deliverable_version_gap_detected_on_reconstruct(self):
        # Why: Version欠落は整合性異常として復元時に検出する。
        store = EventStore()
        coord = make_coordinator(store)
        coord.create_work("work-1", "designer", "作業")
        store.append("evt-gap", "DeliverableSubmitted", "work-1",
                     {"deliverable_id": "del-1", "author": "designer",
                      "version": 3, "content": "案", "sha256": "x",
                      "correlation_id": "work-1", "causation_event_id": None})
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, list(coord.members.values()))


if __name__ == "__main__":
    unittest.main()
