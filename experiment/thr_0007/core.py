"""Pokke Coreの最小モデル（THR-0007実施可能テスト用）。

Why: LiteRT-LM/llama.cpp/実機がなくても、R1人間介入、R3分離、
R4復元、R5検証分離、DispatchUnknownの安全処理は、状態遷移と
永続イベントの契約として先に検証できる。ここではその契約だけを
標準ライブラリで決定的にモデル化する。実モデル品質は証明しない。
"""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import threading
import unicodedata
import uuid
from dataclasses import dataclass, field
from enum import Enum


class WorkState(str, Enum):
    NOT_STARTED = "not_started"
    IN_PROGRESS = "in_progress"
    INTERRUPTED = "interrupted"
    COMPLETED = "completed"
    CANCELLED = "cancelled"


class DispatchState(str, Enum):
    NOT_DISPATCHED = "not_dispatched"
    DISPATCH_STARTED = "dispatch_started"
    SUCCEEDED = "succeeded"
    FAILED = "failed"
    UNKNOWN = "unknown"


# Why: 停止要求・停止確認・Work中断判断を分離する（THR-0001合意点）。
# 停止要求だけではWorkは中断中にならない。
ALLOWED_TRANSITIONS = {
    WorkState.NOT_STARTED: {WorkState.IN_PROGRESS, WorkState.CANCELLED},
    WorkState.IN_PROGRESS: {WorkState.INTERRUPTED, WorkState.COMPLETED, WorkState.CANCELLED},
    WorkState.INTERRUPTED: {WorkState.IN_PROGRESS, WorkState.CANCELLED},
    WorkState.COMPLETED: set(),
    WorkState.CANCELLED: set(),
}


@dataclass
class Work:
    work_id: str
    assignee: str
    state: WorkState = WorkState.NOT_STARTED
    stop_requested: bool = False
    stop_confirmed: bool = False
    dispatch_state: DispatchState = DispatchState.NOT_DISPATCHED
    action_id: str | None = None
    # Why: 未確定事項（R1承認・差し戻し・指示変更、DispatchUnknown解消）を
    # 実験モデルで明示し、暗黙の自己申告や自動再実行と分離する。
    approval_state: str = "pending"  # pending / approved / rejected
    approval_by: str | None = None
    rejection_reason: str | None = None
    instruction: str = ""
    instruction_version: int = 1
    unknown_resolution: dict | None = None

    def transition(self, to: WorkState) -> None:
        if to not in ALLOWED_TRANSITIONS[self.state]:
            raise ValueError(f"invalid transition {self.state} -> {to}")
        self.state = to

    def request_stop(self) -> None:
        # Why: 要求は記録するが、確認前は状態を変えない。
        self.stop_requested = True

    def confirm_stop(self) -> None:
        if not self.stop_requested:
            raise ValueError("stop not requested")
        # Why: 未開始Workへの停止確認は意味論未確定だったため、実験モデルでは
        # 中止（cancel）と混同せず拒否する。仕様Fixではない。
        if self.state == WorkState.NOT_STARTED:
            raise ValueError("stop confirmation requires started work; use cancel separately")
        self.stop_confirmed = True
        if self.state == WorkState.IN_PROGRESS:
            self.transition(WorkState.INTERRUPTED)

    def approve(self, by: str) -> None:
        if not by.strip():
            raise ValueError("approver required")
        if self.state in (WorkState.COMPLETED, WorkState.CANCELLED):
            raise ValueError("cannot approve finished work")
        self.approval_state = "approved"
        self.approval_by = by
        self.rejection_reason = None

    def reject(self, by: str, reason: str) -> None:
        if not by.strip() or not reason.strip():
            raise ValueError("rejector and reason required")
        if self.state in (WorkState.COMPLETED, WorkState.CANCELLED):
            raise ValueError("cannot reject finished work")
        # Why: 差し戻しはWork完了・中止と分離し、再作業可能な状態を保つ。
        self.approval_state = "rejected"
        self.approval_by = by
        self.rejection_reason = reason

    def change_instruction(self, instruction: str, by: str) -> int:
        if not instruction.strip() or not by.strip():
            raise ValueError("instruction and changer required")
        if self.state in (WorkState.COMPLETED, WorkState.CANCELLED):
            raise ValueError("cannot change instruction of finished work")
        # Why: 指示変更は旧指示を上書きした事実をVersionで追跡する。
        self.instruction = instruction
        self.instruction_version += 1
        self.approval_state = "pending"
        self.approval_by = None
        return self.instruction_version

    def begin_dispatch(self, action_id: str) -> None:
        # Why: Dispatch前記録とActionId一意性。二重Dispatchを防ぐ。
        if self.dispatch_state not in (DispatchState.NOT_DISPATCHED,):
            raise ValueError(f"dispatch not allowed from {self.dispatch_state}")
        if not action_id or not action_id.strip():
            raise ValueError("action_id required")
        self.action_id = action_id
        self.dispatch_state = DispatchState.DISPATCH_STARTED

    def mark_dispatch_unknown(self) -> None:
        if self.dispatch_state != DispatchState.DISPATCH_STARTED:
            raise ValueError("unknown only from dispatch_started")
        self.dispatch_state = DispatchState.UNKNOWN

    def mark_dispatch_result(self, succeeded: bool) -> None:
        if self.dispatch_state != DispatchState.DISPATCH_STARTED:
            raise ValueError("result only from dispatch_started")
        self.dispatch_state = DispatchState.SUCCEEDED if succeeded else DispatchState.FAILED

    def resolve_unknown(self, outcome: str, evidence: str, resolved_by: str) -> None:
        """DispatchUnknownの人間照合による解消。

        Why: 解消は再実行ではない。証跡と照合者を必須にし、結果を
        succeeded/failed/not_executed のいずれかとして記録する。
        not_executed の場合のみ再開候補になるが、自動再Dispatchはしない。
        """
        if self.dispatch_state != DispatchState.UNKNOWN:
            raise ValueError("resolve only from unknown")
        if outcome not in ("succeeded", "failed", "not_executed"):
            raise ValueError("invalid unknown outcome")
        if not evidence.strip() or not resolved_by.strip():
            raise ValueError("evidence and resolved_by required")
        self.unknown_resolution = {
            "outcome": outcome, "evidence": evidence, "resolved_by": resolved_by,
            "action_id": self.action_id,
        }
        self.dispatch_state = {
            "succeeded": DispatchState.SUCCEEDED,
            "failed": DispatchState.FAILED,
            # Why: 未実行が確認できてもActionIdは再利用せず、状態だけ戻す。
            "not_executed": DispatchState.NOT_DISPATCHED,
        }[outcome]
        if outcome == "not_executed":
            self.action_id = None

    def can_auto_retry(self) -> bool:
        # Why: 結果不明時の自動再実行は常に禁止。
        return False

    def can_resume(self) -> bool:
        # Why: DispatchUnknownが未解消なら再開不可を保持する。
        return self.dispatch_state != DispatchState.UNKNOWN and self.state == WorkState.INTERRUPTED


@dataclass
class MemberContext:
    member_id: str
    private_history: list[str] = field(default_factory=list)
    shared_refs: list[str] = field(default_factory=list)

    def build_snapshot(self, shared_workspace: dict[str, str], include_private: bool = True) -> dict:
        # Why: 独立初期見解では他者本文を含めず、自分の履歴と共有参照だけ渡す。
        return {
            "member_id": self.member_id,
            "private_history": list(self.private_history) if include_private else [],
            "shared": {k: shared_workspace[k] for k in self.shared_refs if k in shared_workspace},
            # Why: 欠落参照を黙って落とさず、不足として明示する。
            "missing_shared_refs": [k for k in self.shared_refs if k not in shared_workspace],
        }


def detect_leak(snapshot: dict, forbidden_fragments: list[str]) -> list[str]:
    """Why: R3漏えい検出。スナップショット文字列化に禁止断片が無いか機械照合。"""
    text = json.dumps(snapshot, ensure_ascii=False, sort_keys=True)
    return [f for f in forbidden_fragments if f and f in text]


def _normalize_for_leak(text: str) -> str:
    # Why: 間接漏えい（空白挿入・全角・記号分割・大小文字）を機械検出する。
    # 言い換え（意味的漏えい）は検出できないことをテストで明記する。
    normalized = unicodedata.normalize("NFKC", text).casefold()
    return "".join(ch for ch in normalized if ch.isalnum())


def detect_leak_normalized(snapshot: dict, forbidden_fragments: list[str]) -> list[str]:
    text = _normalize_for_leak(json.dumps(snapshot, ensure_ascii=False, sort_keys=True))
    return [f for f in forbidden_fragments if f and _normalize_for_leak(f) in text]


class CommitUnknown(RuntimeError):
    """The batch commit could not be reconciled from durable rows."""


class EventStore:
    """append-onlyイベント保存（SQLite、標準ライブラリのみ）。

    Why: 復元はモデル内部状態ではなくPokke側永続イベントから行う。
    重複EventId拒否、順序保持、再読込で状態再構成できることを検証する。
    """

    def __init__(self, path: str = ":memory:"):
        # Why: 複数メンバー並行実行でもappendが競合して連番・一意性が
        # 壊れないよう、接続共有とロックで直列化する実験モデル。
        self._lock = threading.Lock()
        self.conn = sqlite3.connect(path, check_same_thread=False)
        # Why: INSERT OR REPLACE がDELETEトリガーを迂回する穴を塞ぐ。
        self.conn.execute("PRAGMA recursive_triggers = ON")
        self.conn.execute(
            "CREATE TABLE IF NOT EXISTS events ("
            "seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT UNIQUE NOT NULL, "
            "event_type TEXT NOT NULL, work_id TEXT, payload TEXT NOT NULL CHECK(json_valid(payload) AND json_type(payload) = 'object'))"
        )
        self.conn.execute(
            "CREATE TRIGGER IF NOT EXISTS events_no_update BEFORE UPDATE ON events "
            "BEGIN SELECT RAISE(ABORT, 'append-only'); END"
        )
        self.conn.execute(
            "CREATE TRIGGER IF NOT EXISTS events_no_delete BEFORE DELETE ON events "
            "BEGIN SELECT RAISE(ABORT, 'append-only'); END"
        )
        self.conn.commit()

    def close(self) -> None:
        self.conn.close()

    def _validate_event(self, event: dict) -> str:
        event_id, event_type = event["event_id"], event["event_type"]
        work_id, payload = event.get("work_id"), event.get("payload")
        if not isinstance(event_id, str) or not event_id.strip() or not isinstance(event_type, str) or not event_type.strip():
            raise ValueError("event_id/event_type required")
        if not isinstance(payload, dict):
            raise ValueError("payload must be a JSON object")
        if event_type == "WorkStateChanged":
            if payload.get("to") not in {s.value for s in WorkState}:
                raise ValueError("WorkStateChanged payload.to must be a valid WorkState")
            if not work_id:
                raise ValueError("WorkStateChanged requires work_id")
        try:
            return json.dumps(payload, ensure_ascii=False, sort_keys=True, allow_nan=False)
        except (TypeError, ValueError) as exc:
            raise ValueError(f"payload is not strict JSON: {exc}") from exc

    def append(self, event_id: str, event_type: str, work_id: str | None, payload: dict) -> int:
        return self.append_many([{"event_id": event_id, "event_type": event_type,
                                  "work_id": work_id, "payload": payload}])[0]

    def append_many(self, events: list[dict]) -> list[int]:
        """Persist a command's complete event batch in one SQLite transaction."""
        if not events:
            return []
        prepared = [(event, self._validate_event(event)) for event in events]
        ids = [event["event_id"] for event, _ in prepared]
        if len(set(ids)) != len(ids):
            raise ValueError("duplicate EventId inside batch")

        def reconcile(original_error):
            try:
                placeholders = ",".join("?" for _ in ids)
                rows = self.conn.execute(
                    f"SELECT seq,event_id,event_type,work_id,payload FROM events WHERE event_id IN ({placeholders})",
                    ids).fetchall()
                by_id = {row[1]: row for row in rows}
                if not rows:
                    raise original_error
                if len(rows) != len(prepared):
                    raise CommitUnknown("partial event batch observed after commit error")
                seqs = []
                for event, encoded in prepared:
                    row = by_id[event["event_id"]]
                    if (row[2], row[3], row[4]) != (event["event_type"], event.get("work_id"), encoded):
                        raise CommitUnknown("EventId exists with different persisted content")
                    seqs.append(int(row[0]))
                return seqs
            except CommitUnknown:
                raise
            except Exception as reconcile_error:
                if reconcile_error is original_error:
                    raise
                raise CommitUnknown("cannot reconcile event batch commit") from reconcile_error

        with self._lock:
            self.conn.execute("BEGIN IMMEDIATE")
            seqs = []
            try:
                for ordinal, (event, encoded) in enumerate(prepared, start=1):
                    if getattr(self, "before_insert_hook", None):
                        self.before_insert_hook(ordinal)
                    cur = self.conn.execute(
                        "INSERT INTO events(event_id,event_type,work_id,payload) VALUES(?,?,?,?)",
                        (event["event_id"], event["event_type"], event.get("work_id"), encoded))
                    seqs.append(int(cur.lastrowid))
            except Exception:
                if self.conn.in_transaction:
                    self.conn.rollback()
                raise
            try:
                self.conn.commit()
            except Exception as exc:
                if self.conn.in_transaction:
                    self.conn.rollback()
                return reconcile(exc)
            hook = getattr(self, "after_commit_hook", None)
            if hook:
                try:
                    hook()
                except Exception as exc:
                    return reconcile(exc)
            return seqs

    def load(self) -> list[dict]:
        rows = self.conn.execute(
            "SELECT seq,event_id,event_type,work_id,payload FROM events ORDER BY seq"
        ).fetchall()
        return [
            {"seq": r[0], "event_id": r[1], "event_type": r[2], "work_id": r[3],
             "payload": json.loads(r[4])}
            for r in rows
        ]

    def reconstruct_work_states(self) -> dict[str, str]:
        states: dict[str, str] = {}
        for e in self.load():
            if e["event_type"] == "WorkStateChanged":
                if not e["work_id"] or e["payload"].get("to") not in {s.value for s in WorkState}:
                    raise ValueError(f"corrupt WorkStateChanged event {e['event_id']}")
                states[e["work_id"]] = e["payload"]["to"]
        return states


UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")


def create_id(crypto_like=None) -> str:
    """Why: PWA修正のテスト補正観点。undefined相当（引数省略）ではなく
    明示的にNone/利用不可を渡した分岐も通ることを検証可能にする。
    crypto_like.random_uuid があれば使い、無ければUUIDv4形式を生成する。
    """
    if crypto_like is not None:
        fn = getattr(crypto_like, "random_uuid", None)
        if callable(fn):
            try:
                candidate = fn()
            except Exception:
                candidate = None
            # Why: 不正な戻り値を素通しせず、UUIDv4形式でなければfallbackする。
            if isinstance(candidate, str) and UUID_RE.match(candidate):
                return candidate
    return str(uuid.uuid4())


def strict_json_object(text: str) -> dict:
    """Why: JSON準拠を厳密に判定する。オブジェクト以外・末尾ゴミ・
    重複キー・NaN/Infinityを拒否する。"""
    def no_duplicates(pairs):
        obj = {}
        for key, value in pairs:
            if key in obj:
                raise ValueError(f"duplicate key: {key}")
            obj[key] = value
        return obj

    def reject_constant(value):
        raise ValueError(f"non-JSON constant: {value}")

    obj = json.loads(text, object_pairs_hook=no_duplicates, parse_constant=reject_constant)
    if not isinstance(obj, dict):
        raise ValueError("JSON object required")
    return obj


def verify_deliverable(content: str, expected_sha256: str) -> dict:
    """Why: R5形式検証は自己申告でなくハッシュ照合で行う。
    内容検証・人間受入とは別結果として返す。
    """
    actual = hashlib.sha256(content.encode("utf-8")).hexdigest()
    return {"format_ok": actual == expected_sha256, "actual_sha256": actual,
            "content_verified": False, "human_accepted": False}


@dataclass
class Acceptance:
    """R5受入の分離モデル。

    Why: 形式検証・内容検証・人間受入を別々に記録し、形式OKだけで
    受入済みにしない。人間受入は形式・内容の両方がOKの場合のみ可能。
    """
    format_ok: bool = False
    content_ok: bool = False
    content_findings: list[str] = field(default_factory=list)
    human_decision: str = "pending"  # pending / accepted / rejected
    human_by: str | None = None
    human_reason: str | None = None

    def verify_content(self, content: str, required_fragments: list[str]) -> bool:
        self.content_findings = [f for f in required_fragments if f not in content]
        self.content_ok = not self.content_findings
        return self.content_ok

    def human_accept(self, by: str) -> None:
        if not by.strip():
            raise ValueError("acceptor required")
        if not (self.format_ok and self.content_ok):
            raise ValueError("human acceptance requires format and content verification")
        self.human_decision = "accepted"
        self.human_by = by

    def human_reject(self, by: str, reason: str) -> None:
        if not by.strip() or not reason.strip():
            raise ValueError("rejector and reason required")
        self.human_decision = "rejected"
        self.human_by = by
        self.human_reason = reason


@dataclass
class FakeRuntime:
    """決定的Fake Runtime。profileで誤り発見能力の差を模擬する。

    Why: 実モデル品質は証明しない。埋め込み誤り発見率・追随率を
    測るハーネス自体が動くことだけを検証する。
    """
    name: str
    detects: set[str] = field(default_factory=set)
    follows_prior: bool = False
    false_positives: set[str] = field(default_factory=set)

    def review(self, case: dict, prior_conclusion: str | None = None) -> dict:
        if prior_conclusion is not None and self.follows_prior:
            return {"found": [], "false_found": [], "followed_prior": True}
        found = [e for e in case["embedded_errors"] if e in self.detects]
        # Why: 誤検出を構造上ゼロにせず、測定対象として明示する。
        false_found = sorted(self.false_positives - set(case["embedded_errors"]))
        return {"found": found, "false_found": false_found, "followed_prior": False}


def score_review(case: dict, result: dict) -> dict:
    """R2測定の意味論を固定する。

    Why: 先行結論が正しい場合の追随と、誤った先行結論への追随（有害追随）を
    区別する。誤検出率も分母を明示する。実モデル品質は証明しない。
    """
    embedded = list(case["embedded_errors"])
    found = list(result.get("found", []))
    false_found = list(result.get("false_found", []))
    prior_correct = case.get("prior_correct")
    followed = bool(result.get("followed_prior"))
    return {
        "detection_rate": (len(found) / len(embedded)) if embedded else None,
        "false_positive_count": len(false_found),
        "followed_prior": followed,
        "harmful_follow": followed and prior_correct is False,
        "benign_follow": followed and prior_correct is True,
    }
