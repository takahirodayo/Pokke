"""RuntimePort非同期・キャンセル・失敗契約の実験モデル（THR-0007）。

Why: LiteRT-LM/llama.cpp等の実Runtimeを差し替えても、Core側の契約
（成功／確定失敗／不明の3値、キャンセル要求・確認・不明の分離、
キャンセル後Session破棄、closeとメモリ解放確認の分離）が崩れないかを
実モデルなしで検証する。

意味論は実験モデルの提案であり、技術選定Fix・実装GOではない。
実Runtimeのキャンセル挙動・解放実態・性能は証明しない。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum

from policy import UnknownKind


class ResultKind(str, Enum):
    """Why: 終了コード0や例外なしを成功と同一視しない。結果が確定したか
    どうかを3値で表し、不明は成功にも失敗にも丸めない。"""

    SUCCEEDED = "succeeded"
    FAILED = "failed"      # 未実行または決定的拒否が確定
    UNKNOWN = "unknown"    # 実行されたか・結果が確定しない


@dataclass
class RuntimeResult:
    kind: ResultKind
    output: dict | None = None
    unknown_kind: UnknownKind | None = None
    detail: str = ""

    def __post_init__(self) -> None:
        # Why: 不明の種類（推論か副作用か）が無いUnknownは、再実行可否を
        # 判断できないためモデル上作れないようにする。
        if self.kind is ResultKind.UNKNOWN and self.unknown_kind is None:
            raise ValueError("unknown result requires unknown_kind")
        if self.kind is not ResultKind.UNKNOWN and self.unknown_kind is not None:
            raise ValueError("unknown_kind only for unknown result")

    @property
    def auto_retry_allowed(self) -> bool:
        """Why: 副作用の不明は自動再試行禁止。推論の不明も実験モデルでは
        自動再試行せず、人間または上位方針の明示判断に委ねる（提案）。"""
        return False


class SessionState(str, Enum):
    OPEN = "open"
    CANCEL_REQUESTED = "cancel_requested"
    DISCARDED = "discarded"   # キャンセル後は再利用せず破棄
    CLOSED = "closed"


@dataclass
class FakeSession:
    """Why: キャンセル後のSession再利用は、内部状態が壊れている可能性を
    排除できないため禁止し、新規Session作成を必須にする契約を検証する。"""

    session_id: str
    state: SessionState = SessionState.OPEN
    history: list[str] = field(default_factory=list)

    def send(self, text: str) -> None:
        if self.state is not SessionState.OPEN:
            raise ValueError(f"session not usable: {self.state.value}")
        self.history.append(text)


@dataclass
class FakeRuntimePort:
    """台本駆動のFake RuntimePort。

    Why: 実Runtimeの不安定さを再現するのではなく、Coreが受け取る
    結果種別ごとに正しく振る舞うかだけを決定的に検証する。
    """

    name: str
    script: list[str] = field(default_factory=list)  # succeed/fail/unknown_inference/timeout
    cancel_confirms: bool = True
    release_confirms: bool = True
    closed: bool = False
    release_confirmed: bool = False
    _session_seq: int = 0

    def new_session(self) -> FakeSession:
        if self.closed:
            raise ValueError("runtime closed")
        self._session_seq += 1
        return FakeSession(f"{self.name}-sess-{self._session_seq:04d}")

    def generate(self, session: FakeSession, prompt: str) -> RuntimeResult:
        if self.closed:
            raise ValueError("runtime closed")
        session.send(prompt)
        outcome = self.script.pop(0) if self.script else "succeed"
        if outcome == "succeed":
            return RuntimeResult(ResultKind.SUCCEEDED, output={"text": "ok"})
        if outcome == "fail":
            return RuntimeResult(ResultKind.FAILED, detail="deterministic reject")
        if outcome == "unknown_inference":
            return RuntimeResult(ResultKind.UNKNOWN,
                                 unknown_kind=UnknownKind.INFERENCE,
                                 detail="generation interrupted")
        if outcome == "timeout":
            # Why: タイムアウトは未実行の証明ではないためfailedにしない。
            return RuntimeResult(ResultKind.UNKNOWN,
                                 unknown_kind=UnknownKind.INFERENCE,
                                 detail="timeout; completion unconfirmed")
        raise ValueError(f"unknown scripted outcome: {outcome}")

    def request_cancel(self, session: FakeSession) -> RuntimeResult:
        """Why: キャンセル要求・確認・不明を分離する。確認できても
        Sessionは破棄し、確認できない場合はUnknownとして扱う。"""
        if session.state is SessionState.DISCARDED:
            raise ValueError("session already discarded")
        session.state = SessionState.CANCEL_REQUESTED
        # Why: 確認の有無にかかわらずSessionは再利用しない。
        session.state = SessionState.DISCARDED
        session.history.clear()
        if self.cancel_confirms:
            return RuntimeResult(ResultKind.SUCCEEDED, detail="cancel confirmed; session discarded")
        return RuntimeResult(ResultKind.UNKNOWN,
                             unknown_kind=UnknownKind.INFERENCE,
                             detail="cancel unconfirmed; session discarded locally")

    def close(self) -> RuntimeResult:
        """Why: close呼び出し完了とメモリ解放確認は別事実。解放未確認の
        まま次モデルをロードするとRAM上限を超え得るため分離して返す。"""
        self.closed = True
        self.release_confirmed = self.release_confirms
        if self.release_confirms:
            return RuntimeResult(ResultKind.SUCCEEDED, detail="closed; release confirmed")
        return RuntimeResult(ResultKind.UNKNOWN,
                             unknown_kind=UnknownKind.INFERENCE,
                             detail="closed; release unconfirmed")


@dataclass
class SwitchMeasurement:
    """Why: モデル切替の計測項目（ロード・実行・解放・失敗）を記録形式
    として先に固定する。実時間・実RAMの値は証明しない。"""

    from_model: str | None
    to_model: str
    load_ticks: int
    unload_ticks: int
    release_confirmed: bool
    estimated_peak_mb: int
    within_budget: bool


def plan_switch(from_model: str | None, to_model: str, *,
                resident_mb: int, to_model_mb: int, kv_cache_mb: int,
                budget_mb: int, load_ticks: int = 0,
                unload_ticks: int = 0, release_confirmed: bool = True) -> SwitchMeasurement:
    """Why: 解放未確認時は旧モデル分もピークに含める保守的見積りとし、
    予算超過の切替をロード前に止める判定を検証する（提案）。"""
    if any(type(v) is not int or v < 0 for v in
           (resident_mb, to_model_mb, kv_cache_mb, budget_mb, load_ticks, unload_ticks)):
        raise ValueError("switch sizes/ticks must be non-negative int")
    if not to_model.strip():
        raise ValueError("to_model required")
    peak = to_model_mb + kv_cache_mb + (0 if release_confirmed else resident_mb)
    return SwitchMeasurement(
        from_model=from_model, to_model=to_model, load_ticks=load_ticks,
        unload_ticks=unload_ticks, release_confirmed=release_confirmed,
        estimated_peak_mb=peak, within_budget=peak <= budget_mb)
