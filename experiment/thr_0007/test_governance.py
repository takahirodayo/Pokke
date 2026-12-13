"""Message例外・Approval/Acceptance分離・互換性・オフライン/ストレージ・
R1区間定義・P0停止範囲のテスト（THR-0007、2026-12-13）。

Why: V03追加指摘6項目を実験モデルへ反映し、原則の例外が骨抜きに
ならないこと、承認と受入が混同されないこと、未知型と未知版が
区別されることを決定的に固定する。意味論は提案・未合意であり、
設計合意・仕様Fix・実機検証・製品実装GOではない。
"""
from __future__ import annotations

import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).parent))

from coordinator import Coordinator, Member  # noqa: E402
from core import EventStore, WorkState  # noqa: E402
from governance import (  # noqa: E402
    MESSAGE_EXCEPTIONS, OFFLINE_PHASES, P0_STOP_SCOPES,
    check_storage_precondition, classify_restore_anomaly,
    offline_requirement, p0_stop_scope, upcast_legacy_v0,
    validate_message_exception,
)
from intervention import (  # noqa: E402
    KIND_CONFIRMED_MEANING, MEASUREMENT_INTERVALS, PHASE_DEFINITIONS,
    InterventionHarness,
)
from policy import PolicyGate, SideEffect, ToolSpec  # noqa: E402

MEMBERS = [Member("myu", "impl", "rt1", "model-a"),
           Member("chappy", "design", "rt2", "model-b"),
           Member("kuro", "elder", "rt3", "model-c")]


def make_coord() -> Coordinator:
    c = Coordinator(EventStore())
    for m in MEMBERS:
        c.register_member(Member(m.member_id, m.role, m.runtime_id, m.model_id))
    return c


def populated() -> Coordinator:
    c = make_coord()
    c.create_request("r1", "m1", "myu", "設計して")
    c.create_work("w1", "myu", "設計")
    c.set_work_state("w1", WorkState.IN_PROGRESS)
    c.submit_deliverable("d1", "w1", "myu", "本文")
    return c


class MessageExceptionTest(unittest.TestCase):
    def test_multi_recipient_single_message_rejected(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.create_request("r1", "m1", ["myu", "chappy"], "全員へ")  # type: ignore[arg-type]
        self.assertEqual(c.messages, {})

    def test_broadcast_decomposes_per_recipient(self):
        c = make_coord()
        sent = c.send_broadcast_instruction(
            "b1", ["myu", "chappy"], "全員確認して", reason="定例一斉指示")
        self.assertEqual(len(sent), 2)
        self.assertEqual({m["recipient"] for m in sent}, {"myu", "chappy"})
        self.assertTrue(all(m["broadcast_id"] == "b1" for m in sent))
        # Workは自動作成されない
        self.assertEqual(c.works, {})
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(len(r.messages), 2)
        self.assertEqual(r.messages["b1:myu"]["kind"], "broadcast_instruction")

    def test_broadcast_requires_reason_unique_known_recipients(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c.send_broadcast_instruction("b1", ["myu"], "x", reason="")
        with self.assertRaises(ValueError):
            c.send_broadcast_instruction("b1", ["myu", "myu"], "x", reason="r")
        with self.assertRaises(ValueError):
            c.send_broadcast_instruction("b1", ["unknown"], "x", reason="r")
        with self.assertRaises(ValueError):
            c.send_broadcast_instruction("b1", [], "x", reason="r")
        self.assertEqual(c.messages, {})

    def test_broadcast_duplicate_id_rejected(self):
        c = make_coord()
        c.send_broadcast_instruction("b1", ["myu"], "x", reason="r")
        with self.assertRaises(ValueError):
            c.send_broadcast_instruction("b1", ["chappy"], "y", reason="r")

    def test_system_notice_is_display_only(self):
        c = populated()
        msg = c.send_system_notice("n1", "容量注意", reason="ストレージ警告")
        self.assertIsNone(msg["recipient"])
        self.assertEqual(len(c.requests), 1)  # 依頼にならない
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.messages["n1"]["kind"], "system_notice")

    def test_system_notice_cannot_be_correction_target(self):
        c = make_coord()
        c.send_system_notice("n1", "通知", reason="r")
        with self.assertRaises(ValueError):
            c.send_correction("m2", "n1", "myu", "訂正")

    def test_unknown_exception_kind_rejected(self):
        with self.assertRaises(ValueError):
            validate_message_exception("silent_broadcast", reason="r")
        self.assertEqual(set(MESSAGE_EXCEPTIONS),
                         {"broadcast_instruction", "system_notice"})


class ApprovalAcceptanceSeparationTest(unittest.TestCase):
    def test_work_approval_does_not_imply_acceptance(self):
        c = populated()
        c.approve_work("w1", "takahiro")
        status = c.approval_acceptance_status("w1", "d1")
        self.assertEqual(status["work_approval_state"], "approved")
        self.assertIsNone(status["effective_acceptance"])
        self.assertFalse(status["approval_implies_acceptance"])

    def test_acceptance_does_not_imply_work_approval(self):
        c = populated()
        c.record_acceptance("d1", 1, judgment_kind="initial",
                            human_decision="accepted", human_by="takahiro",
                            format_ok=True, content_ok=True)
        status = c.approval_acceptance_status("w1", "d1")
        self.assertEqual(status["work_approval_state"], "pending")
        self.assertEqual(status["effective_acceptance"]["human_decision"],
                         "accepted")
        self.assertFalse(status["acceptance_implies_approval"])

    def test_tool_approval_consumption_is_not_acceptance(self):
        c = populated()
        gate = PolicyGate()
        gate.register_tool(ToolSpec("send", SideEffect.EXTERNAL_SEND))
        gate.approve("a1", "send", {"to": "x"}, "takahiro", ttl_ticks=10)
        c.dispatch_tool_call("w1", "act1", "send", {"to": "x"}, gate,
                             lambda args: {"ok": True}, approval_id="a1")
        self.assertIsNone(c.effective_acceptance("d1", 1))
        self.assertEqual(c.works["w1"].approval_state, "pending")

    def test_instruction_change_resets_approval_not_acceptance_history(self):
        c = populated()
        c.approve_work("w1", "takahiro")
        c.record_acceptance("d1", 1, judgment_kind="initial",
                            human_decision="accepted", human_by="takahiro",
                            format_ok=True, content_ok=True)
        c.change_instruction("w1", "新しい指示", "takahiro")
        self.assertEqual(c.works["w1"].approval_state, "pending")
        self.assertIsNotNone(c.effective_acceptance("d1", 1))


class UnknownTypeVsVersionTest(unittest.TestCase):
    KNOWN = {"WorkCreated", "RequestCreated"}

    def test_classification_matrix(self):
        cases = [
            (("WorkCreated", 1), "ok", False),
            (("WorkCreated", 0), "legacy_v0", True),
            (("WorkCreated", 99), "unknown_future_schema_version", False),
            (("Nope", 1), "unknown_event_type", False),
            (("Nope", 99), "unknown_event_type_and_schema_version", False),
            (("Nope", 0), "unknown_event_type_legacy", False),
            (("WorkCreated", "1"), "invalid_schema_version_type", False),
            (("WorkCreated", True), "invalid_schema_version_type", False),
        ]
        for (etype, version), expected, upcast in cases:
            result = classify_restore_anomaly(etype, version, self.KNOWN)
            self.assertEqual(result["classification"], expected, (etype, version))
            self.assertEqual(result["upcast_candidate"], upcast, (etype, version))

    def _store_with(self, event_type, payload):
        store = EventStore()
        store.append("evt-1", event_type, None, payload)
        return store

    def test_restore_error_distinguishes_unknown_type(self):
        store = self._store_with("SomethingElse", {
            "occurred_at": "2026-12-13T15:00:00Z",
            "recorded_at": "2026-12-13T15:00:00Z",
            "source_kind": "system", "source_id": "coordinator",
            "schema_version": 1})
        with self.assertRaises(ValueError) as ctx:
            Coordinator.reconstruct(store, MEMBERS)
        self.assertIn("unknown_event_type", str(ctx.exception))
        self.assertNotIn("future_schema", str(ctx.exception))

    def test_restore_error_distinguishes_future_version(self):
        store = self._store_with("WorkCreated", {
            "assignee": "myu", "instruction": "x",
            "occurred_at": "2026-12-13T15:00:00Z",
            "recorded_at": "2026-12-13T15:00:00Z",
            "source_kind": "system", "source_id": "coordinator",
            "schema_version": 99})
        with self.assertRaises(ValueError) as ctx:
            Coordinator.reconstruct(store, MEMBERS)
        self.assertIn("unknown_future_schema_version", str(ctx.exception))

    def test_upcast_requires_supplied_envelope_with_provenance(self):
        payload = {"assignee": "myu", "instruction": "x"}
        with self.assertRaises(ValueError):
            upcast_legacy_v0("WorkCreated", payload, self.KNOWN)
        converted = upcast_legacy_v0(
            "WorkCreated", payload, self.KNOWN,
            supplied_envelope={
                "occurred_at": "2026-12-13T15:00:00Z",
                "recorded_at": "2026-12-13T15:00:00Z",
                "source_kind": "system", "source_id": "migration",
                "envelope_provenance": "backup manifest timestamp"})
        self.assertEqual(converted["schema_version"], 1)
        self.assertEqual(converted["upcast_from_schema_version"], 0)
        self.assertIn("envelope_provenance", converted)

    def test_upcast_refuses_unknown_type_and_non_legacy(self):
        envelope = {"occurred_at": "2026-12-13T15:00:00Z",
                    "recorded_at": "2026-12-13T15:00:00Z",
                    "source_kind": "system", "source_id": "migration",
                    "envelope_provenance": "test"}
        with self.assertRaises(ValueError):
            upcast_legacy_v0("Nope", {}, self.KNOWN, supplied_envelope=envelope)
        with self.assertRaises(ValueError):
            upcast_legacy_v0("WorkCreated", {"schema_version": 1},
                             self.KNOWN, supplied_envelope=envelope)


class OfflineStorageTest(unittest.TestCase):
    def test_offline_phases_split(self):
        self.assertTrue(offline_requirement("initial_acquisition")
                        ["network_may_be_required"])
        self.assertFalse(offline_requirement("operation")
                         ["network_may_be_required"])
        self.assertTrue(offline_requirement("update")
                        ["network_may_be_required"])
        self.assertEqual(set(OFFLINE_PHASES),
                         {"initial_acquisition", "operation", "update"})
        with self.assertRaises(ValueError):
            offline_requirement("everything")

    def test_storage_exactly_enough_with_reserve_can_start(self):
        result = check_storage_precondition(
            available_bytes=1000,
            required_bytes={"model": 600, "events": 100, "backup": 100},
            reserve_bytes=200)
        self.assertTrue(result["can_start"])
        self.assertEqual(result["shortfall_bytes"], 0)

    def test_storage_shortfall_blocks_start_and_quantifies(self):
        result = check_storage_precondition(
            available_bytes=999,
            required_bytes={"model": 600, "events": 100, "backup": 100},
            reserve_bytes=200)
        self.assertFalse(result["can_start"])
        self.assertEqual(result["shortfall_bytes"], 1)
        self.assertEqual(result["action"],
                         "do_not_start_and_notify_human")

    def test_storage_rejects_bool_negative_empty_breakdown(self):
        with self.assertRaises(ValueError):
            check_storage_precondition(available_bytes=True,  # type: ignore[arg-type]
                                       required_bytes={"model": 1})
        with self.assertRaises(ValueError):
            check_storage_precondition(available_bytes=10,
                                       required_bytes={"model": -1})
        with self.assertRaises(ValueError):
            check_storage_precondition(available_bytes=10, required_bytes={})


class R1IntervalDefinitionTest(unittest.TestCase):
    def test_phase_definitions_and_intervals_fixed(self):
        self.assertIn("タップ時点ではない", PHASE_DEFINITIONS["requested"])
        self.assertEqual(MEASUREMENT_INTERVALS["ack"],
                         ("requested", "acknowledged"))
        self.assertEqual(MEASUREMENT_INTERVALS["confirm_total"],
                         ("requested", "confirmed"))
        self.assertEqual(set(KIND_CONFIRMED_MEANING),
                         {"stop", "instruction_change", "reject", "approve"})
        self.assertIn("受入", KIND_CONFIRMED_MEANING["approve"])

    def test_ui_tap_is_separate_interval_not_in_ack(self):
        h = InterventionHarness()
        t = h.start("t1", "stop", at=10.0, ui_tap_at=9.0)
        t.mark("acknowledged", 11.0)
        t.mark("reflected", 12.0)
        t.mark("confirmed", 13.0)
        summary = h.summary()
        self.assertEqual(summary["ui_to_core_latency_s"]["max"], 1.0)
        self.assertEqual(summary["ack_latency_s"]["max"], 1.0)
        self.assertEqual(summary["confirm_latency_s"]["max"], 3.0)
        self.assertIn("phase_definitions", summary)

    def test_requested_before_ui_tap_rejected(self):
        h = InterventionHarness()
        with self.assertRaises(ValueError):
            h.start("t1", "stop", at=8.0, ui_tap_at=9.0)


class P0StopScopeTest(unittest.TestCase):
    def test_every_p0_has_stops_continues_owner(self):
        ids = [e["id"] for e in P0_STOP_SCOPES]
        self.assertEqual(len(ids), len(set(ids)))
        for entry in P0_STOP_SCOPES:
            self.assertTrue(entry["stops"], entry["id"])
            self.assertTrue(entry["continues"], entry["id"])
            self.assertTrue(entry["decision_owner"], entry["id"])

    def test_decided_and_undecided_premises_preserved(self):
        self.assertEqual(p0_stop_scope("P0-7")["decision_owner"], "decided")
        self.assertIn("3者固定にしない", p0_stop_scope("P0-7")["item"])
        self.assertEqual(p0_stop_scope("P0-6")["decision_owner"],
                         "user_at_that_time")
        with self.assertRaises(ValueError):
            p0_stop_scope("P0-99")


if __name__ == "__main__":
    unittest.main()
