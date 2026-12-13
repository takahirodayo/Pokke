"""封筒・カタログ自動照合・受入置換連鎖・R1測定・ファズ拡張（THR-0007）。

Why: DESIGN_ALIGNMENT.mdで不整合だった時刻・主体・SchemaVersionと、
欠落していたAcceptance置換連鎖、R1介入測定を実験モデルへ反映し、
文書カタログとコードの乖離をテストで検出できるようにする。
意味論は提案・未合意であり、仕様Fixではない。
"""
from __future__ import annotations

import pathlib
import random
import re
import sys
import unittest
from datetime import datetime, timedelta, timezone

sys.path.insert(0, str(pathlib.Path(__file__).parent))

from coordinator import (  # noqa: E402
    EVENT_CATALOG, Coordinator, Member, validate_event_envelope,
)
from core import EventStore, WorkState  # noqa: E402
from intervention import InterventionHarness, InterventionTrial, percentile  # noqa: E402

MEMBERS = [Member("myu", "impl", "rt-a", "model-a"),
           Member("chappy", "review", "rt-b", "model-b")]


def make_coord(clock=None):
    c = Coordinator(EventStore(), clock=clock)
    for m in MEMBERS:
        c.register_member(Member(m.member_id, m.role, m.runtime_id, m.model_id))
    return c


def populated(clock=None):
    c = make_coord(clock)
    c.create_work("w1", "myu", "設計する")
    c.set_work_state("w1", WorkState.IN_PROGRESS)
    c.submit_deliverable("d1", "w1", "myu", "必須項目を含む成果物")
    return c


class EnvelopeTest(unittest.TestCase):
    def test_emitted_events_carry_full_envelope(self):
        c = populated()
        for e in c.store.load():
            self.assertEqual(validate_event_envelope(e["payload"]), 1)
            self.assertTrue(e["payload"]["occurred_at"].endswith("Z"))
            self.assertLessEqual(e["payload"]["occurred_at"], e["payload"]["recorded_at"])

    def test_source_kind_inference_human_agent_system(self):
        c = populated()
        c.request_stop("w1", "takahiro")
        kinds = {e["event_type"]: (e["payload"]["source_kind"], e["payload"]["source_id"])
                 for e in c.store.load()}
        self.assertEqual(kinds["StopRequested"], ("human", "takahiro"))
        self.assertEqual(kinds["DeliverableSubmitted"], ("agent", "myu"))
        self.assertEqual(kinds["WorkCreated"], ("system", "coordinator"))

    def test_injected_clock_is_used_and_deterministic(self):
        fixed = datetime(2026, 12, 13, 15, 0, tzinfo=timezone.utc)
        c = populated(clock=lambda: fixed)
        stamps = {e["payload"]["recorded_at"] for e in c.store.load()}
        self.assertEqual(stamps, {"2026-12-13T15:00:00Z"})

    def test_naive_clock_rejected_and_rolled_back(self):
        c = make_coord(clock=lambda: datetime(2026, 12, 13, 15, 0))
        with self.assertRaises(ValueError):
            c.create_work("w1", "myu", "x")
        self.assertNotIn("w1", c.works)
        self.assertEqual(c.store.load(), [])

    def test_partial_envelope_rejected_on_reconstruct(self):
        store = EventStore()
        store.append("e1", "WorkCreated", "w1",
                     {"assignee": "myu", "instruction": "x", "schema_version": 1})
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)

    def test_future_schema_version_rejected_not_silently_read(self):
        c = populated()
        payload = dict(c.store.load()[0]["payload"], schema_version=2)
        with self.assertRaises(ValueError):
            validate_event_envelope(payload)

    def test_schema_version_bool_and_float_rejected(self):
        c = populated()
        base = c.store.load()[0]["payload"]
        for bad in (True, 1.0, "1", None):
            with self.assertRaises(ValueError):
                validate_event_envelope(dict(base, schema_version=bad))

    def test_invalid_source_kind_and_blank_source_id_rejected(self):
        c = populated()
        base = c.store.load()[0]["payload"]
        with self.assertRaises(ValueError):
            validate_event_envelope(dict(base, source_kind="admin"))
        with self.assertRaises(ValueError):
            validate_event_envelope(dict(base, source_id="  "))

    def test_naive_and_offset_timestamps_rejected(self):
        c = populated()
        base = c.store.load()[0]["payload"]
        for bad in ("2026-12-13T15:00:00", "2026-12-13T15:00:00+09:00", "not-a-timeZ"):
            with self.assertRaises(ValueError):
                validate_event_envelope(dict(base, occurred_at=bad))

    def test_recorded_before_occurred_rejected(self):
        c = populated()
        base = dict(c.store.load()[0]["payload"])
        base["occurred_at"] = "2026-12-13T16:00:00Z"
        base["recorded_at"] = "2026-12-13T15:00:00Z"
        with self.assertRaises(ValueError):
            validate_event_envelope(base)

    def test_legacy_events_without_envelope_counted_separately(self):
        store = EventStore()
        store.append("e1", "WorkCreated", "w1", {"assignee": "myu", "instruction": "x"})
        r = Coordinator.reconstruct(store, MEMBERS)
        self.assertEqual(r.legacy_event_count, 1)
        self.assertIn("w1", r.works)

    def test_clock_regression_visible_but_seq_order_preserved(self):
        times = iter([datetime(2026, 12, 13, 15, 0, tzinfo=timezone.utc),
                      datetime(2026, 12, 13, 14, 0, tzinfo=timezone.utc),
                      datetime(2026, 12, 13, 14, 30, tzinfo=timezone.utc)])
        c = make_coord(clock=lambda: next(times))
        c.create_work("w1", "myu", "x")
        c.set_work_state("w1", WorkState.IN_PROGRESS)
        c.submit_deliverable("d1", "w1", "myu", "本文")
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(len(r.clock_regressions), 1)
        self.assertEqual(r.works["w1"].state, WorkState.IN_PROGRESS)


class CatalogAutoCheckTest(unittest.TestCase):
    def test_design_alignment_catalog_matches_code_catalog(self):
        doc = (pathlib.Path(__file__).parent / "DESIGN_ALIGNMENT.md").read_text()
        section = doc.split("## 3.")[1].split("## 4.")[0]
        documented = set()
        for line in section.splitlines():
            if not line.startswith("| ") or "EventType" in line or "---" in line:
                continue
            cell = line.split("|")[1].strip()
            for name in cell.split("/"):
                documented.add(name.strip())
        self.assertEqual(documented, set(EVENT_CATALOG))

    def test_every_emit_literal_is_in_catalog(self):
        source = (pathlib.Path(__file__).parent / "coordinator.py").read_text()
        emitted = set(re.findall(r'_emit\("([A-Za-z]+)"', source))
        self.assertTrue(emitted)
        self.assertLessEqual(emitted, set(EVENT_CATALOG))

    def test_catalog_classification_and_required_keys_shape(self):
        for name, (classification, required) in EVENT_CATALOG.items():
            self.assertIn(classification, ("Canonical", "Observational"), name)
            self.assertTrue(required, name)
            self.assertEqual(len(required), len(set(required)), name)

    def test_unknown_event_type_cannot_be_emitted(self):
        c = make_coord()
        with self.assertRaises(ValueError):
            c._emit("SomethingElse", None, {}, correlation_id="x")


class AcceptanceChainTest(unittest.TestCase):
    def test_initial_then_recheck_replacement_supersedes(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="takahiro",
                                    format_ok=True, content_ok=True)
        second = c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                                     human_decision="rejected", human_by="takahiro",
                                     format_ok=True, content_ok=False,
                                     reason="再確認で欠落発見",
                                     replaces_acceptance_id=first["acceptance_id"])
        eff = c.effective_acceptance("d1", 1)
        self.assertEqual(eff["acceptance_id"], second["acceptance_id"])
        self.assertEqual(eff["human_decision"], "rejected")
        self.assertEqual(eff["chain_length"], 2)
        self.assertEqual(len(c.acceptance_records), 2)  # 旧判断は消えない

    def test_additional_does_not_supersede_but_conflict_visible(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="takahiro",
                                    format_ok=True, content_ok=True)
        c.record_acceptance("d1", 1, judgment_kind="additional",
                            human_decision="rejected", human_by="chappy",
                            format_ok=True, content_ok=False, reason="追加確認で懸念",
                            references_acceptance_id=first["acceptance_id"])
        eff = c.effective_acceptance("d1", 1)
        self.assertEqual(eff["human_decision"], "accepted")
        self.assertTrue(eff["additional_conflict"])

    def test_additional_referencing_superseded_judgment_flagged(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="takahiro",
                                    format_ok=True, content_ok=True)
        c.record_acceptance("d1", 1, judgment_kind="additional",
                            human_decision="accepted", human_by="chappy",
                            format_ok=True, content_ok=True, reason="追加確認OK",
                            references_acceptance_id=first["acceptance_id"])
        c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                            human_decision="rejected", human_by="takahiro",
                            format_ok=True, content_ok=False, reason="再確認で差し戻し",
                            replaces_acceptance_id=first["acceptance_id"])
        self.assertTrue(c.effective_acceptance("d1", 1)["additional_references_superseded"])

    def test_second_initial_for_same_version_rejected(self):
        c = populated()
        c.verify_and_accept("d1", ["必須項目"], "takahiro")
        with self.assertRaises(ValueError):
            c.verify_and_accept("d1", ["必須項目"], "takahiro")

    def test_branching_replacement_rejected(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="t",
                                    format_ok=True, content_ok=True)
        c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                            human_decision="accepted", human_by="t",
                            format_ok=True, content_ok=True, reason="再確認",
                            replaces_acceptance_id=first["acceptance_id"])
        with self.assertRaises(ValueError):
            c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                                human_decision="rejected", human_by="t",
                                format_ok=True, content_ok=False, reason="分岐",
                                replaces_acceptance_id=first["acceptance_id"])

    def test_replacement_across_versions_rejected(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="t",
                                    format_ok=True, content_ok=True)
        c.submit_deliverable("d1", "w1", "myu", "必須項目 v2")
        with self.assertRaises(ValueError):
            c.record_acceptance("d1", 2, judgment_kind="recheck_replacement",
                                human_decision="accepted", human_by="t",
                                format_ok=True, content_ok=True, reason="版違い",
                                replaces_acceptance_id=first["acceptance_id"])

    def test_accepted_without_verification_rejected(self):
        c = populated()
        with self.assertRaises(ValueError):
            c.record_acceptance("d1", 1, judgment_kind="initial",
                                human_decision="accepted", human_by="t",
                                format_ok=True, content_ok=False)

    def test_recheck_and_additional_require_reason_and_target(self):
        c = populated()
        with self.assertRaises(ValueError):
            c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                                human_decision="rejected", human_by="t",
                                format_ok=True, content_ok=False)
        with self.assertRaises(ValueError):
            c.record_acceptance("d1", 1, judgment_kind="additional",
                                human_decision="rejected", human_by="t",
                                format_ok=True, content_ok=False, reason="x",
                                references_acceptance_id="acc-missing")

    def test_chain_survives_reconstruct(self):
        c = populated()
        first = c.record_acceptance("d1", 1, judgment_kind="initial",
                                    human_decision="accepted", human_by="t",
                                    format_ok=True, content_ok=True)
        c.record_acceptance("d1", 1, judgment_kind="recheck_replacement",
                            human_decision="rejected", human_by="t",
                            format_ok=True, content_ok=False, reason="再確認",
                            replaces_acceptance_id=first["acceptance_id"])
        r = Coordinator.reconstruct(c.store, MEMBERS)
        self.assertEqual(r.effective_acceptance("d1", 1)["human_decision"], "rejected")
        self.assertEqual(len(r.acceptance_records), 2)

    def test_tampered_chain_rejected_on_reconstruct(self):
        c = populated()
        c.record_acceptance("d1", 1, judgment_kind="initial",
                            human_decision="accepted", human_by="t",
                            format_ok=True, content_ok=True)
        store = EventStore()
        for e in c.store.load():
            payload = dict(e["payload"])
            if e["event_type"] == "AcceptanceRecorded":
                payload["judgment_kind"] = "recheck_replacement"  # 置換先なし
            store.append(e["event_id"], e["event_type"], e["work_id"], payload)
        with self.assertRaises(ValueError):
            Coordinator.reconstruct(store, MEMBERS)


class InterventionHarnessTest(unittest.TestCase):
    def test_phase_order_and_latency(self):
        h = InterventionHarness(ack_budget_s=2.0, confirm_budget_s=10.0)
        t = h.start("t1", "stop", 0.0)
        t.mark("acknowledged", 1.0)
        t.mark("reflected", 3.0)
        t.mark("confirmed", 4.0)
        s = h.summary()
        self.assertEqual((s["total"], s["complete"], s["incomplete"]), (1, 1, 0))
        self.assertEqual(s["ack_latency_s"]["p95"], 1.0)
        self.assertEqual(s["confirm_budget_breaches"], 0)

    def test_incomplete_and_failed_not_counted_as_complete(self):
        h = InterventionHarness()
        h.start("t1", "stop", 0.0)
        t2 = h.start("t2", "reject", 0.0)
        t2.fail("反映確認できず")
        s = h.summary()
        self.assertEqual((s["complete"], s["failed"], s["incomplete"]), (0, 1, 1))
        self.assertIsNone(s["confirm_latency_s"])

    def test_out_of_order_and_regressing_marks_rejected(self):
        t = InterventionTrial("t1", "stop")
        t.mark("requested", 5.0)
        with self.assertRaises(ValueError):
            t.mark("reflected", 6.0)
        with self.assertRaises(ValueError):
            t.mark("acknowledged", 4.0)

    def test_budget_breach_counted(self):
        h = InterventionHarness(ack_budget_s=0.5)
        t = h.start("t1", "approve", 0.0)
        t.mark("acknowledged", 1.0)
        t.mark("reflected", 1.0)
        t.mark("confirmed", 1.0)
        self.assertEqual(h.summary()["ack_budget_breaches"], 1)

    def test_percentile_definition_and_boundary(self):
        self.assertEqual(percentile([1, 2, 3, 4], 50), 2)
        self.assertEqual(percentile([1, 2, 3, 4], 95), 4)
        for bad in (0, 101, float("nan"), True):
            with self.assertRaises(ValueError):
                percentile([1], bad)
        with self.assertRaises(ValueError):
            percentile([], 50)

    def test_invalid_kind_duplicate_and_negative_time_rejected(self):
        h = InterventionHarness()
        with self.assertRaises(ValueError):
            h.start("t1", "explode", 0.0)
        h.start("t1", "stop", 0.0)
        with self.assertRaises(ValueError):
            h.start("t1", "stop", 0.0)
        with self.assertRaises(ValueError):
            InterventionTrial("t2", "stop").mark("requested", -1.0)


class FuzzExpansionTest(unittest.TestCase):
    def test_seeded_fuzz_invariants_and_reconstruct_equivalence(self):
        rng = random.Random(20261213)
        for trial in range(60):
            c = make_coord()
            c.create_work("w1", "myu", "作業")
            action_seq = 0
            for step in range(40):
                op = rng.randrange(8)
                try:
                    if op == 0:
                        c.set_work_state("w1", rng.choice(list(WorkState)))
                    elif op == 1:
                        c.request_stop("w1", "takahiro")
                    elif op == 2:
                        c.confirm_stop("w1", "takahiro")
                    elif op == 3:
                        action_seq += 1
                        c.begin_dispatch("w1", f"act-{trial}-{action_seq}")
                    elif op == 4:
                        c.mark_dispatch_unknown("w1")
                    elif op == 5:
                        c.resolve_unknown("w1", rng.choice(
                            ["succeeded", "failed", "not_executed"]), "証跡", "takahiro")
                    elif op == 6:
                        c.change_instruction("w1", f"指示{step}", "takahiro")
                    else:
                        c.submit_deliverable("d1", "w1", "myu", f"必須項目 {step}")
                except (ValueError, KeyError):
                    pass
                work = c.works["w1"]
                self.assertFalse(work.can_auto_retry())
                if work.dispatch_state.value == "unknown":
                    self.assertFalse(work.can_resume())
            events = c.store.load()
            self.assertEqual([e["seq"] for e in events],
                             list(range(1, len(events) + 1)))
            for e in events:
                self.assertIn(e["event_type"], EVENT_CATALOG)
                self.assertEqual(validate_event_envelope(e["payload"]), 1)
            r = Coordinator.reconstruct(c.store, MEMBERS)
            self.assertEqual(r.works["w1"].state, c.works["w1"].state)
            self.assertEqual(r.works["w1"].dispatch_state, c.works["w1"].dispatch_state)
            self.assertEqual(r.used_action_ids, c.used_action_ids)
            self.assertEqual(len(r.deliverables.get("d1", object()).versions)
                             if "d1" in r.deliverables else 0,
                             len(c.deliverables["d1"].versions) if "d1" in c.deliverables else 0)

    def test_fuzz_acceptance_chain_never_branches(self):
        rng = random.Random(7)
        for _ in range(30):
            c = populated()
            ids = []
            for i in range(12):
                kind = rng.choice(["initial", "recheck_replacement", "additional"])
                kwargs = {}
                if kind == "recheck_replacement" and ids:
                    kwargs["replaces_acceptance_id"] = rng.choice(ids)
                if kind == "additional" and ids:
                    kwargs["references_acceptance_id"] = rng.choice(ids)
                try:
                    rec = c.record_acceptance(
                        "d1", 1, judgment_kind=kind,
                        human_decision=rng.choice(["accepted", "rejected"]),
                        human_by="t", format_ok=True, content_ok=True,
                        reason="理由", **kwargs)
                    ids.append(rec["acceptance_id"])
                except ValueError:
                    pass
            replaced = [r["replaces_acceptance_id"] for r in c.acceptance_records
                        if r.get("replaces_acceptance_id")]
            self.assertEqual(len(replaced), len(set(replaced)))
            r = Coordinator.reconstruct(c.store, MEMBERS)
            self.assertEqual(len(r.acceptance_records), len(c.acceptance_records))


if __name__ == "__main__":
    unittest.main()
