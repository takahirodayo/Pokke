"""Gate0測定・統計判定の実験モデル（THR-0007）。

Why: 「重大誤り発見率80%」等の点推定だけで合格にすると、試行数が
少ない場合に偶然を合格と読み替える。信頼区間・判定不能（inconclusive）・
評価者負担・評価者間一致を、実モデルなしで判定器として先に検証する。

数値基準そのものは提案・未合意であり、仕様Fixではない。
実モデルの発見率・独立性は証明しない。
"""
from __future__ import annotations

import math
from dataclasses import dataclass


def wilson_interval(successes: int, trials: int, z: float = 1.96) -> tuple[float, float]:
    """Why: 小標本でも破綻しにくいWilson区間で、点推定の不確かさを示す。"""
    # Why: boolはintのサブクラスでTrue=1と誤読されるため型を厳密化する。
    if type(successes) is not int or type(trials) is not int:
        raise ValueError("successes/trials must be int")
    if not math.isfinite(z) or z <= 0:
        raise ValueError("z must be positive finite")
    if trials <= 0:
        raise ValueError("trials must be positive")
    if not 0 <= successes <= trials:
        raise ValueError("successes out of range")
    p = successes / trials
    denom = 1 + z * z / trials
    centre = (p + z * z / (2 * trials)) / denom
    margin = z * math.sqrt(p * (1 - p) / trials + z * z / (4 * trials * trials)) / denom
    return (max(0.0, centre - margin), min(1.0, centre + margin))


@dataclass
class GateVerdict:
    """Why: 合格／不合格／判定不能を分ける。判定不能を合格に丸めない
    ことが、条件付き合格による思想縮小を防ぐ要になる（提案）。"""

    verdict: str  # pass / fail / inconclusive
    point_estimate: float | None
    interval: tuple[float, float] | None
    reasons: list[str]


def evaluate_rate_gate(successes: int, trials: int, threshold: float, *,
                       min_trials: int, major_misses: int = 0,
                       max_major_misses: int | None = None) -> GateVerdict:
    """率ゲートを区間下限で判定する。

    Why: 下限が基準以上で初めて合格、上限が基準未満で不合格、
    区間が基準を跨ぐ場合は判定不能として試行追加か基準再検討に回す。
    重大見逃し上限は率と独立のハード条件として扱う（提案）。
    """
    if not math.isfinite(threshold) or not 0 <= threshold <= 1:
        raise ValueError("threshold must be in [0,1]")
    if type(min_trials) is not int or min_trials < 0:
        raise ValueError("min_trials must be non-negative int")
    if type(major_misses) is not int or major_misses < 0:
        raise ValueError("major_misses must be non-negative int")
    if max_major_misses is not None and (type(max_major_misses) is not int or max_major_misses < 0):
        raise ValueError("max_major_misses must be non-negative int or None")
    reasons: list[str] = []
    if max_major_misses is not None and major_misses > max_major_misses:
        reasons.append(f"major misses {major_misses} > limit {max_major_misses}")
        return GateVerdict("fail", (successes / trials if trials else None),
                           wilson_interval(successes, trials) if trials else None, reasons)
    if trials < min_trials:
        reasons.append(f"trials {trials} < min_trials {min_trials}")
        return GateVerdict("inconclusive", (successes / trials if trials else None),
                           wilson_interval(successes, trials) if trials else None, reasons)
    lo, hi = wilson_interval(successes, trials)
    if lo >= threshold:
        return GateVerdict("pass", successes / trials, (lo, hi),
                           [f"interval lower {lo:.3f} >= threshold {threshold}"])
    if hi < threshold:
        return GateVerdict("fail", successes / trials, (lo, hi),
                           [f"interval upper {hi:.3f} < threshold {threshold}"])
    return GateVerdict("inconclusive", successes / trials, (lo, hi),
                       [f"interval [{lo:.3f},{hi:.3f}] straddles threshold {threshold}"])


def required_trials_estimate(threshold: float, expected_rate: float,
                             max_trials: int = 100000) -> int | None:
    """Why: 期待率で区間下限が基準を超える試行数を事前に見積り、
    評価者負担が現実的かGate0で判断できるようにする。"""
    if not 0 < threshold < 1 or not 0 < expected_rate <= 1:
        raise ValueError("rates must be in (0,1]")
    if expected_rate <= threshold:
        return None  # 期待値自体が基準以下なら試行追加で合格しない
    for n in range(1, max_trials + 1):
        successes = int(expected_rate * n)
        lo, _ = wilson_interval(successes, n)
        if lo >= threshold:
            return n
    return None


def evaluator_burden(cases: int, members: int, conditions: int,
                     repetitions: int, minutes_per_judgment: float) -> dict:
    """Why: 試行総数＝ケース×メンバー×条件×反復が評価者負担を決める。
    基準だけ決めて負担を見ない設計を防ぐため総量を明示する。"""
    if any(type(v) is not int or v < 0 for v in (cases, members, conditions, repetitions)):
        raise ValueError("burden factors must be non-negative int")
    if not math.isfinite(minutes_per_judgment) or minutes_per_judgment < 0:
        raise ValueError("minutes_per_judgment must be non-negative finite")
    judgments = cases * members * conditions * repetitions
    return {"judgments": judgments,
            "evaluator_hours": judgments * minutes_per_judgment / 60.0}


def cohens_kappa(a: list[bool], b: list[bool]) -> float:
    """Why: 評価者2名の一致が偶然水準かを確認する。盲検・正解判定の
    担保が無いまま発見率だけを主張しないための補助指標（提案）。"""
    if any(type(v) is not bool for v in (*a, *b)):
        raise ValueError("kappa judgments must be bool")
    if len(a) != len(b) or not a:
        raise ValueError("paired non-empty judgments required")
    n = len(a)
    agree = sum(1 for x, y in zip(a, b) if x == y) / n
    pa = sum(a) / n
    pb = sum(b) / n
    expected = pa * pb + (1 - pa) * (1 - pb)
    if expected >= 1.0:
        return 1.0
    return (agree - expected) / (1 - expected)
