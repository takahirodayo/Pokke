"""Policy/Approvalとツール呼び出し管理経路の実験モデル（THR-0007）。

Why: モデルによるツール呼び出しがAction/Dispatch管理外に出ると、最も
危険な副作用経路がTrace・承認・Unknown処理の外に置かれる。ここでは
「デフォルト拒否」「副作用は人間承認必須」「承認は引数ハッシュに束縛され
一回限り」という契約だけを決定的にモデル化する。

意味論は実験モデルの提案であり、仕様Fix・技術選定Fix・実装GOではない。
実ツール・実モデル・Android権限の成立は証明しない。
"""
from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from enum import Enum


class SideEffect(str, Enum):
    """Why: 読み取り専用と副作用を分け、承認要否の判定根拠を明示する。"""

    READ_ONLY = "read_only"
    REVERSIBLE = "reversible"
    IRREVERSIBLE = "irreversible"
    EXTERNAL_SEND = "external_send"


class UnknownKind(str, Enum):
    """Why: 推論結果の不明（再実行しても副作用なし）と外部副作用の不明
    （再実行が二重実行になり得る）を混同しない。後者だけが人間照合必須。"""

    INFERENCE = "inference"
    SIDE_EFFECT = "side_effect"


def args_hash(tool: str, args: dict) -> str:
    """Why: 承認を「ツール名」ではなく具体的な引数内容に束縛する。
    承認後に引数を差し替えた呼び出しは別物として拒否できる。"""
    text = json.dumps({"tool": tool, "args": args}, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


@dataclass
class ToolSpec:
    """Why: 許可リストに無いツールは存在しないものとして拒否する。
    モデルが勝手に新しいツールを発明しても実行経路に入らない。"""

    name: str
    side_effect: SideEffect
    requires_approval: bool = True


@dataclass
class Approval:
    """Why: 承認は誰が・何の引数に・いつまで有効かを保持し、一回使ったら
    消費される。包括承認・無期限承認をモデル上作れないようにする。"""

    approval_id: str
    tool: str
    bound_args_hash: str
    approved_by: str
    expires_at_tick: int
    instruction_hash: str | None = None
    consumed: bool = False


@dataclass
class PolicyGate:
    """Why: Policy判定（許可可否）とApproval（人間の個別承認）を分離する。
    Policyが許可しても副作用は承認なしに実行できず、承認があっても
    Policy拒否（未登録ツール等）は覆らない。"""

    tools: dict[str, ToolSpec] = field(default_factory=dict)
    approvals: dict[str, Approval] = field(default_factory=dict)
    tick: int = 0

    def register_tool(self, spec: ToolSpec) -> None:
        if not spec.name.strip():
            raise ValueError("tool name required")
        if spec.name in self.tools:
            raise ValueError("duplicate tool")
        # Why: 副作用ツールに承認不要設定を許すと経路が骨抜きになるため、
        # 実験モデルでは読み取り専用以外は承認必須を強制する（提案）。
        if spec.side_effect is not SideEffect.READ_ONLY and not spec.requires_approval:
            raise ValueError("side-effect tools must require approval")
        self.tools[spec.name] = spec

    def advance_tick(self, ticks: int = 1) -> None:
        """Why: 実時計に依存せず承認期限切れを決定的に検証する。"""
        if ticks < 0:
            raise ValueError("tick cannot go backwards")
        self.tick += ticks

    def approve(self, approval_id: str, tool: str, args: dict,
                approved_by: str, ttl_ticks: int,
                instruction_hash: str | None = None) -> Approval:
        if tool not in self.tools:
            raise ValueError("cannot approve unregistered tool")
        if not approved_by.strip():
            raise ValueError("approver required")
        if ttl_ticks <= 0:
            raise ValueError("ttl must be positive")
        if approval_id in self.approvals:
            raise ValueError("duplicate approval_id")
        approval = Approval(approval_id, tool, args_hash(tool, args),
                            approved_by, self.tick + ttl_ticks,
                            instruction_hash=instruction_hash)
        self.approvals[approval_id] = approval
        return approval

    def restore_approval(self, approval_id: str, tool: str,
                         bound_args_hash: str, approved_by: str,
                         expires_at_tick: int, consumed: bool = False,
                         instruction_hash: str | None = None) -> Approval:
        """Restore a durable approval record from Trace after Coordinator rebuild."""
        if tool not in self.tools:
            raise ValueError("approval references an unregistered tool")
        if not approval_id.strip() or not approved_by.strip():
            raise ValueError("approval id and approver required")
        if type(expires_at_tick) is not int:
            raise ValueError("expires_at_tick must be int")
        if approval_id in self.approvals:
            raise ValueError("duplicate approval_id in Trace")
        approval = Approval(approval_id, tool, bound_args_hash,
                            approved_by, expires_at_tick,
                            instruction_hash=instruction_hash, consumed=consumed)
        self.approvals[approval_id] = approval
        return approval

    @classmethod
    def from_events(cls, events: list[dict], tool_specs: list[ToolSpec]) -> "PolicyGate":
        """Rebuild approval state from canonical Trace events and runtime tool policy."""
        gate = cls()
        for spec in tool_specs:
            gate.register_tool(spec)
        for event in events:
            event_type = event.get("event_type")
            payload = event.get("payload", {})
            if event_type == "ApprovalGranted":
                gate.restore_approval(
                    payload["approval_id"], payload["tool"], payload["args_hash"],
                    payload["approved_by"], payload["expires_at_tick"],
                    instruction_hash=payload.get("instruction_hash"))
            elif event_type == "ApprovalConsumed":
                approval = gate.approvals.get(payload["approval_id"])
                if approval is None:
                    raise ValueError("ApprovalConsumed without ApprovalGranted")
                if approval.consumed:
                    raise ValueError("approval consumed more than once in Trace")
                if (approval.tool != payload["tool"] or
                        approval.bound_args_hash != payload["args_hash"] or
                        approval.instruction_hash != payload.get("instruction_hash")):
                    raise ValueError("ApprovalConsumed binding mismatch")
                approval.consumed = True
        return gate

    def authorize(self, tool: str, args: dict,
                  approval_id: str | None = None,
                  instruction_hash: str | None = None) -> dict:
        """実行可否を判定し、承認を消費する。

        Why: 判定と消費を分離すると同じ承認で二重実行できるため、
        authorize成功時点で消費まで行う。失敗時は消費しない。
        """
        spec = self.tools.get(tool)
        if spec is None:
            raise ValueError(f"tool not allowed (default deny): {tool}")
        if not spec.requires_approval:
            return {"tool": tool, "side_effect": spec.side_effect.value,
                    "approval_id": None, "args_hash": args_hash(tool, args)}
        if approval_id is None:
            raise ValueError("human approval required for this tool")
        approval = self.approvals.get(approval_id)
        if approval is None:
            raise ValueError("unknown approval")
        if approval.consumed:
            raise ValueError("approval already consumed")
        if self.tick > approval.expires_at_tick:
            raise ValueError("approval expired")
        if (approval.tool != tool or approval.bound_args_hash != args_hash(tool, args) or
                (approval.instruction_hash is not None and approval.instruction_hash != instruction_hash)):
            raise ValueError("approval does not bind to this tool/args/instruction")
        approval.consumed = True
        return {"tool": tool, "side_effect": spec.side_effect.value,
                "approval_id": approval_id, "approved_by": approval.approved_by,
                "args_hash": approval.bound_args_hash}


class DeterministicReject(Exception):
    """Why: 相手が決定的に拒否した（未実行が確定）場合はfailedにできる。
    通信断・タイムアウト等の曖昧な失敗とは区別する。"""


class AmbiguousOutcome(Exception):
    """Why: 実行されたか分からない失敗。副作用ツールではUnknownとして
    人間照合に回し、自動再試行しない。"""
