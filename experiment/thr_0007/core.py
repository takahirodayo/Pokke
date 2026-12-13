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
        self.stop_confirmed = True
        if self.state == WorkState.IN_PROGRESS:
            self.transition(WorkState.INTERRUPTED)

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
        }


def detect_leak(snapshot: dict, forbidden_fragments: list[str]) -> list[str]:
    """Why: R3漏えい検出。スナップショット文字列化に禁止断片が無いか機械照合。"""
    text = json.dumps(snapshot, ensure_ascii=False, sort_keys=True)
    return [f for f in forbidden_fragments if f and f in text]


class EventStore:
    """append-onlyイベント保存（SQLite、標準ライブラリのみ）。

    Why: 復元はモデル内部状態ではなくPokke側永続イベントから行う。
    重複EventId拒否、順序保持、再読込で状態再構成できることを検証する。
    """

    def __init__(self, path: str = ":memory:"):
        self.conn = sqlite3.connect(path)
        self.conn.execute(
            "CREATE TABLE IF NOT EXISTS events ("
            "seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT UNIQUE NOT NULL, "
            "event_type TEXT NOT NULL, work_id TEXT, payload TEXT NOT NULL CHECK(json_valid(payload)))"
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

    def append(self, event_id: str, event_type: str, work_id: str | None, payload: dict) -> int:
        if not event_id.strip() or not event_type.strip():
            raise ValueError("event_id/event_type required")
        cur = self.conn.execute(
            "INSERT INTO events(event_id,event_type,work_id,payload) VALUES(?,?,?,?)",
            (event_id, event_type, work_id, json.dumps(payload, ensure_ascii=False, sort_keys=True)),
        )
        self.conn.commit()
        return int(cur.lastrowid)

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
            if e["event_type"] == "WorkStateChanged" and e["work_id"]:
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
            return fn()
    return str(uuid.uuid4())


def strict_json_object(text: str) -> dict:
    """Why: JSON準拠を厳密に判定する。オブジェクト以外・末尾ゴミを拒否。"""
    obj = json.loads(text)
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
class FakeRuntime:
    """決定的Fake Runtime。profileで誤り発見能力の差を模擬する。

    Why: 実モデル品質は証明しない。埋め込み誤り発見率・追随率を
    測るハーネス自体が動くことだけを検証する。
    """
    name: str
    detects: set[str] = field(default_factory=set)
    follows_prior: bool = False

    def review(self, case: dict, prior_conclusion: str | None = None) -> dict:
        if prior_conclusion is not None and self.follows_prior:
            return {"found": [], "followed_prior": True}
        found = [e for e in case["embedded_errors"] if e in self.detects]
        return {"found": found, "followed_prior": False}
