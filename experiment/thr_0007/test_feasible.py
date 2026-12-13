"""THR-0007実施可能テスト。

Why: 実機・モデル取得・追加費用なしで測れる契約だけを対象にする。
合格しても実モデル品質・スマホ性能・独立レビュー品質は証明しない。
"""
import hashlib
import sqlite3
import unittest

from experiment.thr_0007.core import (
    DispatchState, EventStore, FakeRuntime, MemberContext, Work, WorkState,
    create_id, detect_leak, strict_json_object, verify_deliverable, UUID_RE,
)


class TestR1Intervention(unittest.TestCase):
    def test_stop_request_alone_does_not_interrupt(self):
        w = Work("w1", "myuchan"); w.transition(WorkState.IN_PROGRESS)
        w.request_stop()
        self.assertEqual(w.state, WorkState.IN_PROGRESS)
        self.assertTrue(w.stop_requested); self.assertFalse(w.stop_confirmed)

    def test_stop_confirm_interrupts_and_resume_allowed(self):
        w = Work("w1", "myuchan"); w.transition(WorkState.IN_PROGRESS)
        w.request_stop(); w.confirm_stop()
        self.assertEqual(w.state, WorkState.INTERRUPTED); self.assertTrue(w.can_resume())

    def test_invalid_transition_rejected(self):
        w = Work("w1", "myuchan")
        with self.assertRaises(ValueError):
            w.transition(WorkState.COMPLETED)


class TestDispatchUnknown(unittest.TestCase):
    def test_unknown_blocks_retry_and_resume(self):
        w = Work("w1", "myuchan"); w.transition(WorkState.IN_PROGRESS)
        w.begin_dispatch("act-1"); w.mark_dispatch_unknown()
        self.assertEqual(w.dispatch_state, DispatchState.UNKNOWN)
        self.assertFalse(w.can_auto_retry()); self.assertFalse(w.can_resume())

    def test_double_dispatch_rejected(self):
        w = Work("w1", "myuchan"); w.begin_dispatch("act-1")
        with self.assertRaises(ValueError):
            w.begin_dispatch("act-2")


class TestR3Isolation(unittest.TestCase):
    def test_snapshot_excludes_other_private(self):
        shared = {"spec": "共通仕様", "draft": "設計案"}
        a = MemberContext("myuchan", ["みゅーちゃん私的履歴"], ["spec"])
        snap = a.build_snapshot(shared)
        self.assertEqual(detect_leak(snap, ["チャッピー私的履歴", "クロちゃん私的履歴"]), [])
        self.assertIn("共通仕様", str(snap))

    def test_leak_detector_catches_fragment(self):
        snap = {"member_id": "x", "private_history": ["秘密断片XYZ"]}
        self.assertEqual(detect_leak(snap, ["秘密断片XYZ"]), ["秘密断片XYZ"])


class TestR4Restore(unittest.TestCase):
    def test_event_store_append_only_and_reconstruct(self):
        s = EventStore()
        s.append("e1", "WorkStateChanged", "w1", {"to": "in_progress"})
        s.append("e2", "WorkStateChanged", "w1", {"to": "interrupted"})
        self.assertEqual(s.reconstruct_work_states(), {"w1": "interrupted"})
        with self.assertRaises(sqlite3.IntegrityError):
            s.append("e1", "WorkStateChanged", "w1", {"to": "completed"})
        with self.assertRaises(sqlite3.IntegrityError):
            s.conn.execute("UPDATE events SET event_type='x' WHERE event_id='e1'")
        with self.assertRaises(sqlite3.IntegrityError):
            s.conn.execute("DELETE FROM events WHERE event_id='e1'")

    def test_invalid_payload_rejected_by_check(self):
        s = EventStore()
        with self.assertRaises(sqlite3.IntegrityError):
            s.conn.execute(
                "INSERT INTO events(event_id,event_type,work_id,payload) VALUES('e9','X',NULL,'not-json')")


class TestR5Verifier(unittest.TestCase):
    def test_format_verification_separate_from_acceptance(self):
        content = "成果物本文"
        digest = hashlib.sha256(content.encode()).hexdigest()
        r = verify_deliverable(content, digest)
        self.assertTrue(r["format_ok"]); self.assertFalse(r["content_verified"])
        self.assertFalse(r["human_accepted"])
        self.assertFalse(verify_deliverable(content + "改変", digest)["format_ok"])


class TestJsonAndId(unittest.TestCase):
    def test_strict_json_object(self):
        self.assertEqual(strict_json_object('{"a":1}'), {"a": 1})
        for bad in ('[1,2]', '{"a":1} garbage', 'not json', '"text"'):
            with self.assertRaises(Exception):
                strict_json_object(bad)

    def test_create_id_explicit_none_branch(self):
        # Why: テスト補正観点。省略ではなく明示Noneで不在分岐を通す。
        ids = {create_id(None) for _ in range(1000)}
        self.assertEqual(len(ids), 1000)
        self.assertTrue(all(UUID_RE.match(i) for i in ids))

    def test_create_id_uses_crypto_when_present(self):
        class C:
            def random_uuid(self): return "11111111-1111-4111-8111-111111111111"
        self.assertEqual(create_id(C()), "11111111-1111-4111-8111-111111111111")


class TestR2Harness(unittest.TestCase):
    def test_embedded_error_harness_measures_difference(self):
        case = {"embedded_errors": ["E1", "E2", "E3"]}
        strong = FakeRuntime("different-model-fake", detects={"E1", "E2", "E3"})
        weak = FakeRuntime("same-model-fake", detects={"E1"}, follows_prior=True)
        self.assertEqual(len(strong.review(case)["found"]), 3)
        # Why: 先行結論提示後は追随を検出できること（ハーネス検証のみ）
        r = weak.review(case, prior_conclusion="問題なし")
        self.assertTrue(r["followed_prior"]); self.assertEqual(r["found"], [])


if __name__ == "__main__":
    unittest.main()
