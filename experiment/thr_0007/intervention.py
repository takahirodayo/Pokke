"""R1人間介入の測定ハーネス実験モデル（THR-0007）。

Why: R1は「介入できる」だけでなく、停止・指示変更・差し戻しが
受付→反映→確認までどれだけ速く確実に届くかで評価すべきだが、
実機・実モデルなしでは実測できない。ここでは測定の意味論
（段階分離、未完了を成功に数えない、百分位、予算超過の可視化）を
注入可能な単調時計で決定的に検証する。数値予算は提案・未合意であり、
実機の応答時間を証明しない。
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field

PHASES = ("requested", "acknowledged", "reflected", "confirmed")
KINDS = ("stop", "instruction_change", "reject", "approve")


def _check_time(value: float, name: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{name} must be a number")
    if not math.isfinite(value) or value < 0:
        raise ValueError(f"{name} must be finite and non-negative")
    return float(value)


@dataclass
class InterventionTrial:
    """1回の介入試行。段階は順序どおりにのみ進む。

    Why: 「停止要求を送った」と「実際に止まった確認」を混同しないため、
    requested/acknowledged/reflected/confirmedを別時刻で記録する。
    途中で止まった試行は未完了として残し、成功統計へ入れない。
    """

    trial_id: str
    kind: str
    marks: dict[str, float] = field(default_factory=dict)
    failed_reason: str | None = None

    def __post_init__(self) -> None:
        if not self.trial_id.strip():
            raise ValueError("trial_id required")
        if self.kind not in KINDS:
            raise ValueError(f"invalid intervention kind: {self.kind!r}")

    def mark(self, phase: str, at: float) -> None:
        if phase not in PHASES:
            raise ValueError(f"invalid phase: {phase!r}")
        at = _check_time(at, "at")
        expected = PHASES[len(self.marks)] if len(self.marks) < len(PHASES) else None
        if phase != expected:
            raise ValueError(f"phase out of order: expected {expected}, got {phase}")
        if self.marks and at < max(self.marks.values()):
            raise ValueError("phase timestamps must be non-decreasing")
        self.marks[phase] = at

    def fail(self, reason: str) -> None:
        if not reason.strip():
            raise ValueError("failure reason required")
        if self.is_complete:
            raise ValueError("completed trial cannot fail retroactively")
        self.failed_reason = reason

    @property
    def is_complete(self) -> bool:
        return len(self.marks) == len(PHASES) and self.failed_reason is None

    @property
    def is_failed(self) -> bool:
        return self.failed_reason is not None

    def latency(self, start: str = "requested", end: str = "confirmed") -> float | None:
        if start not in self.marks or end not in self.marks:
            return None
        return self.marks[end] - self.marks[start]


def percentile(values: list[float], q: float) -> float:
    """線形補間なしの最近順位百分位（小標本で定義を明示する）。

    Why: 測定方法の違いでP95が変わるため、方式を固定して記録する。
    方式自体は提案であり、Gate0で承認されるまでは基準にしない。
    """
    if not values:
        raise ValueError("values required")
    if isinstance(q, bool) or not isinstance(q, (int, float)) or not math.isfinite(q) \
            or not 0 < q <= 100:
        raise ValueError("q must be in (0, 100]")
    ordered = sorted(_check_time(v, "value") for v in values)
    rank = math.ceil(q / 100 * len(ordered))
    return ordered[max(0, rank - 1)]


class InterventionHarness:
    """介入試行の集計。予算は提案値として明示し、合否を断定しない。"""

    def __init__(self, *, ack_budget_s: float | None = None,
                 confirm_budget_s: float | None = None) -> None:
        self.ack_budget_s = None if ack_budget_s is None else _check_time(ack_budget_s, "ack_budget_s")
        self.confirm_budget_s = None if confirm_budget_s is None else _check_time(confirm_budget_s, "confirm_budget_s")
        self.trials: dict[str, InterventionTrial] = {}

    def start(self, trial_id: str, kind: str, at: float) -> InterventionTrial:
        if trial_id in self.trials:
            raise ValueError("duplicate trial_id")
        trial = InterventionTrial(trial_id, kind)
        trial.mark("requested", at)
        self.trials[trial_id] = trial
        return trial

    def summary(self) -> dict:
        """Why: 完了・失敗・未完了を分母ごと分けて返し、未完了を
        黙って除外して成功率を良く見せない。"""
        trials = list(self.trials.values())
        complete = [t for t in trials if t.is_complete]
        failed = [t for t in trials if t.is_failed]
        incomplete = [t for t in trials if not t.is_complete and not t.is_failed]
        ack = [t.latency("requested", "acknowledged") for t in complete]
        confirm = [t.latency("requested", "confirmed") for t in complete]
        reflect = [t.latency("acknowledged", "reflected") for t in complete]

        def stats(values: list[float]) -> dict | None:
            if not values:
                return None
            return {"count": len(values), "p50": percentile(values, 50),
                    "p95": percentile(values, 95), "max": max(values)}

        return {
            "total": len(trials), "complete": len(complete),
            "failed": len(failed), "incomplete": len(incomplete),
            "ack_latency_s": stats([v for v in ack if v is not None]),
            "reflect_latency_s": stats([v for v in reflect if v is not None]),
            "confirm_latency_s": stats([v for v in confirm if v is not None]),
            "ack_budget_breaches": None if self.ack_budget_s is None else
                sum(1 for v in ack if v is not None and v > self.ack_budget_s),
            "confirm_budget_breaches": None if self.confirm_budget_s is None else
                sum(1 for v in confirm if v is not None and v > self.confirm_budget_s),
            "budget_is_proposal": True,
        }
