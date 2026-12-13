"""Model Registry（系譜・ライセンス・資源）の実験モデル（THR-0007）。

Why: 「異なるモデル」でも系譜・蒸留教師・学習データが重なれば誤りが
相関し得る。系譜不明を独立性ありと読み替えず、ライセンス不明を
再配布可と読み替えず、資源予算超過をロード前に止める判定を検証する。

意味論は実験モデルの提案であり、技術選定Fix・実装GOではない。
実モデルの系譜・品質・ライセンス解釈は証明しない。
"""
from __future__ import annotations

from dataclasses import dataclass, field


@dataclass
class ModelCard:
    """Why: モデル名だけでなく系譜・教師・データ・ライセンス・資源を
    一緒に保持しないと、独立性と配布可否を後から判定できない。"""

    model_id: str
    lineage: str | None = None          # 系譜（不明はNone）
    distillation_teacher: str | None = None
    training_data_note: str | None = None
    runtime_license: str | None = None
    weights_license: str | None = None
    redistribution_allowed: bool | None = None  # 不明はNone
    size_mb: int = 0
    min_ram_mb: int = 0


@dataclass
class IndependenceAssessment:
    """Why: 独立性は「証明済み／未証明／相関疑い」の区別を保持し、
    未証明を合格根拠に使えない形にする（提案）。"""

    status: str  # proven_distinct_lineage / unproven / correlated_suspect
    reasons: list[str] = field(default_factory=list)


def _known(value: str | None) -> str | None:
    # Why: 空白だけの系譜・教師を「同一」と誤判定せず、不明として扱う。
    return value.strip() if value and value.strip() else None


def assess_independence(a: ModelCard, b: ModelCard) -> IndependenceAssessment:
    a = ModelCard(a.model_id, _known(a.lineage), _known(a.distillation_teacher))
    b = ModelCard(b.model_id, _known(b.lineage), _known(b.distillation_teacher))
    reasons: list[str] = []
    if a.model_id == b.model_id:
        return IndependenceAssessment("correlated_suspect", ["same model_id"])
    if a.lineage and b.lineage and a.lineage == b.lineage:
        reasons.append(f"same lineage: {a.lineage}")
    if a.distillation_teacher and a.distillation_teacher == b.distillation_teacher:
        reasons.append(f"same distillation teacher: {a.distillation_teacher}")
    if reasons:
        return IndependenceAssessment("correlated_suspect", reasons)
    if not a.lineage or not b.lineage:
        # Why: 系譜不明は「異なるはず」ではなく未証明として残す。
        return IndependenceAssessment("unproven", ["lineage unknown for at least one model"])
    return IndependenceAssessment("proven_distinct_lineage",
                                  ["distinct known lineage; quality correlation still unmeasured"])


def distribution_claim_allowed(card: ModelCard) -> dict:
    """Why: ランタイムのライセンスと重みのライセンスを切り分け、
    不明な場合は配布可と主張しない。"""
    if card.redistribution_allowed is True and card.weights_license:
        return {"allowed": True, "reason": "weights redistribution explicitly allowed"}
    if card.redistribution_allowed is False:
        return {"allowed": False, "reason": "weights redistribution not allowed"}
    return {"allowed": False, "reason": "weights license/redistribution unknown; claim not allowed"}


def storage_budget_check(cards: list[ModelCard], budget_mb: int,
                         reserve_mb: int = 0) -> dict:
    """Why: 複数モデル保持はストレージを圧迫する。ダウンロード前に
    合計と予備容量を判定し、端末を埋めてから気付く事態を防ぐ。"""
    if any(type(c.size_mb) is not int or c.size_mb < 0 for c in cards):
        raise ValueError("size_mb must be non-negative int")
    if type(budget_mb) is not int or budget_mb < 0 or type(reserve_mb) is not int or reserve_mb < 0:
        raise ValueError("budget/reserve must be non-negative int")
    total = sum(c.size_mb for c in cards)
    return {"total_mb": total, "budget_mb": budget_mb, "reserve_mb": reserve_mb,
            "within_budget": total + reserve_mb <= budget_mb}


def device_claim_scope(device_ram_mb: int, card: ModelCard) -> dict:
    """Why: 高性能端末での成功を低RAM端末へ一般化しないため、
    主張範囲を端末条件と結び付けて返す。"""
    if type(device_ram_mb) is not int or device_ram_mb < 0 or type(card.min_ram_mb) is not int or card.min_ram_mb < 0:
        raise ValueError("ram values must be non-negative int")
    return {"device_ram_mb": device_ram_mb, "model_min_ram_mb": card.min_ram_mb,
            "in_scope": device_ram_mb >= card.min_ram_mb,
            "claim": ("within declared device scope" if device_ram_mb >= card.min_ram_mb
                      else "outside declared scope; do not generalize")}
