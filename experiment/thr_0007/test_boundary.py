"""追加異常系・境界テスト（THR-0007、2026-12-13）。

Why: 129件までの正常系・既知異常系では、空ID・重複ID上書き・
型すり抜け（bool/負数/NaN）・未知宛先等の入口検証が未固定だった。
プローブで実際に素通りを確認した項目だけを、最小修正とセットで固定する。
意味論は実験モデルの提案であり、仕様Fix・実装GOではない。
"""
import math
import unittest

from coordinator import Coordinator, Member
from core import EventStore, strict_json_object
from measurement import (
    cohens_kappa, evaluate_rate_gate, evaluator_burden, wilson_interval,
)
from registry import (
    ModelCard, assess_independence, device_claim_scope, storage_budget_check,
)
from runtime_port import plan_switch


def make_coord():
    c = Coordinator(EventStore())
    c.register_member(Member("m1", "design", "rt", "model-a"))
    c.register_member(Member("m2", "review", "rt", "model-b"))
    return c


class TestCoordinatorBoundaries(unittest.TestCase):
    def test_empty_member_id_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.register_member(Member("", "r", "rt", "m"))

    def test_whitespace_member_id_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.register_member(Member("  ", "r", "rt", "m"))

    def test_duplicate_request_id_not_overwritten(self):
        # Why: 同一request_id・別MessageIdで既存依頼が上書きされていた。
        c = make_coord()
        c.create_request("r1", "msg1", "m1", "original")
        with self.assertRaises(ValueError):
            c.create_request("r1", "msg2", "m1", "overwrite")
        self.assertEqual(c.requests["r1"]["body"], "original")

    def test_same_message_resend_still_idempotent(self):
        c = make_coord()
        first = c.create_request("r1", "msg1", "m1", "body")
        again = c.create_request("r1", "msg1", "m1", "body")
        self.assertEqual(first, again)
        self.assertEqual(len(c.store.load()), 1)

    def test_empty_request_body_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.create_request("r1", "msg1", "m1", "  ")

    def test_correction_unknown_recipient_rejected(self):
        c = make_coord()
        c.create_request("r1", "msg1", "m1", "body")
        with self.assertRaises(ValueError):
            c.send_correction("msg2", "msg1", "nobody", "fix")

    def test_empty_work_id_and_instruction_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.create_work("", "m1", "inst")
        with self.assertRaises(ValueError):
            c.create_work("w1", "m1", " ")

    def test_submit_unknown_work_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.submit_deliverable("d1", "no-such-work", "m1", "content")

    def test_submit_unknown_author_rejected(self):
        c = make_coord()
        c.create_work("w1", "m1", "inst")
        with self.assertRaises(ValueError):
            c.submit_deliverable("d1", "w1", "ghost", "content")

    def test_submit_empty_content_rejected(self):
        c = make_coord()
        c.create_work("w1", "m1", "inst")
        with self.assertRaises(ValueError):
            c.submit_deliverable("d1", "w1", "m1", "")

    def test_failed_boundary_ops_leave_no_events(self):
        # Why: 入口拒否がイベントを残すと復元時に幽霊状態になる。
        c = make_coord()
        before = len(c.store.load())
        for fn in (
            lambda: c.create_request("r1", "msg1", "m1", ""),
            lambda: c.create_work("", "m1", "inst"),
            lambda: c.submit_deliverable("d1", "nope", "m1", "x"),
        ):
            with self.assertRaises(ValueError):
                fn()
        self.assertEqual(len(c.store.load()), before)


class TestEventStoreBoundaries(unittest.TestCase):
    def test_nan_payload_is_value_error_not_integrity_error(self):
        s = EventStore()
        with self.assertRaises(ValueError):
            s.append("e1", "X", None, {"v": float("nan")})
        self.assertEqual(s.load(), [])

    def test_infinity_payload_rejected(self):
        s = EventStore()
        with self.assertRaises(ValueError):
            s.append("e1", "X", None, {"v": float("inf")})

    def test_non_serializable_payload_rejected(self):
        s = EventStore()
        with self.assertRaises(ValueError):
            s.append("e1", "X", None, {"v": object()})

    def test_strict_json_nested_duplicate_key(self):
        with self.assertRaises(ValueError):
            strict_json_object('{"a":{"b":1,"b":2}}')

    def test_strict_json_negative_infinity(self):
        with self.assertRaises(ValueError):
            strict_json_object('{"a":-Infinity}')

    def test_strict_json_trailing_garbage(self):
        with self.assertRaises(ValueError):
            strict_json_object('{"a":1} garbage')


class TestMeasurementBoundaries(unittest.TestCase):
    def test_wilson_bool_rejected(self):
        with self.assertRaises(ValueError):
            wilson_interval(True, 10)

    def test_wilson_negative_z_rejected(self):
        # Why: 負のzでは区間の上下が逆転し判定が壊れる。
        with self.assertRaises(ValueError):
            wilson_interval(5, 10, z=-1.96)

    def test_wilson_nan_z_rejected(self):
        with self.assertRaises(ValueError):
            wilson_interval(5, 10, z=math.nan)

    def test_gate_threshold_out_of_range(self):
        with self.assertRaises(ValueError):
            evaluate_rate_gate(10, 10, 1.5, min_trials=1)

    def test_gate_negative_min_trials(self):
        with self.assertRaises(ValueError):
            evaluate_rate_gate(0, 10, 0.8, min_trials=-1)

    def test_gate_negative_major_misses(self):
        with self.assertRaises(ValueError):
            evaluate_rate_gate(10, 10, 0.8, min_trials=1,
                               major_misses=-1, max_major_misses=0)

    def test_burden_negative_rejected(self):
        with self.assertRaises(ValueError):
            evaluator_burden(-1, 2, 2, 2, 5)

    def test_burden_zero_is_zero(self):
        self.assertEqual(evaluator_burden(0, 3, 2, 1, 5)["judgments"], 0)

    def test_kappa_non_bool_rejected(self):
        with self.assertRaises(ValueError):
            cohens_kappa([1, 0], [1, 0])


class TestRegistryBoundaries(unittest.TestCase):
    def test_whitespace_lineage_is_unknown_not_correlated(self):
        # Why: 空白系譜同士を「同一系譜」と誤判定していた。
        result = assess_independence(
            ModelCard("a", lineage=" "), ModelCard("b", lineage=" "))
        self.assertEqual(result.status, "unproven")

    def test_storage_negative_size_rejected(self):
        with self.assertRaises(ValueError):
            storage_budget_check([ModelCard("a", size_mb=-100)], 10)

    def test_storage_exact_budget_within(self):
        result = storage_budget_check(
            [ModelCard("a", size_mb=60), ModelCard("b", size_mb=30)],
            budget_mb=100, reserve_mb=10)
        self.assertTrue(result["within_budget"])

    def test_device_negative_ram_rejected(self):
        with self.assertRaises(ValueError):
            device_claim_scope(-1, ModelCard("a", min_ram_mb=0))

    def test_switch_negative_sizes_rejected(self):
        with self.assertRaises(ValueError):
            plan_switch(None, "b", resident_mb=-100, to_model_mb=10,
                        kv_cache_mb=0, budget_mb=10)

    def test_switch_exact_budget_within(self):
        result = plan_switch("a", "b", resident_mb=50, to_model_mb=80,
                             kv_cache_mb=20, budget_mb=100)
        self.assertTrue(result.within_budget)
        self.assertEqual(result.estimated_peak_mb, 100)


if __name__ == "__main__":
    unittest.main()
