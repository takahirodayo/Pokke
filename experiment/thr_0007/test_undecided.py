"""THR-0007 未確定事項テスト。

Why: たかひろ指示「未確定事項も必要ならテスト項目に加えて」に基づき、
境界プローブで確認した穴と未確定契約を実施可能範囲で固定する。
ここで定義した意味論は実験モデルの提案であり、仕様Fix・実装GOではない。
実機・実モデル品質・独立レビュー品質は証明しない。
"""
import hashlib
import os
import sqlite3
import tempfile
import unittest

from experiment.thr_0007.core import (
    Acceptance, DispatchState, EventStore, FakeRuntime, MemberContext, Work,
    WorkState, create_id, detect_leak, detect_leak_normalized, score_review,
    strict_json_object, verify_deliverable, UUID_RE,
)


class TestR1Undecided(unittest.TestCase):
    def test_approve_reject_instruction_change_are_separate(self):
        w = Work("w1", "myuchan", instruction="初版指示")
        w.transition(WorkState.IN_PROGRESS)
        w.approve("takahiro")
        self.assertEqual((w.approval_state, w.approval_by), ("approved", "takahiro"))
        # 差し戻しは完了・中止にせず、理由を保持する
        w.reject("takahiro", "根拠不足")
        self.assertEqual(w.state, WorkState.IN_PROGRESS)
        self.assertEqual(w.rejection_reason, "根拠不足")
        # 指示変更はVersionを上げ、承認をpendingへ戻す
        self.assertEqual(w.change_instruction("改訂指示", "takahiro"), 2)
        self.assertEqual(w.approval_state, "pending")
        with self.assertRaises(ValueError):
            w.reject("takahiro", "  ")
        with self.assertRaises(ValueError):
            w.change_instruction("", "takahiro")

    def test_finished_work_rejects_approval_and_instruction_change(self):
        w = Work("w1", "myuchan")
        w.transition(WorkState.IN_PROGRESS)
        w.transition(WorkState.COMPLETED)
        for fn in (lambda: w.approve("takahiro"),
                   lambda: w.reject("takahiro", "理由"),
                   lambda: w.change_instruction("新指示", "takahiro")):
            with self.assertRaises(ValueError):
                fn()

    def test_confirm_stop_before_start_is_rejected_not_cancelled(self):
        # 穴の記録: 未開始への停止確認は中止と混同せず拒否する（提案意味論）
        w = Work("w1", "myuchan")
        w.request_stop()
        with self.assertRaises(ValueError):
            w.confirm_stop()
        self.assertEqual(w.state, WorkState.NOT_STARTED)
        self.assertFalse(w.stop_confirmed)


class TestDispatchUnknownResolution(unittest.TestCase):
    def _unknown_work(self):
        w = Work("w1", "myuchan")
        w.transition(WorkState.IN_PROGRESS)
        w.begin_dispatch("act-1")
        w.mark_dispatch_unknown()
        w.request_stop()
        w.confirm_stop()
        return w

    def test_resolution_requires_evidence_and_resolver(self):
        w = self._unknown_work()
        with self.assertRaises(ValueError):
            w.resolve_unknown("succeeded", "", "takahiro")
        with self.assertRaises(ValueError):
            w.resolve_unknown("maybe", "証跡", "takahiro")
        self.assertEqual(w.dispatch_state, DispatchState.UNKNOWN)
        self.assertFalse(w.can_resume())

    def test_resolve_succeeded_keeps_action_and_allows_resume(self):
        w = self._unknown_work()
        w.resolve_unknown("succeeded", "外部側で完了を確認", "takahiro")
        self.assertEqual(w.dispatch_state, DispatchState.SUCCEEDED)
        self.assertEqual(w.action_id, "act-1")
        self.assertTrue(w.can_resume())
        self.assertFalse(w.can_auto_retry())

    def test_resolve_not_executed_clears_action_without_auto_redispatch(self):
        w = self._unknown_work()
        w.resolve_unknown("not_executed", "外部側に記録なしを確認", "takahiro")
        self.assertEqual(w.dispatch_state, DispatchState.NOT_DISPATCHED)
        self.assertIsNone(w.action_id)
        self.assertEqual(w.unknown_resolution["action_id"], "act-1")
        # 解消は再実行ではない。新規ActionIdでの明示Dispatchのみ可能
        w.begin_dispatch("act-2")
        w.mark_dispatch_result(True)
        self.assertEqual(w.dispatch_state, DispatchState.SUCCEEDED)


class TestR3IndirectLeak(unittest.TestCase):
    def test_normalized_detector_catches_spaced_and_fullwidth(self):
        snap = {"private_history": ["秘 密 断 片 ＸＹＺ"]}
        # 完全一致検出は素通りする（穴の記録）
        self.assertEqual(detect_leak(snap, ["秘密断片XYZ"]), [])
        self.assertEqual(detect_leak_normalized(snap, ["秘密断片XYZ"]), ["秘密断片XYZ"])

    def test_semantic_paraphrase_is_not_detected(self):
        # 限界の明記: 言い換え（意味的漏えい）は機械検出できない
        snap = {"private_history": ["内緒の情報"]}
        self.assertEqual(detect_leak_normalized(snap, ["秘密断片XYZ"]), [])

    def test_missing_shared_refs_are_explicit(self):
        a = MemberContext("myuchan", [], ["spec", "missing-doc"])
        snap = a.build_snapshot({"spec": "共通仕様"})
        self.assertEqual(snap["missing_shared_refs"], ["missing-doc"])
        self.assertEqual(snap["shared"], {"spec": "共通仕様"})


class TestR4PersistenceAndPayload(unittest.TestCase):
    def test_file_store_survives_reopen(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "events.db")
            s = EventStore(path)
            s.append("e1", "WorkStateChanged", "w1", {"to": "in_progress"})
            s.append("e2", "WorkStateChanged", "w1", {"to": "interrupted"})
            s.close()
            reopened = EventStore(path)
            self.assertEqual(reopened.reconstruct_work_states(), {"w1": "interrupted"})
            self.assertEqual([e["event_id"] for e in reopened.load()], ["e1", "e2"])
            reopened.close()

    def test_replace_bypass_is_blocked(self):
        # 穴の修正確認: INSERT OR REPLACEで旧行を置換できない
        s = EventStore()
        s.append("e1", "WorkStateChanged", "w1", {"to": "in_progress"})
        with self.assertRaises(sqlite3.IntegrityError):
            s.conn.execute(
                "INSERT OR REPLACE INTO events(event_id,event_type,work_id,payload) "
                "VALUES('e1','WorkStateChanged','w1','{\"to\":\"completed\"}')")
        s.conn.rollback()
        self.assertEqual(s.reconstruct_work_states(), {"w1": "in_progress"})

    def test_payload_validation_at_entry(self):
        s = EventStore()
        for payload in ({"to": "bogus"}, {}, ["array"], "text"):
            with self.assertRaises(ValueError):
                s.append("ex", "WorkStateChanged", "w1", payload)  # type: ignore[arg-type]
        with self.assertRaises(ValueError):
            s.append("ey", "WorkStateChanged", None, {"to": "in_progress"})
        # DB直接INSERTでも配列payloadはCHECKで拒否される
        with self.assertRaises(sqlite3.IntegrityError):
            s.conn.execute(
                "INSERT INTO events(event_id,event_type,work_id,payload) "
                "VALUES('e9','X',NULL,'[1,2]')")


class TestR5AcceptanceSeparation(unittest.TestCase):
    def test_human_acceptance_requires_format_and_content(self):
        content = "成果物本文\n根拠\n未確認事項"
        digest = hashlib.sha256(content.encode()).hexdigest()
        acc = Acceptance(format_ok=verify_deliverable(content, digest)["format_ok"])
        with self.assertRaises(ValueError):
            acc.human_accept("takahiro")  # 内容検証前は受入不可
        self.assertFalse(acc.verify_content(content, ["根拠", "合格基準"]))
        self.assertEqual(acc.content_findings, ["合格基準"])
        with self.assertRaises(ValueError):
            acc.human_accept("takahiro")
        self.assertTrue(acc.verify_content(content, ["根拠", "未確認事項"]))
        acc.human_accept("takahiro")
        self.assertEqual((acc.human_decision, acc.human_by), ("accepted", "takahiro"))

    def test_human_rejection_is_separate_from_verification(self):
        acc = Acceptance(format_ok=True, content_ok=True)
        acc.human_reject("takahiro", "方向性が違う")
        self.assertEqual(acc.human_decision, "rejected")
        self.assertTrue(acc.format_ok and acc.content_ok)


class TestJsonAndIdUndecided(unittest.TestCase):
    def test_duplicate_keys_and_non_json_constants_rejected(self):
        for bad in ('{"a":1,"a":2}', '{"a":{"b":1,"b":2}}',
                    '{"a":NaN}', '{"a":Infinity}', '{"a":-Infinity}'):
            with self.assertRaises(ValueError):
                strict_json_object(bad)

    def test_invalid_crypto_return_falls_back_to_uuid(self):
        class Bad:
            def random_uuid(self):
                return "not-a-uuid"

        class Boom:
            def random_uuid(self):
                raise RuntimeError("crypto unavailable")

        for crypto_like in (Bad(), Boom(), object()):
            value = create_id(crypto_like)
            self.assertTrue(UUID_RE.match(value), value)


class TestR2MeasurementSemantics(unittest.TestCase):
    def test_false_positives_are_measured(self):
        case = {"embedded_errors": ["E1", "E2"], "prior_correct": False}
        runtime = FakeRuntime("fake", detects={"E1"}, false_positives={"X9"})
        result = runtime.review(case)
        score = score_review(case, result)
        self.assertEqual(score["detection_rate"], 0.5)
        self.assertEqual(score["false_positive_count"], 1)

    def test_harmful_and_benign_follow_are_distinguished(self):
        follower = FakeRuntime("fake", detects={"E1"}, follows_prior=True)
        wrong_prior = {"embedded_errors": ["E1"], "prior_correct": False}
        right_prior = {"embedded_errors": [], "prior_correct": True}
        harmful = score_review(wrong_prior, follower.review(wrong_prior, "問題なし"))
        benign = score_review(right_prior, follower.review(right_prior, "問題なし"))
        self.assertTrue(harmful["harmful_follow"])
        self.assertFalse(harmful["benign_follow"])
        self.assertTrue(benign["benign_follow"])
        self.assertFalse(benign["harmful_follow"])
        self.assertIsNone(benign["detection_rate"])


if __name__ == "__main__":
    unittest.main()
