"""Pokke Core骨格のCoordinatorモデル（THR-0007検証ブランチ）。

Why: core.py の個別契約（R1介入、DispatchUnknown、R3分離、R4復元、
R5受入分離）が、一連のワークフローとしてつながるかを実機・実モデル
なしで検証する。依頼→担当作成→独立初期見解→人間途中介入→改訂→
検証→人間受入、途中での停止・再開、アプリ終了を模した再構築までを
決定的にモデル化する。

ここで定義する意味論は実験モデルの提案であり、仕様Fix・技術選定Fix・
製品実装GOではない。実モデル品質、判断独立性、スマホ性能は証明しない。
Fake Runtimeの応答は固定であり、R2独立性の証拠にはならない。
"""
from __future__ import annotations

import copy
import hashlib
import hmac
import json
from datetime import datetime, timezone
from dataclasses import dataclass, field

from policy import AmbiguousOutcome, DeterministicReject, PolicyGate, UnknownKind
from governance import classify_restore_anomaly, validate_message_exception
from core import (
    Acceptance,
    CommitUnknown,
    DispatchState,
    EventStore,
    FakeRuntime,
    MemberContext,
    Work,
    WorkState,
    detect_leak_normalized,
    strict_json_object,
    verify_deliverable,
)


def _hash_obj(obj: object) -> str:
    """Why: 入力スナップショット・成果物の同一性を内容ハッシュで追跡する。"""
    text = json.dumps(obj, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


# Why: イベントカタログをコード側の正本候補として一箇所に置き、
# DESIGN_ALIGNMENT.mdの表と自動照合できるようにする（提案・未合意）。
# 分類はCanonical（状態再構築に必須）/Observational（観測記録）。
EVENT_CATALOG: dict[str, tuple[str, tuple[str, ...]]] = {
    "RequestCreated": ("Canonical", ("request_id", "recipient", "body", "message_id")),
    "CorrectionSent": ("Canonical", ("message_id", "original_message_id", "recipient", "body", "request_id")),
    "WorkCreated": ("Canonical", ("assignee", "instruction")),
    "WorkStateChanged": ("Canonical", ("to",)),
    "DeliverableSubmitted": ("Canonical", ("deliverable_id", "author", "version", "content", "sha256")),
    "RoundStarted": ("Canonical", ("round_id", "deliverable_id", "required_reviewers")),
    "OpinionSubmitted": ("Canonical", ("round_id", "member_id", "opinion")),
    "RoundCompleted": ("Canonical", ("round_id",)),
    "MemberRunCompleted": ("Observational", ("member_id", "model_id", "runtime_id", "process_run_id", "snapshot_sha256", "result")),
    "MemberModelSwapped": ("Canonical", ("member_id", "new_model_id")),
    "MemberHistoryAdded": ("Canonical", ("member_id", "text")),
    "WorkspaceShared": ("Canonical", ("key", "value")),
    "StopRequested": ("Canonical", ("by",)),
    "StopConfirmed": ("Canonical", ("by",)),
    "WorkApproved": ("Canonical", ("by",)),
    "ActionRequested": ("Canonical", ("action_id", "tool", "args_hash", "instruction_version", "instruction_hash")),
    "ApprovalGranted": ("Canonical", ("approval_id", "tool", "args_hash", "approved_by", "expires_at_tick", "instruction_hash")),
    "ApprovalConsumed": ("Canonical", ("approval_id", "action_id", "tool", "args_hash", "instruction_hash")),
    "WorkRejected": ("Canonical", ("by", "reason")),
    "InstructionChanged": ("Canonical", ("instruction", "by", "instruction_version")),
    "DispatchStarted": ("Canonical", ("action_id",)),
    "DispatchUnknown": ("Canonical", ("action_id",)),
    "DispatchResult": ("Canonical", ("action_id", "succeeded")),
    "DispatchUnknownResolved": ("Canonical", ("action_id", "outcome", "evidence", "resolved_by")),
    "ToolCallDispatched": ("Canonical", ("work_id", "action_id", "tool", "args_hash")),
    "ToolCallOutcome": ("Canonical", ("work_id", "action_id", "tool", "outcome")),
    "ContextSnapshotRecorded": ("Observational", ("snapshot_id", "member_id", "snapshot_sha256", "body_persisted")),
    "DeletionRequested": ("Canonical", ("target_kind", "target_id", "by", "reason")),
    "AcceptanceRecorded": ("Canonical", ("deliverable_id", "version", "format_ok", "content_ok", "human_decision", "human_by")),
    "SystemNoticeRecorded": ("Observational", ("message_id", "body", "reason")),
    "BroadcastInstructionRecorded": ("Canonical", ("broadcast_id", "message_id", "recipient", "body", "reason")),
}
EVENT_SCHEMA_VERSION = 1
SUPPORTED_SCHEMA_VERSIONS = {1}
SOURCE_KINDS = {"human", "agent", "system"}
ENVELOPE_KEYS = ("occurred_at", "recorded_at", "source_kind", "source_id", "schema_version")


def _parse_utc(value: object, field_name: str) -> datetime:
    """Why: 時刻はUTC ISO 8601（末尾Z）のみ受理し、naive/offset付きを
    黙って解釈しない。端末時刻の真正性はこれでは証明できない。"""
    if not isinstance(value, str) or not value.endswith("Z"):
        raise ValueError(f"{field_name} must be UTC ISO 8601 ending with Z")
    try:
        parsed = datetime.fromisoformat(value[:-1] + "+00:00")
    except ValueError as exc:
        raise ValueError(f"{field_name} is not valid ISO 8601: {value!r}") from exc
    if parsed.tzinfo is None:
        raise ValueError(f"{field_name} must carry timezone")
    return parsed.astimezone(timezone.utc)


def validate_event_envelope(payload: dict) -> int:
    """封筒（時刻・主体・版）を検証しschema_versionを返す。

    Why: 封筒が全く無い旧イベントはlegacy v0として区別して受理するが、
    一部だけある・型が違う・未知の将来版は黙殺せず拒否する（Fail Closed）。
    前方互換をどうするかはP0未決であり、これは実験モデルの提案。
    順序の権威はEventSequenceであり、時刻逆転（時刻変更）自体は
    拒否せず検出対象として残す。
    """
    present = [k for k in ENVELOPE_KEYS if k in payload]
    if not present:
        return 0
    if len(present) != len(ENVELOPE_KEYS):
        raise ValueError(f"partial event envelope: present={present}")
    version = payload["schema_version"]
    if type(version) is not int:
        raise ValueError("schema_version must be int")
    if version not in SUPPORTED_SCHEMA_VERSIONS:
        raise ValueError(f"unsupported schema_version: {version}")
    if payload["source_kind"] not in SOURCE_KINDS:
        raise ValueError(f"invalid source_kind: {payload['source_kind']!r}")
    if not isinstance(payload["source_id"], str) or not payload["source_id"].strip():
        raise ValueError("source_id required")
    occurred = _parse_utc(payload["occurred_at"], "occurred_at")
    recorded = _parse_utc(payload["recorded_at"], "recorded_at")
    if recorded < occurred:
        raise ValueError("recorded_at must not precede occurred_at")
    return version


def _atomic(fn):
    """Buffer nested events and commit the root command as one EventStore batch."""
    def restore(self, snapshot):
        (self.members, self.contexts, self.shared_workspace, self.requests,
         self.works, self.deliverables, self.rounds, self.acceptances,
         self.messages, self.trace, self.used_action_ids,
         self.snapshots, self.deletion_requests, self.tool_calls,
         self.acceptance_records, self._acceptance_seq,
         self._event_seq, self._process_seq) = snapshot

    def wrapper(self, *args, **kwargs):
        if getattr(self, "_halted", False):
            raise RuntimeError("Coordinator halted; reconstruct from EventStore before continuing")
        depth = getattr(self, "_atomic_depth", 0)
        root = depth == 0
        snapshot = copy.deepcopy((
            self.members, self.contexts, self.shared_workspace, self.requests,
            self.works, self.deliverables, self.rounds, self.acceptances,
            self.messages, self.trace, self.used_action_ids,
            self.snapshots, self.deletion_requests, self.tool_calls,
            self.acceptance_records, self._acceptance_seq,
            self._event_seq, self._process_seq))
        if root:
            self._pending_events = []
        pending_start = len(self._pending_events)
        self._atomic_depth = depth + 1
        try:
            result = fn(self, *args, **kwargs)
        except Exception:
            self._atomic_depth = depth
            del self._pending_events[pending_start:]
            if root:
                restore(self, snapshot)
                self._pending_events = None
            raise

        self._atomic_depth = depth
        if root:
            pending = self._pending_events
            self._pending_events = None
            try:
                self.store.append_many(pending)
            except CommitUnknown:
                self._halted = True
                restore(self, snapshot)
                raise
            except Exception:
                restore(self, snapshot)
                raise
        return result
    return wrapper

@dataclass
class Member:
    """Why: MemberId（役割）とRuntimeId（実行基盤）を分離し、モデル交換後も
    履歴・成果物・タスク状態をPokke側に保持できることを検証する。"""

    member_id: str
    role: str
    runtime_id: str
    model_id: str


@dataclass
class Deliverable:
    """Why: DeliverableId（論理成果物）とVersion（提出ごと）を分離する。
    提出＝受入ではなく、AcceptanceはVersionを指定して別に記録する。"""

    deliverable_id: str
    work_id: str
    author: str
    versions: list[dict] = field(default_factory=list)

    def submit(self, content: str) -> int:
        version = len(self.versions) + 1
        self.versions.append({
            "version": version,
            "content": content,
            "sha256": hashlib.sha256(content.encode("utf-8")).hexdigest(),
        })
        return version

    def latest(self) -> dict:
        if not self.versions:
            raise ValueError("no version submitted")
        return self.versions[-1]


@dataclass
class Round:
    """Why: Round正常完了（必須レビュー全提出＋改訂版提出または理由記録付き
    改訂不要判断）と未完了終了を区別する。未提出を提出扱いしない。"""

    round_id: str
    deliverable_id: str
    required_reviewers: list[str]
    opinions: dict[str, dict] = field(default_factory=dict)
    revision_version: int | None = None
    no_revision_reason: str | None = None
    ended_incomplete_reason: str | None = None

    def submit_opinion(self, member_id: str, opinion: str) -> None:
        if member_id not in self.required_reviewers:
            raise ValueError("not a required reviewer")
        if member_id in self.opinions:
            # Why: 初期見解は不変Version。追加コメントは別Messageとして扱う。
            raise ValueError("initial opinion is immutable; use a new message")
        if not opinion.strip():
            raise ValueError("opinion required")
        self.opinions[member_id] = {"opinion": opinion, "sha256": _hash_obj(opinion)}

    @property
    def all_required_submitted(self) -> bool:
        return all(m in self.opinions for m in self.required_reviewers)

    @property
    def is_complete(self) -> bool:
        # Why: 必須未提出＋改訂不要は正常完了ではなく未完了終了。
        return self.all_required_submitted and (
            self.revision_version is not None or bool(self.no_revision_reason)
        )

    def end_incomplete(self, reason: str) -> None:
        if not reason.strip():
            raise ValueError("reason required")
        if self.is_complete:
            raise ValueError("round already complete")
        self.ended_incomplete_reason = reason


class ModelSlot:
    """単一モデル順次ロード・実行・解放の模擬。

    Why: スマホ内では複数モデル同時常駐ではなく順次実行が第一候補。
    同時に1つだけロードされていること、解放失敗時に次を起動しないこと、
    切替回数を記録できることを、実モデルなしで契約として検証する。
    実RAM・ロード時間・発熱は証明しない。
    """

    def __init__(self) -> None:
        self.loaded_model: str | None = None
        self.load_count = 0
        self.unload_count = 0
        self.fail_next_unload = False

    def load(self, model_id: str) -> None:
        if self.loaded_model is not None:
            raise ValueError(f"model already loaded: {self.loaded_model}")
        self.loaded_model = model_id
        self.load_count += 1

    def unload(self) -> None:
        if self.loaded_model is None:
            raise ValueError("no model loaded")
        if self.fail_next_unload:
            self.fail_next_unload = False
            # Why: 解放失敗を成功扱いせず、ロード状態を保持して次起動を止める。
            raise RuntimeError("model unload failed (simulated)")
        self.loaded_model = None
        self.unload_count += 1


class Coordinator:
    """Pokke Core骨格。状態の正本はEventStoreのappend-onlyイベント。

    Why: アプリ終了・端末再起動後の復元はモデル内部状態ではなく
    Pokke側永続イベントから行う。Coordinatorを捨てて再構築しても
    Request/Work/Deliverable/Round/受入状態が戻ることを検証する。
    """

    def __init__(self, store: EventStore, clock=None) -> None:
        self.store = store
        # Why: 時刻源を注入可能にし、時刻変更・逆転を決定的に検証する。
        # 既定は端末UTC時刻であり、真正性・改ざん耐性は証明しない。
        self._clock = clock or (lambda: datetime.now(timezone.utc))
        self.members: dict[str, Member] = {}
        self.contexts: dict[str, MemberContext] = {}
        self.shared_workspace: dict[str, str] = {}
        self.requests: dict[str, dict] = {}
        self.works: dict[str, Work] = {}
        self.deliverables: dict[str, Deliverable] = {}
        self.rounds: dict[str, Round] = {}
        self.acceptances: dict[str, Acceptance] = {}
        self.messages: dict[str, dict] = {}
        self.trace: list[dict] = []
        self.model_slot = ModelSlot()
        self._event_seq = 0
        self._process_seq = 0
        self.used_action_ids: set[str] = set()
        self.snapshots: dict[str, dict] = {}
        self.deletion_requests: list[dict] = []
        self.tool_calls: list[dict] = []
        self.acceptance_records: list[dict] = []
        self._acceptance_seq = 0
        self.legacy_event_count = 0
        self.clock_regressions: list[dict] = []
        self._atomic_depth = 0
        self._pending_events: list[dict] | None = None
        self._halted = False

    # --- イベント記録 -------------------------------------------------
    def _emit(self, event_type: str, work_id: str | None, payload: dict,
              correlation_id: str, causation_event_id: str | None = None,
              source_kind: str | None = None, source_id: str | None = None,
              occurred_at: str | None = None) -> str:
        """Why: Traceに相関ID・因果ID・発生/記録時刻・主体・版を残し、
        判断根拠を追跡可能にする。CorrelationIdはRound識別子に再利用しない。
        主体の推定は自己申告の記録であり、真正性の証明ではない。"""
        if event_type not in EVENT_CATALOG:
            raise ValueError(f"event type not in catalog: {event_type}")
        missing = [k for k in EVENT_CATALOG[event_type][1] if k not in payload]
        if missing:
            raise ValueError(f"{event_type} missing required payload keys: {missing}")
        if source_kind is None:
            # Why: payloadの操作者項目から主体を明示する。by系は人間操作、
            # author/member_id系はエージェント、それ以外はシステム観測。
            if payload.get("by") or payload.get("human_by") or payload.get("resolved_by"):
                source_kind = "human"
                source_id = source_id or payload.get("by") or payload.get("human_by") or payload.get("resolved_by")
            elif payload.get("author") or payload.get("member_id"):
                source_kind = "agent"
                source_id = source_id or payload.get("author") or payload.get("member_id")
            else:
                source_kind, source_id = "system", source_id or "coordinator"
        recorded = self._clock()
        if recorded.tzinfo is None:
            raise ValueError("clock must return timezone-aware datetime")
        recorded_iso = recorded.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")
        self._event_seq += 1
        event_id = f"evt-{self._event_seq:06d}"
        body = dict(payload)
        body["correlation_id"] = correlation_id
        body["causation_event_id"] = causation_event_id
        body["occurred_at"] = occurred_at or recorded_iso
        body["recorded_at"] = recorded_iso
        body["source_kind"] = source_kind
        body["source_id"] = source_id
        body["schema_version"] = EVENT_SCHEMA_VERSION
        validate_event_envelope(body)
        event = {"event_id": event_id, "event_type": event_type,
                 "work_id": work_id, "payload": body}
        if self._atomic_depth > 0:
            self._pending_events.append(event)
        else:
            self.store.append(event_id, event_type, work_id, body)
        self.trace.append({"event_id": event_id, "event_type": event_type,
                           "work_id": work_id, "payload": body})
        return event_id

    # --- メンバー -----------------------------------------------------
    @_atomic
    def register_member(self, member: Member) -> None:
        # Why: 空IDは宛先・担当の照合を曖昧にし、復元時の再投入でも衝突する。
        if not member.member_id.strip():
            raise ValueError("member_id required")
        if member.member_id in self.members:
            raise ValueError("duplicate member")
        if not member.role.strip() or not member.runtime_id.strip() or not member.model_id.strip():
            raise ValueError("role/runtime/model required")
        self.members[member.member_id] = member
        self.contexts[member.member_id] = MemberContext(member_id=member.member_id)

    @_atomic
    def swap_model(self, member_id: str, new_model_id: str) -> None:
        """Why: モデル交換でMemberId・履歴・成果物が失われないことを検証する。"""
        member = self.members[member_id]
        if not new_model_id.strip():
            raise ValueError("model required")
        old = member.model_id
        member.model_id = new_model_id
        self._emit("MemberModelSwapped", None,
                   {"member_id": member_id, "old_model_id": old, "new_model_id": new_model_id},
                   correlation_id=member_id)

    @_atomic
    def add_private_history(self, member_id: str, text: str) -> None:
        """Why: Context本文の永続化範囲は未合意。実験モデルでは復元対象に
        含め、ハッシュだけでなく入力内容を事後照合できる範囲を明示する。"""
        if not text.strip():
            raise ValueError("history text required")
        self.contexts[member_id].private_history.append(text)
        self._emit("MemberHistoryAdded", None, {"member_id": member_id, "text": text},
                   correlation_id=member_id)

    @_atomic
    def share_workspace(self, key: str, value: str, shared_ref_for: list[str] | None = None) -> None:
        if not key.strip():
            raise ValueError("workspace key required")
        self.shared_workspace[key] = value
        for m in shared_ref_for or []:
            if m not in self.contexts:
                raise ValueError(f"unknown member {m}")
            if key not in self.contexts[m].shared_refs:
                self.contexts[m].shared_refs.append(key)
        self._emit("WorkspaceShared", None,
                   {"key": key, "value": value, "shared_ref_for": list(shared_ref_for or [])},
                   correlation_id=key)

    # --- 依頼・メッセージ ---------------------------------------------
    def _check_single_recipient(self, recipient: object) -> str:
        """Why: 1通1宛先。複数宛先を1通に詰める経路を作らず、一斉指示は
        broadcast例外として宛先ごとに分解する（governance.py、提案）。"""
        if not isinstance(recipient, str):
            raise ValueError("recipient must be a single member (1通1宛先); "
                             "use broadcast_instruction exception for multiple")
        if recipient not in self.members:
            raise ValueError("unknown recipient")
        return recipient

    @_atomic
    def create_request(self, request_id: str, message_id: str, recipient: str,
                       body: str) -> dict:
        """Why: 1通1宛先とMessageId冪等性。同一MessageIdの再送は
        二重依頼にせず、内容が違う再送は取り違えとして拒否する。"""
        self._check_single_recipient(recipient)
        if not request_id.strip() or not message_id.strip() or not body.strip():
            raise ValueError("request_id/message_id/body required")
        # Why: 同一request_idの別Messageによる上書きは履歴の取り違えになる。
        if request_id in self.requests and message_id not in self.messages:
            raise ValueError("duplicate request_id")
        existing = self.messages.get(message_id)
        if existing is not None:
            if existing["body"] != body or existing["recipient"] != recipient:
                raise ValueError("message_id reused with different content")
            return self.requests[existing["request_id"]]
        request = {"request_id": request_id, "recipient": recipient, "body": body,
                   "message_id": message_id}
        self.requests[request_id] = request
        self.messages[message_id] = {"request_id": request_id, "recipient": recipient,
                                     "body": body, "kind": "request"}
        self._emit("RequestCreated", None, dict(request), correlation_id=request_id)
        return request

    @_atomic
    def send_correction(self, message_id: str, original_message_id: str,
                        recipient: str, body: str) -> dict:
        """Why: 訂正は元Messageを参照する新規Message。受信だけで作業を
        自動中断・無効化しない（訂正確認と作業状態は独立軸）。"""
        self._check_single_recipient(recipient)
        if not message_id.strip() or not body.strip():
            raise ValueError("message_id/body required")
        if original_message_id not in self.messages:
            raise ValueError("original message not found")
        # Why: システム通知は人間表示専用で、依頼の訂正対象にしない。
        if self.messages[original_message_id].get("kind") == "system_notice":
            raise ValueError("system notice cannot be correction target")
        if message_id in self.messages:
            raise ValueError("duplicate message_id")
        msg = {"request_id": self.messages[original_message_id]["request_id"],
               "recipient": recipient, "body": body, "kind": "correction",
               "original_message_id": original_message_id}
        self.messages[message_id] = msg
        self._emit("CorrectionSent", None, dict(msg, message_id=message_id),
                   correlation_id=msg["request_id"])
        return msg

    @_atomic
    def send_system_notice(self, message_id: str, body: str, reason: str) -> dict:
        """システム通知（Message原則の例外、提案）。

        Why: 人間への表示専用とし、メンバー宛指示・依頼・承認・受入の
        代替にしない。理由必須。Work/Dispatchは自動発生しない。"""
        validate_message_exception("system_notice", reason=reason)
        if not message_id.strip() or not body.strip():
            raise ValueError("message_id/body required")
        if message_id in self.messages:
            raise ValueError("duplicate message_id")
        msg = {"request_id": None, "recipient": None, "body": body,
               "kind": "system_notice", "reason": reason}
        self.messages[message_id] = msg
        self._emit("SystemNoticeRecorded", None,
                   {"message_id": message_id, "body": body, "reason": reason},
                   correlation_id=message_id, source_kind="system",
                   source_id="coordinator")
        return msg

    @_atomic
    def send_broadcast_instruction(self, broadcast_id: str,
                                   recipients: list[str], body: str,
                                   reason: str) -> list[dict]:
        """一斉指示（Message原則の例外、提案）。

        Why: UI上1操作でも記録は宛先ごとに分解し、各Messageは1宛先を
        維持する。共通broadcast_idで関連を追跡する。Workは自動作成
        せず、受信だけで作業を開始・中断しない。"""
        validate_message_exception("broadcast_instruction", reason=reason)
        if not broadcast_id.strip() or not body.strip():
            raise ValueError("broadcast_id/body required")
        if not recipients:
            raise ValueError("broadcast recipients required")
        if len(set(recipients)) != len(recipients):
            raise ValueError("broadcast recipients must be unique")
        for recipient in recipients:
            self._check_single_recipient(recipient)
        if any(m.get("broadcast_id") == broadcast_id
               for m in self.messages.values()):
            raise ValueError("duplicate broadcast_id")
        sent = []
        for recipient in recipients:
            message_id = f"{broadcast_id}:{recipient}"
            if message_id in self.messages:
                raise ValueError("duplicate message_id")
            msg = {"request_id": None, "recipient": recipient, "body": body,
                   "kind": "broadcast_instruction", "broadcast_id": broadcast_id,
                   "reason": reason}
            self.messages[message_id] = msg
            self._emit("BroadcastInstructionRecorded", None,
                       {"broadcast_id": broadcast_id, "message_id": message_id,
                        "recipient": recipient, "body": body, "reason": reason},
                       correlation_id=broadcast_id)
            sent.append(dict(msg, message_id=message_id))
        return sent

    # --- Work・成果物 -------------------------------------------------
    @_atomic
    def create_work(self, work_id: str, assignee: str, instruction: str) -> Work:
        if not work_id.strip() or not instruction.strip():
            raise ValueError("work_id/instruction required")
        if assignee not in self.members:
            raise ValueError("unknown assignee")
        if work_id in self.works:
            raise ValueError("duplicate work")
        work = Work(work_id=work_id, assignee=assignee, instruction=instruction)
        self.works[work_id] = work
        self._emit("WorkCreated", work_id,
                   {"assignee": assignee, "instruction": instruction},
                   correlation_id=work_id)
        return work

    @_atomic
    def set_work_state(self, work_id: str, to: WorkState) -> None:
        work = self.works[work_id]
        work.transition(to)
        self._emit("WorkStateChanged", work_id, {"to": to.value},
                   correlation_id=work_id)

    @_atomic
    def submit_deliverable(self, deliverable_id: str, work_id: str,
                           author: str, content: str) -> int:
        """Why: 提出はWork完了・受入と分離する。Versionごとにハッシュを残す。"""
        if not deliverable_id.strip() or not content.strip():
            raise ValueError("deliverable_id/content required")
        if work_id not in self.works:
            raise ValueError("unknown work")
        if author not in self.members:
            raise ValueError("unknown author")
        deliverable = self.deliverables.get(deliverable_id)
        if deliverable is None:
            deliverable = Deliverable(deliverable_id, work_id, author)
            self.deliverables[deliverable_id] = deliverable
        if deliverable.work_id != work_id or deliverable.author != author:
            raise ValueError("deliverable work/author mismatch")
        version = deliverable.submit(content)
        self._emit("DeliverableSubmitted", work_id,
                   {"deliverable_id": deliverable_id, "author": author,
                    "version": version, "content": content,
                    "sha256": deliverable.latest()["sha256"]},
                   correlation_id=work_id)
        return version

    # --- Round・独立初期見解 ------------------------------------------
    @_atomic
    def start_round(self, round_id: str, deliverable_id: str,
                    required_reviewers: list[str]) -> Round:
        if deliverable_id not in self.deliverables:
            raise ValueError("unknown deliverable")
        if not required_reviewers:
            raise ValueError("required reviewers required")
        for m in required_reviewers:
            if m not in self.members:
                raise ValueError(f"unknown reviewer {m}")
        rnd = Round(round_id, deliverable_id, list(required_reviewers))
        self.rounds[round_id] = rnd
        self._emit("RoundStarted", self.deliverables[deliverable_id].work_id,
                   {"round_id": round_id, "deliverable_id": deliverable_id,
                    "required_reviewers": list(required_reviewers)},
                   correlation_id=round_id)
        return rnd

    def reviewer_snapshot(self, round_id: str, member_id: str) -> dict:
        """Why: 独立初期見解の入力に他者見解・提出状況・件数を含めない。
        自分の履歴と共有参照、対象成果物だけを渡し、スナップショット
        ハッシュをTraceに残して後から照合できるようにする。"""
        rnd = self.rounds[round_id]
        if member_id not in rnd.required_reviewers:
            raise ValueError("not a required reviewer")
        deliverable = self.deliverables[rnd.deliverable_id]
        snapshot = self.contexts[member_id].build_snapshot(self.shared_workspace)
        snapshot["deliverable"] = {
            "deliverable_id": rnd.deliverable_id,
            "version": deliverable.latest()["version"],
            "content": deliverable.latest()["content"],
        }
        snapshot["snapshot_sha256"] = _hash_obj(snapshot)
        return snapshot

    @_atomic
    def submit_opinion(self, round_id: str, member_id: str, opinion: str) -> None:
        rnd = self.rounds[round_id]
        snapshot = self.reviewer_snapshot(round_id, member_id)
        rnd.submit_opinion(member_id, opinion)
        self._emit("OpinionSubmitted", self.deliverables[rnd.deliverable_id].work_id,
                   {"round_id": round_id, "member_id": member_id, "opinion": opinion,
                    "snapshot_sha256": snapshot["snapshot_sha256"]},
                   correlation_id=round_id)

    @_atomic
    def complete_round_with_revision(self, round_id: str, content: str) -> int:
        rnd = self.rounds[round_id]
        if not rnd.all_required_submitted:
            raise ValueError("required opinions not all submitted")
        deliverable = self.deliverables[rnd.deliverable_id]
        version = self.submit_deliverable(rnd.deliverable_id, deliverable.work_id,
                                          deliverable.author, content)
        rnd.revision_version = version
        self._emit("RoundCompleted", deliverable.work_id,
                   {"round_id": round_id, "revision_version": version},
                   correlation_id=round_id)
        return version

    @_atomic
    def complete_round_no_revision(self, round_id: str, reason: str) -> None:
        rnd = self.rounds[round_id]
        if not rnd.all_required_submitted:
            raise ValueError("required opinions not all submitted")
        if not reason.strip():
            raise ValueError("no-revision reason required")
        rnd.no_revision_reason = reason
        self._emit("RoundCompleted",
                   self.deliverables[rnd.deliverable_id].work_id,
                   {"round_id": round_id, "no_revision_reason": reason},
                   correlation_id=round_id)

    # --- 順次実行（Fake Runtime） --------------------------------------
    @_atomic
    def run_member_sequentially(self, member_id: str, runtime: FakeRuntime,
                                case: dict, forbidden_fragments: list[str],
                                prior_conclusion: str | None = None) -> dict:
        """Why: モデルを1つずつロード・実行・解放し、入力スナップショット
        ハッシュ・モデル・ProcessRunId・結果をTraceに残す。漏えい検出時は
        Dispatch前に止める。Fake応答は独立性の証拠にならない。"""
        member = self.members[member_id]
        snapshot = self.contexts[member_id].build_snapshot(self.shared_workspace)
        leaks = detect_leak_normalized(snapshot, forbidden_fragments)
        if leaks:
            raise ValueError(f"leak detected before dispatch: {leaks}")
        self._process_seq += 1
        process_run_id = f"proc-{self._process_seq:06d}"
        self.model_slot.load(member.model_id)
        try:
            result = runtime.review(case, prior_conclusion=prior_conclusion)
        finally:
            # Why: 実行例外時も解放を試み、解放失敗は握り潰さない。
            self.model_slot.unload()
        record = {
            "member_id": member_id, "model_id": member.model_id,
            "runtime_id": member.runtime_id, "process_run_id": process_run_id,
            "snapshot_sha256": _hash_obj(snapshot), "result": result,
        }
        self._emit("MemberRunCompleted", None, dict(record),
                   correlation_id=process_run_id)
        return record


    # --- 人間介入・Dispatch（永続化） ----------------------------------
    @_atomic
    def request_stop(self, work_id: str, by: str) -> None:
        """Why: 停止要求は確認・中断判断と分離し、要求者と共に永続化する。"""
        if not by.strip(): raise ValueError("requester required")
        self.works[work_id].request_stop()
        self._emit("StopRequested", work_id, {"by": by}, correlation_id=work_id)

    @_atomic
    def confirm_stop(self, work_id: str, by: str) -> None:
        if not by.strip(): raise ValueError("confirmer required")
        self.works[work_id].confirm_stop()
        self._emit("StopConfirmed", work_id, {"by": by}, correlation_id=work_id)

    @_atomic
    def approve_work(self, work_id: str, by: str) -> None:
        self.works[work_id].approve(by)
        self._emit("WorkApproved", work_id, {"by": by}, correlation_id=work_id)

    def grant_tool_approval(self, work_id: str, gate: PolicyGate,
                            approval_id: str, tool: str, args: dict,
                            approved_by: str, ttl_ticks: int):
        """Persist a target-bound approval before it can be used for dispatch."""
        if self._halted:
            raise RuntimeError("Coordinator halted; reconstruct from EventStore")
        work = self.works[work_id]
        instruction_hash = _hash_obj({
            "instruction": work.instruction,
            "instruction_version": work.instruction_version})
        approval = gate.approve(approval_id, tool, args, approved_by,
                                ttl_ticks, instruction_hash=instruction_hash)
        try:
            self._persist_tool_approval(work_id, approval)
        except Exception:
            if not self._halted:
                gate.approvals.pop(approval_id, None)
            raise
        return approval

    @_atomic
    def _persist_tool_approval(self, work_id: str, approval) -> None:
        self._emit("ApprovalGranted", work_id, {
            "approval_id": approval.approval_id,
            "tool": approval.tool,
            "args_hash": approval.bound_args_hash,
            "approved_by": approval.approved_by,
            "expires_at_tick": approval.expires_at_tick,
            "instruction_hash": approval.instruction_hash,
        }, correlation_id=approval.approval_id,
           source_kind="human", source_id=approval.approved_by)

    @_atomic
    def reject_work(self, work_id: str, by: str, reason: str) -> None:
        self.works[work_id].reject(by, reason)
        self._emit("WorkRejected", work_id, {"by": by, "reason": reason}, correlation_id=work_id)

    @_atomic
    def change_instruction(self, work_id: str, instruction: str, by: str) -> int:
        version = self.works[work_id].change_instruction(instruction, by)
        self._emit("InstructionChanged", work_id,
                   {"instruction": instruction, "by": by, "instruction_version": version},
                   correlation_id=work_id)
        return version

    @_atomic
    def begin_dispatch(self, work_id: str, action_id: str) -> None:
        """Why: ActionId一意性はWork単体では担保できず、Coordinator全体で
        管理する。再利用は解消後も含め永久に拒否する。Dispatch前記録。"""
        if action_id in self.used_action_ids:
            raise ValueError("action_id already used")
        self.works[work_id].begin_dispatch(action_id)
        self.used_action_ids.add(action_id)
        self._emit("DispatchStarted", work_id, {"action_id": action_id}, correlation_id=work_id)

    @_atomic
    def mark_dispatch_unknown(self, work_id: str) -> None:
        work = self.works[work_id]; work.mark_dispatch_unknown()
        self._emit("DispatchUnknown", work_id, {"action_id": work.action_id}, correlation_id=work_id)

    @_atomic
    def mark_dispatch_result(self, work_id: str, succeeded: bool) -> None:
        work = self.works[work_id]; action_id = work.action_id
        work.mark_dispatch_result(succeeded)
        self._emit("DispatchResult", work_id, {"action_id": action_id, "succeeded": succeeded}, correlation_id=work_id)

    @_atomic
    def resolve_unknown(self, work_id: str, outcome: str, evidence: str, resolved_by: str) -> None:
        work = self.works[work_id]; action_id = work.action_id
        work.resolve_unknown(outcome, evidence, resolved_by)
        self._emit("DispatchUnknownResolved", work_id,
                   {"action_id": action_id, "outcome": outcome, "evidence": evidence, "resolved_by": resolved_by},
                   correlation_id=work_id)

    # --- ツール呼び出し・クラッシュ復旧・スナップショット・削除 ---------
    @_atomic
    def _begin_tool_dispatch(self, work_id: str, action_id: str, tool: str,
                             args: dict, gate: PolicyGate,
                             approval_id: str | None) -> tuple[dict, dict]:
        """Commit Intent, Approval consumption, DispatchStarted and dispatch detail together."""
        if action_id in self.used_action_ids:
            raise ValueError("action_id already used")
        if work_id not in self.works:
            raise ValueError("unknown work")
        work = self.works[work_id]
        instruction_hash = _hash_obj({
            "instruction": work.instruction,
            "instruction_version": work.instruction_version})
        authorization = gate.authorize(
            tool, args, approval_id, instruction_hash=instruction_hash)
        work.begin_dispatch(action_id)
        self.used_action_ids.add(action_id)
        record = {"work_id": work_id, "action_id": action_id, "tool": tool,
                  "args_hash": authorization["args_hash"],
                  "side_effect": authorization["side_effect"],
                  "approval_id": authorization["approval_id"],
                  "instruction_version": work.instruction_version,
                  "instruction_hash": instruction_hash}
        self._emit("ActionRequested", work_id, {
            "action_id": action_id, "tool": tool,
            "args_hash": authorization["args_hash"],
            "instruction_version": work.instruction_version,
            "instruction_hash": instruction_hash,
        }, correlation_id=action_id)
        if authorization["approval_id"] is not None:
            self._emit("ApprovalConsumed", work_id, {
                "approval_id": authorization["approval_id"],
                "action_id": action_id, "tool": tool,
                "args_hash": authorization["args_hash"],
                "instruction_hash": instruction_hash,
            }, correlation_id=action_id)
        self._emit("DispatchStarted", work_id, {
            "action_id": action_id, "tool": tool,
            "args_hash": authorization["args_hash"],
            "instruction_version": work.instruction_version,
            "instruction_hash": instruction_hash,
            "approval_id": authorization["approval_id"],
        }, correlation_id=action_id)
        self._emit("ToolCallDispatched", work_id, dict(record),
                   correlation_id=action_id)
        return authorization, record

    @_atomic
    def _record_tool_outcome(self, work_id: str, record: dict) -> None:
        work = self.works[work_id]
        action_id = record["action_id"]
        if record["outcome"] == "unknown":
            work.mark_dispatch_unknown()
            self._emit("DispatchUnknown", work_id, {
                "action_id": action_id,
                "unknown_kind": record.get("unknown_kind", UnknownKind.SIDE_EFFECT.value),
                "reason": record.get("detail", "executor outcome unknown"),
            }, correlation_id=action_id)
        else:
            work.mark_dispatch_result(succeeded=record["outcome"] == "succeeded")
            self._emit("DispatchResult", work_id, {
                "action_id": action_id,
                "succeeded": record["outcome"] == "succeeded",
            }, correlation_id=action_id)
        self.tool_calls.append(dict(record))
        self._emit("ToolCallOutcome", work_id, dict(record),
                   correlation_id=action_id)

    def dispatch_tool_call(self, work_id: str, action_id: str, tool: str,
                           args: dict, gate: PolicyGate, executor,
                           approval_id: str | None = None) -> dict:
        """Persist approval/intent/dispatch before calling Executor outside the transaction."""
        if self._halted:
            raise RuntimeError("Coordinator halted; reconstruct from EventStore")
        approval = gate.approvals.get(approval_id) if approval_id else None
        was_consumed = approval.consumed if approval is not None else None
        try:
            authorization, record = self._begin_tool_dispatch(
                work_id, action_id, tool, args, gate, approval_id)
        except Exception:
            # A known pre-commit failure may restore the in-memory approval.
            # CommitUnknown halts the Coordinator; leave it consumed conservatively.
            if approval is not None and not self._halted:
                approval.consumed = was_consumed
            raise

        try:
            output = executor(args)
        except DeterministicReject as exc:
            record.update({"outcome": "failed", "detail": str(exc)})
        except AmbiguousOutcome as exc:
            record.update({"outcome": "unknown",
                           "unknown_kind": UnknownKind.SIDE_EFFECT.value,
                           "detail": str(exc), "auto_retry_allowed": False})
        except Exception as exc:
            # An unclassified exception is not proof of non-execution.
            record.update({"outcome": "unknown",
                           "unknown_kind": UnknownKind.SIDE_EFFECT.value,
                           "detail": f"{type(exc).__name__}: {exc}",
                           "auto_retry_allowed": False})
        else:
            record.update({"outcome": "succeeded", "output": output})

        try:
            self._record_tool_outcome(work_id, record)
        except Exception:
            # The external call may already have happened. Keep DispatchStarted durable,
            # halt this Coordinator and require reconstruction; never redispatch.
            self._halted = True
            raise
        return record


    @_atomic
    def recover_inflight_dispatches(self, recovered_by: str) -> list[str]:
        """Why: Dispatch開始Commit後・外部実行確認前にクラッシュした場合、
        再起動時にdispatch_startedのまま残る。実行されたか分からないため
        Unknownへ移し人間照合キューに入れる。自動再試行はしない。
        冪等: 二回目の呼び出しでは新規に移すものが無い（提案）。"""
        if not recovered_by.strip():
            raise ValueError("recoverer required")
        recovered = []
        for work_id, work in list(self.works.items()):
            if work.dispatch_state is DispatchState.DISPATCH_STARTED:
                action_id = work.action_id
                work.mark_dispatch_unknown()
                self._emit("DispatchUnknown", work_id,
                           {"action_id": action_id, "reason": "crash_recovery",
                            "recovered_by": recovered_by,
                            "unknown_kind": UnknownKind.SIDE_EFFECT.value},
                           correlation_id=work_id)
                recovered.append(work_id)
        return recovered

    def unknown_queue(self) -> list[dict]:
        """Why: Unknownを通常状態に埋もれさせず、人間照合待ちとして
        一覧できるようにする（Unknown可視化の後付け禁止）。"""
        return [{"work_id": w.work_id, "action_id": w.action_id,
                 "assignee": w.assignee}
                for w in self.works.values()
                if w.dispatch_state is DispatchState.UNKNOWN]

    @_atomic
    def record_context_snapshot(self, snapshot_id: str, member_id: str,
                                persist_body: bool) -> dict:
        """Why: Context本文を永続化しない場合、ハッシュだけでは入力内容を
        事後検証できない。再現可能かどうかを明示して記録し、検証できない
        ものを検証済みと主張しない（提案）。"""
        if snapshot_id in self.snapshots:
            raise ValueError("duplicate snapshot_id")
        snapshot = self.contexts[member_id].build_snapshot(self.shared_workspace)
        record = {"snapshot_id": snapshot_id, "member_id": member_id,
                  "snapshot_sha256": _hash_obj(snapshot),
                  "body_persisted": persist_body,
                  "reproducible": persist_body,
                  "body": snapshot if persist_body else None}
        self.snapshots[snapshot_id] = record
        self._emit("ContextSnapshotRecorded", None, dict(record),
                   correlation_id=snapshot_id)
        return record

    def verify_snapshot(self, snapshot_id: str) -> dict:
        """Why: 本文永続化済みスナップショットだけ内容照合でき、未永続化は
        照合不能として返す。検出ゼロ＝漏えいゼロとは主張しない。"""
        record = self.snapshots[snapshot_id]
        if not record["body_persisted"]:
            return {"verifiable": False, "reason": "body not persisted; hash only"}
        return {"verifiable": True,
                "hash_matches": _hash_obj(record["body"]) == record["snapshot_sha256"]}

    @_atomic
    def request_deletion(self, target_kind: str, target_id: str,
                         by: str, reason: str) -> dict:
        """Why: append-onlyと削除要求は衝突する。履歴を黙って書き換えず、
        削除要求自体をイベントとして残し、エクスポート時に本文を伏せる
        方式を実験モデルとして検証する。完全削除の証明ではない（提案）。"""
        if target_kind not in ("deliverable", "history", "message"):
            raise ValueError("unknown deletion target kind")
        if not by.strip() or not reason.strip():
            raise ValueError("requester and reason required")
        record = {"target_kind": target_kind, "target_id": target_id,
                  "by": by, "reason": reason}
        self.deletion_requests.append(record)
        self._emit("DeletionRequested", None, dict(record), correlation_id=target_id)
        return record

    def export_redacted_manifest(self) -> dict:
        """Why: 削除対象の本文を伏せたマニフェストを出し、ハッシュだけ残す。
        元Storeはappend-onlyのまま変更しない。"""
        tombstoned = {d["target_id"] for d in self.deletion_requests}
        manifest = self.export_manifest()
        for entry in manifest["entries"]:
            payload = entry["payload"]
            target = payload.get("deliverable_id") or payload.get("message_id")
            if target in tombstoned and "content" in payload:
                payload["content"] = None
                payload["redacted"] = True
            if payload.get("member_id") in tombstoned and "text" in payload:
                payload["text"] = None
                payload["redacted"] = True
            entry["sha256"] = _hash_obj([entry["seq"], entry["event_id"],
                                          entry["event_type"], entry["work_id"], payload])
        manifest["manifest_sha256"] = _hash_obj(manifest["entries"])
        manifest["redacted_targets"] = sorted(tombstoned)
        return manifest

    def export_signed_manifest(self, key: bytes) -> dict:
        """Why: 鍵なしハッシュは再計算型改ざんを検出できない。HMAC署名で
        改ざん検出範囲を広げる実験。鍵管理自体は未検証で含めない。"""
        if not key:
            raise ValueError("signing key required")
        manifest = self.export_manifest()
        mac = hmac.new(key, manifest["manifest_sha256"].encode(), hashlib.sha256)
        manifest["signature_hmac_sha256"] = mac.hexdigest()
        return manifest

    @classmethod
    def import_signed_manifest(cls, manifest: dict, members: list[Member],
                               key: bytes) -> "Coordinator":
        """Why: 署名検証を通らないマニフェストは取り込まない。鍵が違う・
        署名欠落・本文改ざん（ハッシュ再計算含む）を拒否する。"""
        signature = manifest.get("signature_hmac_sha256") if isinstance(manifest, dict) else None
        if not signature:
            raise ValueError("signed manifest requires signature")
        unsigned = {k: v for k, v in manifest.items() if k != "signature_hmac_sha256"}
        # Why: 本文改ざん後にmanifest_sha256だけ再計算されても、署名は
        # 元の値に束縛されているため不一致になる。まず内部整合も検証する。
        entries = unsigned.get("entries")
        if not isinstance(entries, list) or unsigned.get("manifest_sha256") != _hash_obj(entries):
            raise ValueError("manifest hash mismatch")
        expect = hmac.new(key, unsigned["manifest_sha256"].encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expect, signature):
            raise ValueError("manifest signature mismatch")
        return cls.import_manifest(unsigned, members)

    def export_manifest(self) -> dict:
        """Why: バックアップは件数・連番・内容ハッシュ付きマニフェストとし、
        改ざん・欠落を復元前に検出する。署名鍵管理は未検証で含めない。"""
        events = self.store.load()
        entries = [{"seq": e["seq"], "event_id": e["event_id"], "event_type": e["event_type"],
                    "work_id": e["work_id"], "payload": e["payload"],
                    "sha256": _hash_obj([e["seq"], e["event_id"], e["event_type"], e["work_id"], e["payload"]])}
                   for e in events]
        return {"format": "pokke-thr0007-manifest-v1", "count": len(entries),
                "entries": entries, "manifest_sha256": _hash_obj(entries)}

    @classmethod
    def import_manifest(cls, manifest: dict, members: list[Member]) -> "Coordinator":
        """Why: マニフェスト検証（形式・件数・連番・ハッシュ・重複）を
        全て通った場合のみ新規Storeへ取り込む。部分取り込みしない。"""
        if not isinstance(manifest, dict):
            raise ValueError("manifest must be an object")
        if manifest.get("format") != "pokke-thr0007-manifest-v1":
            raise ValueError("unknown manifest format")
        entries = manifest.get("entries")
        count = manifest.get("count")
        # Why: count=True等の型すり抜けを拒否する（PR-06）。
        if not isinstance(entries, list) or type(count) is not int or count != len(entries):
            raise ValueError("manifest count mismatch")
        if manifest.get("manifest_sha256") != _hash_obj(entries):
            raise ValueError("manifest hash mismatch")
        seen = set()
        for i, e in enumerate(entries, start=1):
            # Why: 必須キー欠落をKeyErrorでなく検証エラーとして拒否する（PR-06）。
            if not isinstance(e, dict) or not {"seq","event_id","event_type","work_id","payload","sha256"} <= set(e):
                raise ValueError("manifest entry missing required keys")
            if type(e["seq"]) is not int or not isinstance(e["event_id"], str) or not e["event_id"].strip():
                raise ValueError("manifest entry seq/event_id invalid")
            if not isinstance(e["event_type"], str) or not e["event_type"].strip():
                raise ValueError("manifest entry event_type invalid")
            if e["work_id"] is not None and not isinstance(e["work_id"], str):
                raise ValueError("manifest entry work_id invalid")
            if not isinstance(e["payload"], dict):
                raise ValueError("manifest entry payload must be an object")
            if e.get("seq") != i: raise ValueError("manifest sequence gap")
            if e.get("event_id") in seen: raise ValueError("duplicate event_id in manifest")
            seen.add(e.get("event_id"))
            expect = _hash_obj([e["seq"], e["event_id"], e["event_type"], e["work_id"], e["payload"]])
            if e.get("sha256") != expect: raise ValueError("entry hash mismatch")
        store = EventStore()
        for e in entries:
            store.append(e["event_id"], e["event_type"], e["work_id"], e["payload"])
        return cls.reconstruct(store, members)

    # --- 検証・受入 -----------------------------------------------------
    @staticmethod
    def _validate_acceptance_record(records: list[dict], new: dict) -> None:
        """受入置換連鎖の整合性（提案・未合意）。

        Why: 初回確認／再確認置換／追加確認を区別し、置換は旧判断を
        消さずに連鎖として残す。分岐・循環・別Versionへの置換・
        既に置換済み判断の再置換を拒否し、有効判断の導出を一意にする。
        追加確認は置換ではなく、参照先が後で置換されても履歴として残る。
        """
        kind = new.get("judgment_kind")
        if kind not in ("initial", "recheck_replacement", "additional"):
            raise ValueError(f"invalid judgment_kind: {kind!r}")
        if new.get("human_decision") not in ("accepted", "rejected"):
            raise ValueError("human_decision must be accepted/rejected")
        if not isinstance(new.get("human_by"), str) or not new["human_by"].strip():
            raise ValueError("human_by required")
        if new["human_decision"] == "accepted" and not (new.get("format_ok") and new.get("content_ok")):
            raise ValueError("accepted requires format and content verification")
        if any(r["acceptance_id"] == new["acceptance_id"] for r in records):
            raise ValueError("duplicate acceptance_id")
        by_id = {r["acceptance_id"]: r for r in records}
        same = [r for r in records if r["deliverable_id"] == new["deliverable_id"]
                and r["version"] == new["version"]]
        if kind == "initial":
            if new.get("replaces_acceptance_id") or new.get("references_acceptance_id"):
                raise ValueError("initial acceptance must not replace/reference")
            if any(r["judgment_kind"] in ("initial", "recheck_replacement") for r in same):
                raise ValueError("initial acceptance already exists for this version; use recheck_replacement")
        elif kind == "recheck_replacement":
            target_id = new.get("replaces_acceptance_id")
            if not target_id or target_id not in by_id:
                raise ValueError("recheck_replacement requires existing replaces_acceptance_id")
            target = by_id[target_id]
            if target["deliverable_id"] != new["deliverable_id"] or target["version"] != new["version"]:
                raise ValueError("replacement target must be same deliverable and version")
            if target["judgment_kind"] == "additional":
                raise ValueError("additional confirmation cannot be replaced; replace the effective judgment")
            if any(r.get("replaces_acceptance_id") == target_id for r in records):
                raise ValueError("acceptance already replaced (branching not allowed)")
            if not (new.get("reason") or "").strip():
                raise ValueError("recheck_replacement requires reason")
        else:  # additional
            ref_id = new.get("references_acceptance_id")
            if new.get("replaces_acceptance_id"):
                raise ValueError("additional must not replace")
            if not ref_id or ref_id not in by_id:
                raise ValueError("additional requires existing references_acceptance_id")
            target = by_id[ref_id]
            if target["deliverable_id"] != new["deliverable_id"] or target["version"] != new["version"]:
                raise ValueError("additional target must be same deliverable and version")
            if not (new.get("reason") or "").strip():
                raise ValueError("additional requires reason")

    def effective_acceptance(self, deliverable_id: str, version: int | None = None) -> dict | None:
        """有効受入判断の導出（提案）。

        Why: 置換連鎖の先頭（未置換のinitial/recheck）が有効判断。
        追加確認は有効判断を変えず、判断が食い違う場合はconflictとして
        可視化する。参照先が置換済みの追加確認も消さず明示する。
        """
        records = [r for r in self.acceptance_records if r["deliverable_id"] == deliverable_id
                   and (version is None or r["version"] == version)]
        if not records:
            return None
        replaced = {r["replaces_acceptance_id"] for r in records if r.get("replaces_acceptance_id")}
        heads = [r for r in records if r["judgment_kind"] in ("initial", "recheck_replacement")
                 and r["acceptance_id"] not in replaced]
        if not heads:
            return None
        head = heads[-1]
        additionals = [r for r in records if r["judgment_kind"] == "additional"]
        return {
            "acceptance_id": head["acceptance_id"], "version": head["version"],
            "human_decision": head["human_decision"], "human_by": head["human_by"],
            "judgment_kind": head["judgment_kind"],
            "chain_length": 1 + sum(1 for r in records if r["judgment_kind"] == "recheck_replacement"
                                    and r["version"] == head["version"]),
            "additional_count": len(additionals),
            "additional_conflict": any(r["human_decision"] != head["human_decision"] for r in additionals),
            "additional_references_superseded": any(
                r.get("references_acceptance_id") in replaced for r in additionals),
        }

    @_atomic
    def record_acceptance(self, deliverable_id: str, version: int, *,
                          judgment_kind: str, human_decision: str, human_by: str,
                          format_ok: bool, content_ok: bool, reason: str | None = None,
                          replaces_acceptance_id: str | None = None,
                          references_acceptance_id: str | None = None,
                          acceptance_id: str | None = None) -> dict:
        """Why: 受入判断をVersion指定・種別付きで記録し、旧判断を上書きしない。"""
        deliverable = self.deliverables[deliverable_id]
        if version not in [v["version"] for v in deliverable.versions]:
            raise ValueError("acceptance version not found")
        self._acceptance_seq += 1
        record = {
            "acceptance_id": acceptance_id or f"acc-{self._acceptance_seq:06d}",
            "deliverable_id": deliverable_id, "version": version,
            "judgment_kind": judgment_kind, "human_decision": human_decision,
            "human_by": human_by, "format_ok": bool(format_ok),
            "content_ok": bool(content_ok), "reason": reason,
            "replaces_acceptance_id": replaces_acceptance_id,
            "references_acceptance_id": references_acceptance_id,
        }
        self._validate_acceptance_record(self.acceptance_records, record)
        self.acceptance_records.append(record)
        self.acceptances[deliverable_id] = Acceptance(
            format_ok=record["format_ok"], content_ok=record["content_ok"],
            human_decision=human_decision, human_by=human_by,
            human_reason=reason)
        self._emit("AcceptanceRecorded", deliverable.work_id, dict(record),
                   correlation_id=deliverable.work_id)
        return dict(record)

    def approval_acceptance_status(self, work_id: str,
                                   deliverable_id: str | None = None) -> dict:
        """ApprovalとAcceptanceの分離表示（混同防止、提案）。

        Why: Work承認（進めてよいか）・ツール承認（副作用実行可否）・
        成果物受入（Versionの人間判断）は別物であり、どれか1つの
        成立を他方の成立として表示・推論しない。"""
        work = self.works[work_id]
        effective = (self.effective_acceptance(deliverable_id)
                     if deliverable_id else None)
        return {
            "work_approval_state": work.approval_state,
            "work_approval_by": work.approval_by,
            "tool_approval": "separate PolicyGate approval; not shown as acceptance",
            "effective_acceptance": effective,
            "approval_implies_acceptance": False,
            "acceptance_implies_approval": False,
        }

    @_atomic
    def verify_and_accept(self, deliverable_id: str, required_fragments: list[str],
                          human_by: str, *, judgment_kind: str = "initial",
                          reason: str | None = None,
                          replaces_acceptance_id: str | None = None,
                          references_acceptance_id: str | None = None) -> Acceptance:
        """Why: 形式検証（ハッシュ）・内容検証・人間受入を分離し、
        AI自己申告だけで受入済みにしない。再確認・追加確認も同じ経路で
        種別と連鎖参照を付けて記録する。"""
        deliverable = self.deliverables[deliverable_id]
        latest = deliverable.latest()
        fmt = verify_deliverable(latest["content"], latest["sha256"])
        probe = Acceptance(format_ok=fmt["format_ok"])
        probe.verify_content(latest["content"], required_fragments)
        # Why: 形式・内容が揃わない場合は受入記録自体を作らない（Fail Closed）。
        probe.human_accept(human_by)
        self.record_acceptance(
            deliverable_id, latest["version"], judgment_kind=judgment_kind,
            human_decision="accepted", human_by=human_by,
            format_ok=probe.format_ok, content_ok=probe.content_ok,
            reason=reason, replaces_acceptance_id=replaces_acceptance_id,
            references_acceptance_id=references_acceptance_id)
        return self.acceptances[deliverable_id]

    # --- 復元 -----------------------------------------------------------
    @classmethod
    def reconstruct(cls, store: EventStore, members: list[Member]) -> "Coordinator":
        """Why: アプリ終了を模し、新しいCoordinatorが永続イベントだけから
        Request/Work/Deliverable/Round/受入を再構成できるか検証する。
        メンバー登録は設定として再投入する（履歴はイベント側が正本）。"""
        coord = cls(store)
        for member in members:
            coord.register_member(Member(member.member_id, member.role,
                                         member.runtime_id, member.model_id))
        known = set(EVENT_CATALOG)
        def req(payload, keys, etype):
            # Why: 復元時の必須項目欠落をKeyErrorでなく整合性異常として拒否（PR-01）。
            missing = [k for k in keys if k not in payload]
            if missing:
                raise ValueError(f"{etype} missing required payload keys: {missing}")
        def work_of(event):
            if event["work_id"] not in coord.works:
                raise ValueError(f"{event['event_type']} for unknown work {event['work_id']}")
            return coord.works[event["work_id"]]
        for event in store.load():
            payload = event["payload"]
            etype = event["event_type"]
            if not isinstance(payload, dict):
                raise ValueError(f"{etype} payload must be an object")
            # Why: 未知イベント型と未知SchemaVersionを区別して拒否する。
            # 前者は意味不明で変換不能、後者は既知型ならupcast候補に
            # なり得る（governance.classify_restore_anomaly、提案）。
            # どちらも黙殺せず、部分状態を正常として返さない（PR-07）。
            raw_version = payload.get("schema_version", 0)
            anomaly = classify_restore_anomaly(etype, raw_version, known)
            if anomaly["action"] == "reject":
                raise ValueError(
                    f"restore rejected: {anomaly['classification']} "
                    f"(event_type={etype}, schema_version={raw_version!r}, "
                    f"upcast_candidate={anomaly['upcast_candidate']})")
            # Why: 封筒検証（時刻・主体・版）。legacy v0は件数を数えて区別し、
            # 部分封筒・未知将来版は拒否する。時刻逆転は順序権威がseqのため
            # 拒否せず、clock_regressionsとして可視化する。
            if validate_event_envelope(payload) == 0:
                coord.legacy_event_count += 1
            elif coord.trace and coord.trace[-1]["payload"].get("recorded_at") \
                    and payload["recorded_at"] < coord.trace[-1]["payload"]["recorded_at"]:
                coord.clock_regressions.append({
                    "event_id": event["event_id"],
                    "previous_recorded_at": coord.trace[-1]["payload"]["recorded_at"],
                    "recorded_at": payload["recorded_at"]})
            req(payload, EVENT_CATALOG[etype][1], etype)
            coord._event_seq = max(coord._event_seq, event["seq"])
            if etype == "RequestCreated":
                req(payload, ("request_id","recipient","body","message_id"), etype)
                if payload["message_id"] in coord.messages or payload["request_id"] in coord.requests:
                    raise ValueError("duplicate request/message in events")
                coord.requests[payload["request_id"]] = {
                    k: payload[k] for k in ("request_id", "recipient", "body", "message_id")}
                coord.messages[payload["message_id"]] = {
                    "request_id": payload["request_id"], "recipient": payload["recipient"],
                    "body": payload["body"], "kind": "request"}
            elif etype == "CorrectionSent":
                req(payload, ("message_id","original_message_id","recipient","body","request_id"), etype)
                if payload["original_message_id"] not in coord.messages:
                    raise ValueError("correction for unknown original message")
                if payload["message_id"] in coord.messages:
                    raise ValueError("duplicate correction message_id")
                coord.messages[payload["message_id"]] = {
                    "request_id": payload["request_id"], "recipient": payload["recipient"],
                    "body": payload["body"], "kind": "correction",
                    "original_message_id": payload["original_message_id"]}
            elif etype == "MemberModelSwapped":
                req(payload, ("member_id","new_model_id"), etype)
                if payload["member_id"] not in coord.members:
                    raise ValueError("model swap for unknown member")
                coord.members[payload["member_id"]].model_id = payload["new_model_id"]
            elif etype == "MemberHistoryAdded":
                req(payload, ("member_id","text"), etype)
                if payload["member_id"] not in coord.contexts:
                    raise ValueError("history for unknown member")
                coord.contexts[payload["member_id"]].private_history.append(payload["text"])
            elif etype == "WorkspaceShared":
                req(payload, ("key","value"), etype)
                coord.shared_workspace[payload["key"]] = payload["value"]
                for m in payload.get("shared_ref_for") or []:
                    if m not in coord.contexts:
                        raise ValueError("workspace share for unknown member")
                    if payload["key"] not in coord.contexts[m].shared_refs:
                        coord.contexts[m].shared_refs.append(payload["key"])
            elif etype == "MemberRunCompleted":
                req(payload, ("member_id","model_id","runtime_id","process_run_id","snapshot_sha256","result"), etype)
                # Why: ProcessRunId連番も復元し、再起動後の再利用を防ぐ。
                try:
                    seq = int(str(payload["process_run_id"]).rsplit("-",1)[1])
                except Exception:
                    raise ValueError("invalid process_run_id in events")
                coord._process_seq = max(coord._process_seq, seq)
            elif etype == "WorkCreated":
                req(payload, ("assignee","instruction"), etype)
                if event["work_id"] in coord.works:
                    raise ValueError("duplicate work in events")
                coord.works[event["work_id"]] = Work(
                    work_id=event["work_id"], assignee=payload["assignee"],
                    instruction=payload["instruction"])
            elif etype == "WorkStateChanged":
                req(payload, ("to",), etype)
                # Why: 復元でも遷移検証を通し、completed->in_progress等を拒否（PR-01）。
                work_of(event).transition(WorkState(payload["to"]))
            elif etype == "DeliverableSubmitted":
                req(payload, ("deliverable_id","author","version","content","sha256"), etype)
                work_of(event)
                # Why: 内容とsha256の不一致を復元時に照合する（PR-05）。
                if hashlib.sha256(payload["content"].encode("utf-8")).hexdigest() != payload["sha256"]:
                    raise ValueError("deliverable content/sha256 mismatch in events")
                deliverable = coord.deliverables.get(payload["deliverable_id"])
                if deliverable is None:
                    deliverable = Deliverable(payload["deliverable_id"],
                                              event["work_id"], payload["author"])
                    coord.deliverables[payload["deliverable_id"]] = deliverable
                if deliverable.work_id != event["work_id"] or deliverable.author != payload["author"]:
                    raise ValueError("deliverable work/author mismatch in events")
                if payload["version"] != len(deliverable.versions) + 1:
                    raise ValueError("deliverable version gap or duplicate")
                deliverable.versions.append({
                    "version": payload["version"], "content": payload["content"],
                    "sha256": payload["sha256"]})
            elif etype == "RoundStarted":
                req(payload, ("round_id","deliverable_id","required_reviewers"), etype)
                if payload["round_id"] in coord.rounds:
                    raise ValueError("duplicate round in events")
                if payload["deliverable_id"] not in coord.deliverables:
                    raise ValueError("round for unknown deliverable")
                coord.rounds[payload["round_id"]] = Round(
                    payload["round_id"], payload["deliverable_id"],
                    list(payload["required_reviewers"]))
            elif etype == "OpinionSubmitted":
                req(payload, ("round_id","member_id","opinion"), etype)
                if payload["round_id"] not in coord.rounds:
                    raise ValueError("opinion for unknown round")
                # Why: 必須レビュアー・初期見解不変も復元時に検証する。
                coord.rounds[payload["round_id"]].submit_opinion(payload["member_id"], payload["opinion"])
            elif etype == "RoundCompleted":
                req(payload, ("round_id",), etype)
                if payload["round_id"] not in coord.rounds:
                    raise ValueError("completion for unknown round")
                rnd = coord.rounds[payload["round_id"]]
                if not rnd.all_required_submitted:
                    raise ValueError("round completed without all required opinions")
                if payload.get("revision_version") is None and not payload.get("no_revision_reason"):
                    raise ValueError("round completion requires revision or reason")
                rnd.revision_version = payload.get("revision_version")
                rnd.no_revision_reason = payload.get("no_revision_reason")
            elif etype == "StopRequested":
                req(payload, ("by",), etype); work_of(event).request_stop()
            elif etype == "StopConfirmed":
                req(payload, ("by",), etype); work_of(event).confirm_stop()
            elif etype == "WorkApproved":
                req(payload, ("by",), etype); work_of(event).approve(payload["by"])
            elif etype == "WorkRejected":
                req(payload, ("by","reason"), etype); work_of(event).reject(payload["by"], payload["reason"])
            elif etype == "InstructionChanged":
                req(payload, ("instruction","by","instruction_version"), etype)
                w = work_of(event)
                version = w.change_instruction(payload["instruction"], payload["by"])
                if version != payload["instruction_version"]:
                    raise ValueError("instruction version mismatch in events")
            elif etype == "ActionRequested":
                req(payload, ("action_id", "tool", "args_hash", "instruction_version", "instruction_hash"), etype)
                w = work_of(event)
                expected_hash = _hash_obj({"instruction": w.instruction,
                                           "instruction_version": w.instruction_version})
                if (payload["instruction_version"] != w.instruction_version or
                        payload["instruction_hash"] != expected_hash):
                    raise ValueError("ActionRequested instruction binding mismatch")
            elif etype == "ApprovalGranted":
                req(payload, ("approval_id", "tool", "args_hash", "approved_by",
                              "expires_at_tick", "instruction_hash"), etype)
                if type(payload["expires_at_tick"]) is not int:
                    raise ValueError("ApprovalGranted expires_at_tick must be int")
            elif etype == "ApprovalConsumed":
                req(payload, ("approval_id", "action_id", "tool", "args_hash",
                              "instruction_hash"), etype)
            elif etype == "DispatchStarted":
                req(payload, ("action_id",), etype)
                if payload["action_id"] in coord.used_action_ids:
                    raise ValueError("duplicate action_id in events")
                work_of(event).begin_dispatch(payload["action_id"])
                coord.used_action_ids.add(payload["action_id"])
            elif etype == "DispatchUnknown":
                req(payload, ("action_id",), etype)
                w = work_of(event)
                if w.action_id != payload["action_id"]:
                    raise ValueError("dispatch unknown action_id mismatch")
                w.mark_dispatch_unknown()
            elif etype == "DispatchResult":
                req(payload, ("action_id","succeeded"), etype)
                w = work_of(event)
                if w.action_id != payload["action_id"]:
                    raise ValueError("dispatch result action_id mismatch")
                w.mark_dispatch_result(bool(payload["succeeded"]))
            elif etype == "DispatchUnknownResolved":
                req(payload, ("action_id","outcome","evidence","resolved_by"), etype)
                w = work_of(event)
                # Why: 照合対象ActionIdの不一致を受理しない（PR-02）。
                if w.action_id != payload["action_id"]:
                    raise ValueError("unknown resolution action_id mismatch")
                w.resolve_unknown(payload["outcome"], payload["evidence"], payload["resolved_by"])
            elif etype == "ToolCallDispatched":
                req(payload, ("work_id","action_id","tool","args_hash"), etype)
                work_of(event)
            elif etype == "ToolCallOutcome":
                req(payload, ("work_id","action_id","tool","outcome"), etype)
                coord.tool_calls.append({k: payload[k] for k in payload
                                         if k not in ("correlation_id","causation_event_id")})
            elif etype == "ContextSnapshotRecorded":
                req(payload, ("snapshot_id","member_id","snapshot_sha256","body_persisted"), etype)
                if payload["snapshot_id"] in coord.snapshots:
                    raise ValueError("duplicate snapshot in events")
                coord.snapshots[payload["snapshot_id"]] = {
                    k: payload.get(k) for k in ("snapshot_id","member_id","snapshot_sha256",
                                                 "body_persisted","reproducible","body")}
            elif etype == "DeletionRequested":
                req(payload, ("target_kind","target_id","by","reason"), etype)
                coord.deletion_requests.append(
                    {k: payload[k] for k in ("target_kind","target_id","by","reason")})
            elif etype == "SystemNoticeRecorded":
                req(payload, ("message_id","body","reason"), etype)
                if payload["message_id"] in coord.messages:
                    raise ValueError("duplicate system notice message_id")
                coord.messages[payload["message_id"]] = {
                    "request_id": None, "recipient": None, "body": payload["body"],
                    "kind": "system_notice", "reason": payload["reason"]}
            elif etype == "BroadcastInstructionRecorded":
                req(payload, ("broadcast_id","message_id","recipient","body","reason"), etype)
                if payload["recipient"] not in coord.members:
                    raise ValueError("broadcast instruction for unknown recipient")
                if payload["message_id"] in coord.messages:
                    raise ValueError("duplicate broadcast message_id")
                coord.messages[payload["message_id"]] = {
                    "request_id": None, "recipient": payload["recipient"],
                    "body": payload["body"], "kind": "broadcast_instruction",
                    "broadcast_id": payload["broadcast_id"],
                    "reason": payload["reason"]}
            elif etype == "AcceptanceRecorded":
                if payload["deliverable_id"] not in coord.deliverables:
                    raise ValueError("acceptance for unknown deliverable")
                d = coord.deliverables[payload["deliverable_id"]]
                if payload["version"] not in [v["version"] for v in d.versions]:
                    raise ValueError("acceptance version not found")
                # Why: 旧形式（種別なし）はinitialとして連鎖へ取り込み、
                # 新形式は置換連鎖の整合性まで復元時に検証する。
                record = {
                    "acceptance_id": payload.get("acceptance_id") or f"legacy-{event['seq']:06d}",
                    "deliverable_id": payload["deliverable_id"], "version": payload["version"],
                    "judgment_kind": payload.get("judgment_kind") or "initial",
                    "human_decision": payload["human_decision"], "human_by": payload["human_by"],
                    "format_ok": payload["format_ok"], "content_ok": payload["content_ok"],
                    "reason": payload.get("reason"),
                    "replaces_acceptance_id": payload.get("replaces_acceptance_id"),
                    "references_acceptance_id": payload.get("references_acceptance_id"),
                }
                cls._validate_acceptance_record(coord.acceptance_records, record)
                coord.acceptance_records.append(record)
                coord._acceptance_seq = max(coord._acceptance_seq, len(coord.acceptance_records))
                coord.acceptances[payload["deliverable_id"]] = Acceptance(
                    format_ok=payload["format_ok"], content_ok=payload["content_ok"],
                    human_decision=payload["human_decision"], human_by=payload["human_by"],
                    human_reason=payload.get("reason"))
            coord.trace.append({"event_id": event["event_id"], "event_type": etype,
                                "work_id": event["work_id"], "payload": payload})
        return coord


def parse_runtime_output(text: str) -> dict:
    """Why: Runtime出力は厳密JSONオブジェクトのみ受理し、不正出力を
    成功扱いしない。終了コード0と成果物の正しさは別判定。"""
    return strict_json_object(text)
