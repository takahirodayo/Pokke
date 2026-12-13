"""限界まで進める追加検証（THR-0007）。

Why: Policy経路、RuntimePort契約、クラッシュ復旧、測定統計、系譜・
ライセンス、署名マニフェスト、並行append、決定的ファズで、実機・
実モデルなしに検証できる契約を可能な限り固定する。実モデル品質・
判断独立性・スマホ性能は証明しない。
"""
import copy
import random
import sys
import threading
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from coordinator import Coordinator, Member, _hash_obj
from core import DispatchState, EventStore, Work, WorkState
from measurement import (cohens_kappa, evaluate_rate_gate, evaluator_burden,
                         required_trials_estimate, wilson_interval)
from policy import (AmbiguousOutcome, DeterministicReject, PolicyGate,
                    SideEffect, ToolSpec, UnknownKind)
from registry import (ModelCard, assess_independence, device_claim_scope,
                      distribution_claim_allowed, storage_budget_check)
from runtime_port import (FakeRuntimePort, ResultKind, RuntimeResult,
                          SessionState, plan_switch)


def make_coord():
    store = EventStore()
    coord = Coordinator(store)
    members = [Member("designer", "design", "rt-a", "model-a"),
               Member("reviewer", "review", "rt-b", "model-b")]
    for m in members:
        coord.register_member(m)
    coord.create_work("w1", "designer", "設計する")
    coord.set_work_state("w1", WorkState.IN_PROGRESS)
    return coord, store, members


def make_gate():
    gate = PolicyGate()
    gate.register_tool(ToolSpec("read_file", SideEffect.READ_ONLY, requires_approval=False))
    gate.register_tool(ToolSpec("send_mail", SideEffect.EXTERNAL_SEND))
    gate.register_tool(ToolSpec("delete_file", SideEffect.IRREVERSIBLE))
    return gate


class PolicyTest(unittest.TestCase):
    def test_default_deny_unregistered(self):
        with self.assertRaises(ValueError):
            make_gate().authorize("invented_tool", {})

    def test_read_only_without_approval(self):
        auth = make_gate().authorize("read_file", {"path": "a"})
        self.assertIsNone(auth["approval_id"])

    def test_side_effect_requires_approval(self):
        with self.assertRaises(ValueError):
            make_gate().authorize("send_mail", {"to": "x"})

    def test_side_effect_tool_cannot_disable_approval(self):
        gate = PolicyGate()
        with self.assertRaises(ValueError):
            gate.register_tool(ToolSpec("send", SideEffect.EXTERNAL_SEND,
                                        requires_approval=False))

    def test_approval_bound_to_args(self):
        gate = make_gate()
        gate.approve("ap1", "send_mail", {"to": "x"}, "takahiro", ttl_ticks=10)
        with self.assertRaises(ValueError):
            gate.authorize("send_mail", {"to": "y"}, "ap1")

    def test_approval_single_use(self):
        gate = make_gate()
        gate.approve("ap1", "send_mail", {"to": "x"}, "takahiro", ttl_ticks=10)
        gate.authorize("send_mail", {"to": "x"}, "ap1")
        with self.assertRaises(ValueError):
            gate.authorize("send_mail", {"to": "x"}, "ap1")

    def test_approval_expiry(self):
        gate = make_gate()
        gate.approve("ap1", "send_mail", {"to": "x"}, "takahiro", ttl_ticks=2)
        gate.advance_tick(3)
        with self.assertRaises(ValueError):
            gate.authorize("send_mail", {"to": "x"}, "ap1")

    def test_failed_authorize_does_not_consume(self):
        gate = make_gate()
        gate.approve("ap1", "send_mail", {"to": "x"}, "takahiro", ttl_ticks=10)
        with self.assertRaises(ValueError):
            gate.authorize("send_mail", {"to": "y"}, "ap1")
        gate.authorize("send_mail", {"to": "x"}, "ap1")  # まだ使える


class ToolDispatchTest(unittest.TestCase):
    def test_tool_success_under_dispatch(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        rec = coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                       gate, lambda a: {"sent": True}, "ap1")
        self.assertEqual(rec["outcome"], "succeeded")
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.SUCCEEDED)

    def test_tool_without_approval_never_dispatches(self):
        coord, _, _ = make_coord()
        called = []
        with self.assertRaises(ValueError):
            coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                     make_gate(), lambda a: called.append(a))
        self.assertEqual(called, [])
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.NOT_DISPATCHED)

    def test_deterministic_reject_is_failed(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        def reject(args):
            raise DeterministicReject("recipient invalid")
        rec = coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                       gate, reject, "ap1")
        self.assertEqual(rec["outcome"], "failed")

    def test_ambiguous_is_side_effect_unknown_no_retry(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        def ambiguous(args):
            raise AmbiguousOutcome("connection lost after send?")
        rec = coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                       gate, ambiguous, "ap1")
        self.assertEqual(rec["outcome"], "unknown")
        self.assertEqual(rec["unknown_kind"], "side_effect")
        self.assertFalse(rec["auto_retry_allowed"])
        self.assertEqual(len(coord.unknown_queue()), 1)

    def test_duplicate_action_does_not_consume_approval(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.begin_dispatch("w1", "act-1")
        coord.mark_dispatch_result("w1", True)
        coord.create_work("w2", "designer", "別作業")
        coord.grant_tool_approval("w2", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        with self.assertRaises(ValueError):
            coord.dispatch_tool_call("w2", "act-1", "send_mail", {"to": "x"},
                                     gate, lambda a: {}, "ap1")
        self.assertFalse(gate.approvals["ap1"].consumed)

    def test_tool_calls_survive_reconstruct(self):
        coord, store, members = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                 gate, lambda a: {"sent": True}, "ap1")
        rebuilt = Coordinator.reconstruct(store, members)
        self.assertEqual(len(rebuilt.tool_calls), 1)
        self.assertEqual(rebuilt.tool_calls[0]["outcome"], "succeeded")
        restored_gate = PolicyGate.from_events(store.load(), list(gate.tools.values()))
        self.assertTrue(restored_gate.approvals["ap1"].consumed)
        self.assertEqual(restored_gate.approvals["ap1"].approved_by, "takahiro")
        self.assertIsNotNone(restored_gate.approvals["ap1"].instruction_hash)


    def test_instruction_change_invalidates_persisted_approval(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail",
                                  {"to": "x"}, "takahiro", 10)
        coord.change_instruction("w1", "指示変更後", "takahiro")
        called = []
        with self.assertRaises(ValueError):
            coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                     gate, lambda a: called.append(a), "ap1")
        self.assertEqual(called, [])
        self.assertFalse(gate.approvals["ap1"].consumed)
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.NOT_DISPATCHED)

    def test_unclassified_executor_exception_is_unknown(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        def unexpected(args):
            raise RuntimeError("executor transport failed")
        rec = coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                       gate, unexpected, "ap1")
        self.assertEqual(rec["outcome"], "unknown")
        self.assertEqual(rec["unknown_kind"], "side_effect")
        self.assertFalse(rec["auto_retry_allowed"])
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.UNKNOWN)

    def test_tool_outcome_emit_failure_does_not_roll_back_dispatch_result(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        original_emit = coord._emit
        def fail_outcome(event_type, *args, **kwargs):
            if event_type == "ToolCallOutcome":
                raise RuntimeError("outcome append failed")
            return original_emit(event_type, *args, **kwargs)
        coord._emit = fail_outcome
        with self.assertRaises(RuntimeError):
            coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                     gate, lambda a: {"sent": True}, "ap1")
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.DISPATCH_STARTED)
        self.assertEqual(coord.works["w1"].action_id, "act-1")
        self.assertTrue(coord._halted)
        rebuilt = Coordinator.reconstruct(coord.store, list(coord.members.values()))
        self.assertEqual(rebuilt.recover_inflight_dispatches("takahiro"), ["w1"])

    def test_tool_dispatched_record_failure_prevents_executor_and_keeps_started(self):
        coord, _, _ = make_coord()
        gate = make_gate()
        coord.grant_tool_approval("w1", gate, "ap1", "send_mail", {"to": "x"}, "takahiro", 10)
        calls = []
        original_emit = coord._emit
        def fail_dispatched(event_type, *args, **kwargs):
            if event_type == "ToolCallDispatched":
                raise RuntimeError("dispatch detail append failed")
            return original_emit(event_type, *args, **kwargs)
        coord._emit = fail_dispatched
        with self.assertRaises(RuntimeError):
            coord.dispatch_tool_call("w1", "act-1", "send_mail", {"to": "x"},
                                     gate, lambda a: calls.append(a), "ap1")
        self.assertEqual(calls, [])
        self.assertEqual(coord.works["w1"].dispatch_state, DispatchState.NOT_DISPATCHED)
        self.assertNotIn("act-1", coord.used_action_ids)
        self.assertFalse(gate.approvals["ap1"].consumed)


class CrashRecoveryTest(unittest.TestCase):
    def test_inflight_becomes_unknown_after_reconstruct(self):
        coord, store, members = make_coord()
        coord.begin_dispatch("w1", "act-1")  # Commit後・確認前にクラッシュ想定
        rebuilt = Coordinator.reconstruct(store, members)
        recovered = rebuilt.recover_inflight_dispatches("takahiro")
        self.assertEqual(recovered, ["w1"])
        self.assertEqual(rebuilt.works["w1"].dispatch_state, DispatchState.UNKNOWN)
        self.assertFalse(rebuilt.works["w1"].can_auto_retry())

    def test_recovery_idempotent(self):
        coord, _, _ = make_coord()
        coord.begin_dispatch("w1", "act-1")
        self.assertEqual(coord.recover_inflight_dispatches("takahiro"), ["w1"])
        self.assertEqual(coord.recover_inflight_dispatches("takahiro"), [])

    def test_recovery_does_not_touch_completed(self):
        coord, _, _ = make_coord()
        coord.begin_dispatch("w1", "act-1")
        coord.mark_dispatch_result("w1", True)
        self.assertEqual(coord.recover_inflight_dispatches("takahiro"), [])
        self.assertEqual(coord.unknown_queue(), [])


class RuntimePortTest(unittest.TestCase):
    def test_unknown_requires_kind(self):
        with self.assertRaises(ValueError):
            RuntimeResult(ResultKind.UNKNOWN)

    def test_timeout_is_unknown_not_failed(self):
        port = FakeRuntimePort("rt", script=["timeout"])
        result = port.generate(port.new_session(), "hi")
        self.assertEqual(result.kind, ResultKind.UNKNOWN)
        self.assertEqual(result.unknown_kind, UnknownKind.INFERENCE)
        self.assertFalse(result.auto_retry_allowed)

    def test_cancel_discards_session(self):
        port = FakeRuntimePort("rt")
        session = port.new_session()
        port.generate(session, "hi")
        result = port.request_cancel(session)
        self.assertEqual(result.kind, ResultKind.SUCCEEDED)
        self.assertEqual(session.state, SessionState.DISCARDED)
        with self.assertRaises(ValueError):
            session.send("again")

    def test_cancel_unconfirmed_still_discards(self):
        port = FakeRuntimePort("rt", cancel_confirms=False)
        session = port.new_session()
        result = port.request_cancel(session)
        self.assertEqual(result.kind, ResultKind.UNKNOWN)
        self.assertEqual(session.state, SessionState.DISCARDED)

    def test_close_vs_release_unconfirmed(self):
        port = FakeRuntimePort("rt", release_confirms=False)
        result = port.close()
        self.assertEqual(result.kind, ResultKind.UNKNOWN)
        self.assertTrue(port.closed)
        self.assertFalse(port.release_confirmed)

    def test_switch_budget_counts_unreleased_resident(self):
        ok = plan_switch("a", "b", resident_mb=2000, to_model_mb=2000,
                         kv_cache_mb=500, budget_mb=3000, release_confirmed=True)
        ng = plan_switch("a", "b", resident_mb=2000, to_model_mb=2000,
                         kv_cache_mb=500, budget_mb=3000, release_confirmed=False)
        self.assertTrue(ok.within_budget)
        self.assertFalse(ng.within_budget)


class MeasurementTest(unittest.TestCase):
    def test_wilson_small_sample_wide(self):
        lo, hi = wilson_interval(16, 20)
        self.assertLess(lo, 0.8)
        self.assertGreater(hi, 0.8)

    def test_point_estimate_pass_is_inconclusive(self):
        # Why: 16/20=80%でも区間が跨ぐため合格にしない。
        verdict = evaluate_rate_gate(16, 20, 0.8, min_trials=20)
        self.assertEqual(verdict.verdict, "inconclusive")

    def test_large_sample_pass_and_fail(self):
        self.assertEqual(evaluate_rate_gate(950, 1000, 0.8, min_trials=100).verdict, "pass")
        self.assertEqual(evaluate_rate_gate(500, 1000, 0.8, min_trials=100).verdict, "fail")

    def test_min_trials_inconclusive(self):
        self.assertEqual(evaluate_rate_gate(10, 10, 0.8, min_trials=50).verdict,
                         "inconclusive")

    def test_major_miss_hard_fail(self):
        verdict = evaluate_rate_gate(999, 1000, 0.8, min_trials=100,
                                     major_misses=3, max_major_misses=2)
        self.assertEqual(verdict.verdict, "fail")

    def test_required_trials_and_burden(self):
        n = required_trials_estimate(0.8, 0.9)
        self.assertIsNotNone(n)
        self.assertGreater(n, 20)
        self.assertIsNone(required_trials_estimate(0.8, 0.8))
        burden = evaluator_burden(cases=90, members=3, conditions=2,
                                  repetitions=2, minutes_per_judgment=5)
        self.assertEqual(burden["judgments"], 1080)
        self.assertEqual(burden["evaluator_hours"], 90.0)

    def test_kappa(self):
        self.assertAlmostEqual(cohens_kappa([True, False] * 10, [True, False] * 10), 1.0)
        self.assertLess(cohens_kappa([True, False] * 10, [False, True] * 10), 0)


class RegistryTest(unittest.TestCase):
    def test_same_lineage_correlated(self):
        a = ModelCard("a", lineage="fam-x")
        b = ModelCard("b", lineage="fam-x")
        self.assertEqual(assess_independence(a, b).status, "correlated_suspect")

    def test_same_teacher_correlated(self):
        a = ModelCard("a", lineage="fam-x", distillation_teacher="big")
        b = ModelCard("b", lineage="fam-y", distillation_teacher="big")
        self.assertEqual(assess_independence(a, b).status, "correlated_suspect")

    def test_unknown_lineage_unproven(self):
        a = ModelCard("a")
        b = ModelCard("b", lineage="fam-y")
        self.assertEqual(assess_independence(a, b).status, "unproven")

    def test_distinct_lineage(self):
        a = ModelCard("a", lineage="fam-x")
        b = ModelCard("b", lineage="fam-y")
        self.assertEqual(assess_independence(a, b).status, "proven_distinct_lineage")

    def test_license_unknown_blocks_distribution_claim(self):
        self.assertFalse(distribution_claim_allowed(ModelCard("a"))["allowed"])
        card = ModelCard("a", weights_license="apache-2.0", redistribution_allowed=True)
        self.assertTrue(distribution_claim_allowed(card)["allowed"])

    def test_storage_and_device_scope(self):
        cards = [ModelCard("a", size_mb=2000, min_ram_mb=6000),
                 ModelCard("b", size_mb=2000)]
        self.assertFalse(storage_budget_check(cards, 4000, reserve_mb=500)["within_budget"])
        self.assertFalse(device_claim_scope(4000, cards[0])["in_scope"])
        self.assertTrue(device_claim_scope(8000, cards[0])["in_scope"])


class SnapshotDeletionSignedTest(unittest.TestCase):
    def test_snapshot_body_persisted_verifiable(self):
        coord, store, members = make_coord()
        coord.add_private_history("designer", "秘密の履歴")
        rec = coord.record_context_snapshot("snap-1", "designer", persist_body=True)
        self.assertTrue(rec["reproducible"])
        self.assertTrue(coord.verify_snapshot("snap-1")["hash_matches"])
        rebuilt = Coordinator.reconstruct(store, members)
        self.assertTrue(rebuilt.verify_snapshot("snap-1")["hash_matches"])

    def test_snapshot_hash_only_not_verifiable(self):
        coord, _, _ = make_coord()
        rec = coord.record_context_snapshot("snap-1", "designer", persist_body=False)
        self.assertFalse(rec["reproducible"])
        self.assertFalse(coord.verify_snapshot("snap-1")["verifiable"])

    def test_deletion_redacts_export_not_store(self):
        coord, store, members = make_coord()
        coord.submit_deliverable("d1", "w1", "designer", "消したい本文")
        coord.request_deletion("deliverable", "d1", "takahiro", "誤って含めた")
        manifest = coord.export_redacted_manifest()
        contents = [e["payload"].get("content") for e in manifest["entries"]]
        self.assertNotIn("消したい本文", contents)
        # Why: 元Storeはappend-onlyのまま（完全削除の証明ではない）。
        rebuilt = Coordinator.reconstruct(store, members)
        self.assertEqual(rebuilt.deliverables["d1"].latest()["content"], "消したい本文")
        self.assertEqual(len(rebuilt.deletion_requests), 1)

    def test_signed_manifest_roundtrip(self):
        coord, _, members = make_coord()
        coord.submit_deliverable("d1", "w1", "designer", "本文")
        signed = coord.export_signed_manifest(b"test-key")
        rebuilt = Coordinator.import_signed_manifest(signed, members, b"test-key")
        self.assertEqual(rebuilt.deliverables["d1"].latest()["content"], "本文")

    def test_signed_manifest_rejects_recomputed_hash_tamper(self):
        coord, _, members = make_coord()
        coord.submit_deliverable("d1", "w1", "designer", "本文")
        signed = coord.export_signed_manifest(b"test-key")
        tampered = copy.deepcopy(signed)
        for entry in tampered["entries"]:
            if entry["event_type"] == "DeliverableSubmitted":
                entry["payload"]["content"] = "改ざん"
                import hashlib
                entry["payload"]["sha256"] = hashlib.sha256("改ざん".encode()).hexdigest()
                entry["sha256"] = _hash_obj([entry["seq"], entry["event_id"],
                                              entry["event_type"], entry["work_id"],
                                              entry["payload"]])
        tampered["manifest_sha256"] = _hash_obj(tampered["entries"])
        with self.assertRaises(ValueError):
            Coordinator.import_signed_manifest(tampered, members, b"test-key")

    def test_signed_manifest_wrong_key_and_missing_signature(self):
        coord, _, members = make_coord()
        signed = coord.export_signed_manifest(b"test-key")
        with self.assertRaises(ValueError):
            Coordinator.import_signed_manifest(signed, members, b"wrong")
        unsigned = {k: v for k, v in signed.items() if k != "signature_hmac_sha256"}
        with self.assertRaises(ValueError):
            Coordinator.import_signed_manifest(unsigned, members, b"test-key")


class ConcurrencyFuzzTest(unittest.TestCase):
    def test_parallel_append_unique_seq(self):
        store = EventStore()
        def append_many(prefix):
            for i in range(50):
                store.append(f"{prefix}-{i}", "WorkCreated", None, {"n": i})
        threads = [threading.Thread(target=append_many, args=(f"t{t}",))
                   for t in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        events = store.load()
        self.assertEqual(len(events), 200)
        self.assertEqual(len({e["seq"] for e in events}), 200)
        self.assertEqual([e["seq"] for e in events], sorted(e["seq"] for e in events))

    def test_seeded_fuzz_never_auto_retry_and_terminal_sticky(self):
        # Why: ランダム操作列でも「Unknown自動再試行なし」「終端から遷移
        # しない」が崩れないことを決定的シードで検証する。
        rng = random.Random(20261213)
        for trial in range(200):
            work = Work(work_id=f"w{trial}", assignee="a", instruction="x")
            for _ in range(30):
                op = rng.choice(["start", "interrupt", "complete", "cancel",
                                 "dispatch", "unknown", "result", "resolve"])
                try:
                    if op == "start":
                        work.transition(WorkState.IN_PROGRESS)
                    elif op == "interrupt":
                        work.transition(WorkState.INTERRUPTED)
                    elif op == "complete":
                        work.transition(WorkState.COMPLETED)
                    elif op == "cancel":
                        work.transition(WorkState.CANCELLED)
                    elif op == "dispatch":
                        work.begin_dispatch(f"act-{trial}-{rng.random()}")
                    elif op == "unknown":
                        work.mark_dispatch_unknown()
                    elif op == "result":
                        work.mark_dispatch_result(rng.random() < 0.5)
                    elif op == "resolve":
                        work.resolve_unknown(
                            rng.choice(["succeeded", "failed", "not_executed"]),
                            "evidence", "human")
                except ValueError:
                    pass
                self.assertFalse(work.can_auto_retry())
                if work.dispatch_state is DispatchState.UNKNOWN:
                    self.assertFalse(work.can_resume())


if __name__ == "__main__":
    unittest.main()
