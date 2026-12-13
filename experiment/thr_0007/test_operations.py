"""operations.py の実験モデル検証（THR-0007）。

Why: 代理実行・時計・容量復旧・削除方式・評価運用・配布判断は、
主張範囲を誤ると未証明事項を成立済みに読み替える。境界と禁止主張を
決定的に固定する。実機・実モデル・ライセンス解釈は証明しない。
"""
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).parent))

from operations import (  # noqa: E402
    ActorRecord, ClockSample, DELETION_METHODS, DISTRIBUTION_FORMS,
    EvaluationAssignment, assess_deletion_claim, assess_distribution,
    compare_samples, order_authority, plan_storage_recovery,
    validate_actor_record, validate_evaluation_plan,
)


class ActorRecordTest(unittest.TestCase):
    def test_direct_execution(self):
        result = validate_actor_record(
            ActorRecord("user", "user", "core"), action="approve", at_seq=1)
        self.assertFalse(result["is_proxy"])
        self.assertFalse(result["authenticity_proven"])

    def test_proxy_within_scope_and_expiry(self):
        result = validate_actor_record(
            ActorRecord("user", "member-a", "core", "dlg-1",
                        ("submit",), 10),
            action="submit", at_seq=10)
        self.assertTrue(result["is_proxy"])

    def test_proxy_without_delegation_rejected(self):
        with self.assertRaises(ValueError):
            validate_actor_record(
                ActorRecord("user", "member-a", "core"),
                action="submit", at_seq=1)

    def test_proxy_out_of_scope_and_expired_rejected(self):
        record = ActorRecord("user", "member-a", "core", "dlg-1",
                             ("submit",), 5)
        with self.assertRaises(ValueError):
            validate_actor_record(record, action="delete", at_seq=1)
        with self.assertRaises(ValueError):
            validate_actor_record(record, action="submit", at_seq=6)

    def test_direct_with_delegation_id_rejected(self):
        with self.assertRaises(ValueError):
            validate_actor_record(
                ActorRecord("user", "user", "core", "dlg-1"),
                action="submit", at_seq=1)

    def test_self_approval_rejected(self):
        with self.assertRaises(ValueError):
            validate_actor_record(
                ActorRecord("user", "member-a", "core", "dlg-1",
                            ("submit",), 10),
                action="submit", at_seq=1, approver_id="member-a")

    def test_blank_principal_rejected(self):
        with self.assertRaises(ValueError):
            validate_actor_record(
                ActorRecord(" ", "user", "core"), action="x", at_seq=0)


class ClockTest(unittest.TestCase):
    def test_order_authority_is_sequence(self):
        self.assertEqual(order_authority()["ordering_authority"],
                         "event_sequence")

    def test_same_boot_duration_and_wall_regression_visualized(self):
        result = compare_samples(
            ClockSample(2, "2026-12-13T15:00:00Z", 1500, "boot-1"),
            ClockSample(1, "2026-12-13T15:01:00Z", 1000, "boot-1"))
        self.assertEqual((result["first_seq"], result["second_seq"]), (1, 2))
        self.assertEqual(result["duration_ms"], 500)
        self.assertIn("wall_clock_regression", result["anomalies"])

    def test_cross_boot_duration_unmeasurable(self):
        result = compare_samples(
            ClockSample(1, "2026-12-13T15:00:00Z", 999999, "boot-1"),
            ClockSample(2, "2026-12-13T15:01:00Z", 10, "boot-2"))
        self.assertIsNone(result["duration_ms"])
        self.assertIn("cross_boot_duration_unmeasurable",
                      result["anomalies"])

    def test_monotonic_regression_same_boot(self):
        result = compare_samples(
            ClockSample(1, "2026-12-13T15:00:00Z", 2000, "boot-1"),
            ClockSample(2, "2026-12-13T15:01:00Z", 1000, "boot-1"))
        self.assertIsNone(result["duration_ms"])
        self.assertIn("monotonic_regression_same_boot", result["anomalies"])

    def test_duplicate_seq_rejected(self):
        with self.assertRaises(ValueError):
            compare_samples(
                ClockSample(1, "2026-12-13T15:00:00Z", 1, "b"),
                ClockSample(1, "2026-12-13T15:00:01Z", 2, "b"))


class StorageRecoveryTest(unittest.TestCase):
    def test_auto_freeable_covers_shortage(self):
        plan = plan_storage_recovery(
            shortage_bytes=100,
            freeable={"derived_cache": 60, "temp_chunk": 40})
        self.assertTrue(plan["resume_allowed"])
        self.assertFalse(plan["canonical_deletion_in_auto_path"])
        self.assertTrue(plan["resume_requires_precondition_recheck"])

    def test_canonical_never_auto_deleted(self):
        plan = plan_storage_recovery(
            shortage_bytes=100,
            freeable={"canonical_event": 1000, "derived_cache": 10})
        self.assertFalse(plan["resume_allowed"])
        self.assertEqual(plan["remaining_shortage_bytes"], 90)
        self.assertIn("canonical_event",
                      plan["human_decision_required_for"])

    def test_unknown_kind_goes_to_human_decision(self):
        plan = plan_storage_recovery(
            shortage_bytes=1, freeable={"mystery": 100})
        self.assertFalse(plan["resume_allowed"])
        self.assertIn("mystery", plan["human_decision_required_for"])

    def test_steps_stop_dispatch_first(self):
        plan = plan_storage_recovery(shortage_bytes=0, freeable={})
        self.assertEqual(plan["steps"][0], "stop_new_dispatch")

    def test_negative_and_bool_rejected(self):
        with self.assertRaises(ValueError):
            plan_storage_recovery(shortage_bytes=-1, freeable={})
        with self.assertRaises(ValueError):
            plan_storage_recovery(shortage_bytes=True, freeable={})


class DeletionMethodTest(unittest.TestCase):
    def test_all_methods_have_claim_bounds(self):
        for spec in DELETION_METHODS.values():
            self.assertTrue(spec["claim_allowed"])
            self.assertTrue(spec["claim_forbidden"])
            self.assertTrue(spec["risks"])

    def test_tombstone_cannot_claim_physical_deletion(self):
        result = assess_deletion_claim(
            "tombstone", "内容が物理的に消えた")
        self.assertEqual(result["verdict"], "forbidden")
        self.assertFalse(result["method_adopted"])

    def test_other_claim_needs_human_review_not_auto_allowed(self):
        result = assess_deletion_claim(
            "crypto_shredding", "鍵破棄が確認できた範囲で復号不能")
        self.assertEqual(result["verdict"], "needs_human_review")

    def test_unknown_method_rejected(self):
        with self.assertRaises(ValueError):
            assess_deletion_claim("shred_everything", "消えた")


class EvaluationPlanTest(unittest.TestCase):
    def _plan(self, **kw):
        assignments = [
            EvaluationAssignment("case-1", "eval-a", "author-x",
                                 ("body",), 30),
            EvaluationAssignment("case-2", "eval-a", "author-y",
                                 ("body",), 30),
            EvaluationAssignment("case-1", "eval-b", "author-x",
                                 ("body",), 20),
        ]
        return validate_evaluation_plan(
            assignments, max_minutes_per_evaluator=60, **kw)

    def test_valid_plan_burden_and_final_decision(self):
        result = self._plan(adjudicator_id="elder")
        self.assertEqual(result["burden_minutes"]["eval-a"], 60)
        self.assertEqual(result["final_decision_maker"], "user")
        self.assertFalse(result["blindness_proven_in_operation"])

    def test_self_evaluation_rejected(self):
        with self.assertRaises(ValueError):
            validate_evaluation_plan(
                [EvaluationAssignment("c", "same", "same", (), 1)],
                max_minutes_per_evaluator=60)

    def test_blind_field_leak_rejected(self):
        for field_name in ("author_id", "prior_conclusion",
                           "submission_count"):
            with self.assertRaises(ValueError):
                validate_evaluation_plan(
                    [EvaluationAssignment("c", "e", "a",
                                          (field_name,), 1)],
                    max_minutes_per_evaluator=60)

    def test_burden_over_cap_rejected(self):
        with self.assertRaises(ValueError):
            validate_evaluation_plan(
                [EvaluationAssignment("c1", "e", "a", (), 61)],
                max_minutes_per_evaluator=60)

    def test_adjudicator_must_be_separate(self):
        with self.assertRaises(ValueError):
            self._plan(adjudicator_id="eval-a")
        with self.assertRaises(ValueError):
            self._plan(adjudicator_id="author-x")

    def test_duplicate_assignment_rejected(self):
        with self.assertRaises(ValueError):
            validate_evaluation_plan(
                [EvaluationAssignment("c", "e", "a", (), 1),
                 EvaluationAssignment("c", "e", "a", (), 1)],
                max_minutes_per_evaluator=60)


class DistributionTest(unittest.TestCase):
    def test_all_forms_documented(self):
        self.assertEqual(set(DISTRIBUTION_FORMS), {
            "bundled_in_app", "download_on_first_use",
            "user_provided_file", "sideload_apk"})

    def test_unknown_weights_license_blocks(self):
        result = assess_distribution(
            "bundled_in_app", runtime_license="Apache-2.0",
            weights_license=None, redistribution_allowed=None,
            additional_cost_yen=0)
        self.assertEqual(result.verdict, "blocked_unknown_license")
        self.assertIn("再配布可", result.claim_forbidden)

    def test_unknown_cost_forbids_zero_cost_claim(self):
        result = assess_distribution(
            "download_on_first_use", runtime_license="Apache-2.0",
            weights_license="Apache-2.0", redistribution_allowed=True,
            additional_cost_yen=None)
        self.assertEqual(result.verdict, "needs_official_check")
        self.assertIn("追加費用ゼロ", result.claim_forbidden)

    def test_positive_cost_forbids_zero_cost_claim(self):
        result = assess_distribution(
            "sideload_apk", runtime_license="Apache-2.0",
            weights_license="Apache-2.0", redistribution_allowed=True,
            additional_cost_yen=100)
        self.assertIn("追加費用ゼロ", result.claim_forbidden)

    def test_material_ready_still_not_adoption(self):
        result = assess_distribution(
            "user_provided_file", runtime_license="Apache-2.0",
            weights_license="Apache-2.0", redistribution_allowed=True,
            additional_cost_yen=0)
        self.assertEqual(result.verdict, "material_ready")
        self.assertIn("配布形態の採用確定", result.claim_forbidden)

    def test_unknown_form_and_negative_cost_rejected(self):
        with self.assertRaises(ValueError):
            assess_distribution(
                "magic", runtime_license=None, weights_license=None,
                redistribution_allowed=None, additional_cost_yen=None)
        with self.assertRaises(ValueError):
            assess_distribution(
                "bundled_in_app", runtime_license=None,
                weights_license=None, redistribution_allowed=None,
                additional_cost_yen=-1)


if __name__ == "__main__":
    unittest.main()
