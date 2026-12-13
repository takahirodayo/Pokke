"""運用境界の実験モデル（THR-0007）。

Why: 代理実行の記録主体、単調時計と順序正本、ストレージ不足復旧、
削除とappend-onlyの衝突、評価者負担・盲検、モデル配布・ライセンスは、
文章だけでは「誰が・何を根拠に・どこまで主張できるか」が曖昧になる。
決定的な判定関数として先に固定し、未決事項を先取りしない形で検証する。

ここで定義する意味論は実験モデルの提案であり、設計合意・仕様Fix・
技術選定Fix・実機検証・製品実装GOではない。実機の時計・容量・削除・
配布経路・ライセンス解釈の成立は証明しない。
"""
from __future__ import annotations

from dataclasses import dataclass, field


def _non_empty(value: object, name: str) -> str:
    # Why: 空白だけの主体・理由を「記録あり」と誤読しないため厳密化する。
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{name} must be non-empty string")
    return value.strip()


def _non_negative_int(value: object, name: str) -> int:
    # Why: boolはintのサブクラスでTrue=1と誤読されるため型を厳密化する。
    if type(value) is not int or value < 0:
        raise ValueError(f"{name} must be non-negative int")
    return value


# --- 1. 代理実行時の記録主体二重性 -------------------------------------
# Why: 「誰の権限で（principal）」「誰が実行し（executor）」
# 「誰が記録したか（recorder）」を1つのsource_idへ潰すと、代理実行が
# 本人の直接行為に見え、自己承認や責任の付け替えが検出できなくなる。
# 三者を分離し、委任範囲・期限・自己承認禁止を入口で検証する（提案）。
@dataclass(frozen=True)
class ActorRecord:
    principal_id: str   # 権限の帰属先（委任者／本人）
    executor_id: str    # 実際に操作した主体
    recorder_id: str    # 記録を書いた主体（通常Core/system）
    delegation_id: str | None = None
    delegation_scope: tuple[str, ...] = ()
    delegation_expires_at_seq: int | None = None


def validate_actor_record(record: ActorRecord, *, action: str,
                          at_seq: int, approver_id: str | None = None) -> dict:
    """代理実行の記録主体を検証する。

    Why: 代理である事実そのものは禁止しない。禁止するのは、委任の
    根拠なしに他人の権限で動くこと、範囲外・期限切れの委任を使うこと、
    実行者が自分の行為を承認することである（提案・未合意）。
    """
    principal = _non_empty(record.principal_id, "principal_id")
    executor = _non_empty(record.executor_id, "executor_id")
    recorder = _non_empty(record.recorder_id, "recorder_id")
    action = _non_empty(action, "action")
    _non_negative_int(at_seq, "at_seq")
    is_proxy = principal != executor
    if is_proxy:
        if not record.delegation_id or not str(record.delegation_id).strip():
            raise ValueError("proxy execution requires delegation_id")
        if action not in record.delegation_scope:
            raise ValueError(f"action {action!r} outside delegation scope")
        if record.delegation_expires_at_seq is None:
            raise ValueError("proxy execution requires delegation expiry")
        _non_negative_int(record.delegation_expires_at_seq,
                          "delegation_expires_at_seq")
        if at_seq > record.delegation_expires_at_seq:
            raise ValueError("delegation expired")
    elif record.delegation_id is not None:
        # Why: 本人実行に委任IDが付くと、後から代理だったと読み替え
        # られる。記録の二重性を曖昧にしないため拒否する。
        raise ValueError("direct execution must not carry delegation_id")
    if approver_id is not None:
        approver = _non_empty(approver_id, "approver_id")
        if approver == executor:
            raise ValueError("executor must not approve own action")
        if is_proxy and approver == principal and action == "approve_delegation":
            raise ValueError("principal must not approve own delegation grant")
    return {
        "principal_id": principal, "executor_id": executor,
        "recorder_id": recorder, "is_proxy": is_proxy,
        "attribution": "proxy" if is_proxy else "direct",
        # Why: 記録主体の自己申告は真正性の証明ではないことを明示する。
        "authenticity_proven": False,
    }


# --- 2. 単調時計と順序正本 ---------------------------------------------
# Why: 壁時計（OccurredAt/RecordedAt）は人間表示と概算には使えるが、
# 時刻変更・同期補正で逆転し得るため順序の正本にはできない。
# 順序正本はEventSequence、区間計測は単調時計、壁時計は表示用、と
# 役割を分離する。単調時計は再起動（boot変更）を跨いで比較できない。
@dataclass(frozen=True)
class ClockSample:
    seq: int                 # EventSequence（順序正本）
    wall_time_iso: str       # 壁時計（表示用、逆転し得る）
    monotonic_ms: int        # 単調時計（同一boot内のみ比較可能）
    boot_id: str


def order_authority() -> dict:
    return {
        "ordering_authority": "event_sequence",
        "duration_clock": "monotonic_same_boot_only",
        "wall_clock_role": "display_and_approx_only",
        "wall_clock_regression_action": "visualize_not_reorder",
        "cross_boot_monotonic_comparison": "forbidden",
    }


def compare_samples(a: ClockSample, b: ClockSample) -> dict:
    """2サンプルの順序と区間を、役割分離した時計で判定する。"""
    _non_negative_int(a.seq, "a.seq")
    _non_negative_int(b.seq, "b.seq")
    _non_negative_int(a.monotonic_ms, "a.monotonic_ms")
    _non_negative_int(b.monotonic_ms, "b.monotonic_ms")
    _non_empty(a.boot_id, "a.boot_id")
    _non_empty(b.boot_id, "b.boot_id")
    _non_empty(a.wall_time_iso, "a.wall_time_iso")
    _non_empty(b.wall_time_iso, "b.wall_time_iso")
    if a.seq == b.seq:
        raise ValueError("duplicate seq cannot be ordered")
    first, second = (a, b) if a.seq < b.seq else (b, a)
    same_boot = first.boot_id == second.boot_id
    duration = None
    anomalies: list[str] = []
    if same_boot:
        duration = second.monotonic_ms - first.monotonic_ms
        if duration < 0:
            anomalies.append("monotonic_regression_same_boot")
            duration = None
    else:
        anomalies.append("cross_boot_duration_unmeasurable")
    if second.wall_time_iso < first.wall_time_iso:
        # Why: 壁時計逆転は順序を変えず、可視化だけする（提案）。
        anomalies.append("wall_clock_regression")
    return {
        "first_seq": first.seq, "second_seq": second.seq,
        "duration_ms": duration, "same_boot": same_boot,
        "anomalies": anomalies,
        "ordered_by": "event_sequence",
    }


# --- 3. ストレージ不足時復旧手順 ---------------------------------------
# Why: 容量不足時に「とりあえず古いイベントを消す」とappend-only正本と
# Traceが壊れる。復旧は、新規Dispatch停止→正本保全→派生物のみ解放→
# 前提条件再確認→再開、の順序を固定し、正本削除を自動経路に置かない。
STORAGE_RECOVERY_STEPS = (
    "stop_new_dispatch",
    "preserve_canonical_events_and_manifest",
    "notify_human_with_shortage_breakdown",
    "free_derived_cache_only",
    "recheck_storage_precondition",
    "resume_only_if_precondition_met",
)

# Why: 自動復旧で触ってよいのは再生成可能な派生物だけ。正本・成果物・
# バックアップの削除は人間の明示判断を要し、自動経路に含めない。
AUTO_FREEABLE_KINDS = frozenset({"derived_cache", "thumbnail", "temp_chunk"})
NEVER_AUTO_DELETE_KINDS = frozenset(
    {"canonical_event", "deliverable", "backup", "model_weights"})


def plan_storage_recovery(*, shortage_bytes: int,
                          freeable: dict[str, int]) -> dict:
    """不足分と解放可能内訳から復旧計画を作る（実行はしない）。"""
    _non_negative_int(shortage_bytes, "shortage_bytes")
    if not isinstance(freeable, dict):
        raise ValueError("freeable must be dict")
    auto_freeable = 0
    human_decision: list[str] = []
    for kind, size in freeable.items():
        _non_empty(kind, "freeable kind")
        _non_negative_int(size, f"freeable[{kind}]")
        if kind in AUTO_FREEABLE_KINDS:
            auto_freeable += size
        elif kind in NEVER_AUTO_DELETE_KINDS:
            if size:
                human_decision.append(kind)
        else:
            # Why: 分類不明を自動解放側へ倒さない（Fail Closed）。
            human_decision.append(kind)
    return {
        "steps": list(STORAGE_RECOVERY_STEPS),
        "shortage_bytes": shortage_bytes,
        "auto_freeable_bytes": auto_freeable,
        "remaining_shortage_bytes": max(0, shortage_bytes - auto_freeable),
        "human_decision_required_for": sorted(human_decision),
        "canonical_deletion_in_auto_path": False,
        "resume_allowed": shortage_bytes <= auto_freeable,
        # Why: 計画が立つことと実機で容量が戻ることは別であり、
        # 再開は前提条件の再確認後でのみ許可する（提案）。
        "resume_requires_precondition_recheck": True,
    }


# --- 4. 削除とappend-only衝突の方式比較 --------------------------------
# Why: 「削除」と「append-only（追記のみ・改変禁止）」は素朴には衝突する。
# 方式ごとに、消えるもの・残るもの・証明できる範囲が違うため、
# 一方式を先取り確定せず、主張範囲とセットで比較する（未決）。
DELETION_METHODS: dict[str, dict] = {
    "tombstone": {
        "definition": "削除要求イベントを追記し、表示・利用を止める",
        "content_removed": False, "history_preserved": True,
        "claim_allowed": "利用停止と削除要求の記録",
        "claim_forbidden": "内容が物理的に消えた",
        "risks": ("本文が残るため漏えい時は露出する",),
    },
    "crypto_shredding": {
        "definition": "対象ごとの暗号鍵を破棄し、暗号文を復号不能にする",
        "content_removed": "key_destruction_dependent",
        "history_preserved": True,
        "claim_allowed": "鍵破棄が確認できた範囲で復号不能",
        "claim_forbidden": "鍵の複製が無いことまで含めた完全削除",
        "risks": ("鍵管理・複製・バックアップ内鍵が未検証",),
    },
    "compaction_with_manifest": {
        "definition": "対象を除いた新世代ストアを作り、移行マニフェストを残す",
        "content_removed": True, "history_preserved": "manifest_only",
        "claim_allowed": "新世代に含まれないことと移行記録",
        "claim_forbidden": "旧世代・バックアップからの消滅",
        "risks": ("旧世代の扱いと原子性、世代間の参照整合",),
    },
    "physical_rewrite": {
        "definition": "既存行・ファイルを直接書き換え／削除する",
        "content_removed": True, "history_preserved": False,
        "claim_allowed": "当該ストア上の行が無いこと",
        "claim_forbidden": "append-only正本としての完全性",
        "risks": ("Trace改変と区別できず、正本主張が崩れる",),
    },
}


def assess_deletion_claim(method: str, claim: str) -> dict:
    """削除方式に対して主張が許容範囲か判定する。"""
    if method not in DELETION_METHODS:
        raise ValueError(f"unknown deletion method: {method!r}")
    claim = _non_empty(claim, "claim")
    spec = DELETION_METHODS[method]
    forbidden = spec["claim_forbidden"]
    # Why: 禁止主張と同趣旨の文言を、言い換えで通さないための最小判定。
    # 自然言語の完全判定はできないため、疑わしい場合は要人間確認に回す。
    suspicious = claim in forbidden or forbidden in claim
    return {
        "method": method, "claim": claim,
        "allowed_claim": spec["claim_allowed"],
        "forbidden_claim": forbidden,
        "verdict": "forbidden" if suspicious else "needs_human_review",
        "method_adopted": False,  # 方式選定は未決（ユーザー判断）
    }


# --- 5. 評価者負担・盲検の運用設計 -------------------------------------
# Why: 評価者が先行結論・提出者・他者評価を見ると独立性が崩れ、
# 負担上限なしでは判定品質と継続性が崩れる。割当・盲検・負担・
# 不一致時の裁定者を、実施前に決定的に検証できる形にする（提案）。
# 盲検で隠す項目。提出状況・件数も追随の手がかりになるため含める。
BLIND_HIDDEN_FIELDS = frozenset({
    "author_id", "model_id", "prior_conclusion", "other_evaluations",
    "submission_status", "submission_count", "lineage",
})


@dataclass
class EvaluationAssignment:
    case_id: str
    evaluator_id: str
    author_id: str
    visible_fields: tuple[str, ...] = ()
    estimated_minutes: int = 0


def validate_evaluation_plan(assignments: list[EvaluationAssignment], *,
                             max_minutes_per_evaluator: int,
                             adjudicator_id: str | None = None) -> dict:
    """盲検・自己評価禁止・負担上限・裁定者分離を検証する。"""
    _non_negative_int(max_minutes_per_evaluator, "max_minutes_per_evaluator")
    if max_minutes_per_evaluator == 0:
        raise ValueError("max_minutes_per_evaluator must be positive")
    if not assignments:
        raise ValueError("assignments must be non-empty")
    burden: dict[str, int] = {}
    seen_pairs: set[tuple[str, str]] = set()
    for item in assignments:
        case = _non_empty(item.case_id, "case_id")
        evaluator = _non_empty(item.evaluator_id, "evaluator_id")
        author = _non_empty(item.author_id, "author_id")
        _non_negative_int(item.estimated_minutes, "estimated_minutes")
        if evaluator == author:
            raise ValueError(f"self-evaluation forbidden: {case}")
        leaked = BLIND_HIDDEN_FIELDS.intersection(item.visible_fields)
        if leaked:
            raise ValueError(f"blind fields visible in {case}: {sorted(leaked)}")
        pair = (case, evaluator)
        if pair in seen_pairs:
            raise ValueError(f"duplicate assignment: {pair}")
        seen_pairs.add(pair)
        burden[evaluator] = burden.get(evaluator, 0) + item.estimated_minutes
    over = {e: m for e, m in burden.items() if m > max_minutes_per_evaluator}
    if over:
        raise ValueError(f"evaluator burden over cap: {over}")
    evaluators = set(burden)
    authors = {a.author_id for a in assignments}
    if adjudicator_id is not None:
        adjudicator = _non_empty(adjudicator_id, "adjudicator_id")
        # Why: 裁定者が評価者・作者と同一だと、不一致解消が自己正当化に
        # なる。最終判断はユーザーであり、裁定はその代替ではない。
        if adjudicator in evaluators or adjudicator in authors:
            raise ValueError("adjudicator must differ from evaluators/authors")
    return {
        "cases": len({a.case_id for a in assignments}),
        "evaluators": sorted(evaluators),
        "burden_minutes": burden,
        "max_minutes_per_evaluator": max_minutes_per_evaluator,
        "blind_hidden_fields": sorted(BLIND_HIDDEN_FIELDS),
        "final_decision_maker": "user",
        # Why: 計画の妥当性と、実際の盲検担保・判定品質は別である。
        "blindness_proven_in_operation": False,
    }


# --- 6. モデル配布形態・ライセンス判断材料 -----------------------------
# Why: ランタイムのライセンスとモデル重みのライセンス、配布形態ごとの
# 再配布可否・費用・更新経路は別問題である。不明を「可」と読み替えず、
# 形態ごとに判断材料と主張禁止範囲を分ける（未決・要公式確認）。
DISTRIBUTION_FORMS: dict[str, dict] = {
    "bundled_in_app": {
        "definition": "アプリにモデル重みを同梱して配布する",
        "redistribution_question": "重みの再配布条件とアプリ配布条件の両方",
        "cost_risks": ("配布容量", "ストア審査・更新配布"),
        "update_path": "アプリ更新と一体",
    },
    "download_on_first_use": {
        "definition": "初回利用時に公式配布元からダウンロードする",
        "redistribution_question": "取得先の利用条件と再配布に当たるか",
        "cost_risks": ("通信量", "配布元可用性", "改ざん検証"),
        "update_path": "モデル単体更新が可能（版管理が必須）",
    },
    "user_provided_file": {
        "definition": "ユーザーが入手したモデルファイルを取り込む",
        "redistribution_question": "アプリ側は再配布しないが利用条件確認は残る",
        "cost_risks": ("入手手順の負担", "不正ファイル取り込み"),
        "update_path": "ユーザー操作（自動更新なし）",
    },
    "sideload_apk": {
        "definition": "ストア外でAPKを配布・更新する",
        "redistribution_question": "同梱物全体の再配布条件",
        "cost_risks": ("更新経路の維持", "署名鍵管理", "信頼性説明"),
        "update_path": "自前更新経路の維持が必要",
    },
}


@dataclass
class DistributionAssessment:
    form: str
    verdict: str  # blocked_unknown_license / needs_official_check / material_ready
    reasons: list[str] = field(default_factory=list)
    claim_forbidden: list[str] = field(default_factory=list)


def assess_distribution(form: str, *, runtime_license: str | None,
                        weights_license: str | None,
                        redistribution_allowed: bool | None,
                        additional_cost_yen: int | None) -> DistributionAssessment:
    """配布形態の判断材料を整理する。採否は決めない（未決）。"""
    if form not in DISTRIBUTION_FORMS:
        raise ValueError(f"unknown distribution form: {form!r}")
    if additional_cost_yen is not None:
        _non_negative_int(additional_cost_yen, "additional_cost_yen")
    reasons: list[str] = []
    forbidden: list[str] = []
    runtime = runtime_license.strip() if runtime_license else None
    weights = weights_license.strip() if weights_license else None
    if not runtime:
        reasons.append("runtime license unknown")
    if not weights:
        reasons.append("weights license unknown")
    if redistribution_allowed is None:
        reasons.append("redistribution allowed unknown")
        forbidden.append("再配布可")
    elif redistribution_allowed is False:
        reasons.append("redistribution not allowed for this form")
        forbidden.append("再配布可")
    if additional_cost_yen is None:
        reasons.append("additional cost unknown")
        forbidden.append("追加費用ゼロ")
    elif additional_cost_yen > 0:
        reasons.append(f"additional cost {additional_cost_yen} yen")
        forbidden.append("追加費用ゼロ")
    if not weights or redistribution_allowed is not True:
        verdict = "blocked_unknown_license"
    elif reasons:
        verdict = "needs_official_check"
    else:
        verdict = "material_ready"
    # Why: 材料が揃っても公式条件確認とユーザー判断なしに配布可とは
    # 主張しない。ゼロ費用撤退範囲も未決のまま先取りしない。
    forbidden.append("配布形態の採用確定")
    return DistributionAssessment(form, verdict, reasons, forbidden)

