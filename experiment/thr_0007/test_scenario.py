"""全部つないだシナリオ検証（THR-0007）。

Why: 個別契約が実ワークフロー順序（依頼→設計→独立見解→人間介入→
ツール副作用→Unknown照合→改訂→検証→受入→署名バックアップ→復元）で
破綻しないかを一続きで検証する。実モデル品質は証明しない。
"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from coordinator import Coordinator, Member
from core import DispatchState, EventStore, FakeRuntime, WorkState
from measurement import evaluate_rate_gate
from policy import AmbiguousOutcome, PolicyGate, SideEffect, ToolSpec
from registry import ModelCard, assess_independence


class FullScenarioTest(unittest.TestCase):
    def setUp(self):
        self.store = EventStore()
        self.coord = Coordinator(self.store)
        self.members = [Member("designer", "design", "rt-a", "model-a"),
                        Member("reviewer", "review", "rt-b", "model-b")]
        for m in self.members:
            self.coord.register_member(m)

    def test_full_workflow_with_unknown_and_recovery(self):
        c = self.coord
        c.create_request("req-1", "msg-1", "designer", "設計して")
        c.create_work("w1", "designer", "設計する")
        c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.submit_deliverable("d1", "w1", "designer", "設計案v1 必須項目あり")
        c.start_round("r1", "d1", ["reviewer"])
        snap = c.reviewer_snapshot("r1", "reviewer")
        self.assertNotIn("opinions", snap)
        c.submit_opinion("r1", "reviewer", "重大な穴あり")
        # 人間途中介入: 指示変更で承認リセット
        c.approve_work("w1", "takahiro")
        c.change_instruction("w1", "穴を塞いで", "takahiro")
        self.assertEqual(c.works["w1"].approval_state, "pending")
        # ツール副作用が曖昧失敗→Unknown→人間照合
        gate = PolicyGate()
        gate.register_tool(ToolSpec("send_mail", SideEffect.EXTERNAL_SEND))
        gate.approve("ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        def ambiguous(args):
            raise AmbiguousOutcome("sent?")
        rec = c.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                   gate, ambiguous, "ap1")
        self.assertEqual(rec["outcome"], "unknown")
        self.assertEqual(len(c.unknown_queue()), 1)
        c.resolve_unknown("w1", "not_executed", "送信ログに無い", "takahiro")
        self.assertEqual(c.unknown_queue(), [])
        # 改訂→Round完了→検証・受入
        c.complete_round_with_revision("r1", "設計案v2 必須項目あり 穴修正済み")
        acceptance = c.verify_and_accept("d1", ["必須項目", "穴修正済み"], "takahiro")
        self.assertEqual(acceptance.human_decision, "accepted")
        # 署名バックアップ→復元で状態一致
        signed = c.export_signed_manifest(b"scenario-key")
        rebuilt = Coordinator.import_signed_manifest(signed, self.members, b"scenario-key")
        self.assertEqual(rebuilt.deliverables["d1"].latest()["version"], 2)
        self.assertEqual(rebuilt.acceptances["d1"].human_decision, "accepted")
        self.assertTrue(rebuilt.rounds["r1"].is_complete)
        self.assertEqual(rebuilt.works["w1"].dispatch_state, DispatchState.NOT_DISPATCHED)

    def test_crash_mid_dispatch_then_human_resolution(self):
        c = self.coord
        c.create_work("w1", "designer", "外部送信")
        c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.begin_dispatch("w1", "act-1")
        # クラッシュ→再構築→復旧でUnknown→照合で解消→新規IDで明示再Dispatch
        rebuilt = Coordinator.reconstruct(self.store, self.members)
        self.assertEqual(rebuilt.recover_inflight_dispatches("takahiro"), ["w1"])
        with self.assertRaises(ValueError):
            rebuilt.begin_dispatch("w1", "act-2")  # Unknown未解消では不可
        rebuilt.resolve_unknown("w1", "not_executed", "未実行確認", "takahiro")
        rebuilt.begin_dispatch("w1", "act-2")
        rebuilt.mark_dispatch_result("w1", True)
        self.assertEqual(rebuilt.works["w1"].dispatch_state, DispatchState.SUCCEEDED)

    def test_independence_and_gate_not_overclaimed(self):
        # Why: 系譜不明モデル同士＋小標本では独立性も合格も主張できない。
        a = ModelCard("model-a")
        b = ModelCard("model-b")
        self.assertEqual(assess_independence(a, b).status, "unproven")
        self.assertEqual(evaluate_rate_gate(16, 20, 0.8, min_trials=20).verdict,
                         "inconclusive")

    def test_sequential_runs_trace_both_models(self):
        c = self.coord
        case = {"embedded_errors": ["e1", "e2"]}
        r1 = c.run_member_sequentially("designer", FakeRuntime("a", detects={"e1"}),
                                       case, forbidden_fragments=[])
        r2 = c.run_member_sequentially("reviewer", FakeRuntime("b", detects={"e2"}),
                                       case, forbidden_fragments=[])
        self.assertNotEqual(r1["process_run_id"], r2["process_run_id"])
        self.assertEqual(c.model_slot.load_count, 2)
        self.assertEqual(c.model_slot.unload_count, 2)
        self.assertIsNone(c.model_slot.loaded_model)


if __name__ == "__main__":
    unittest.main()
