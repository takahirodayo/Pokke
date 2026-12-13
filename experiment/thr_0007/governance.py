"""Message例外・互換性・オフライン/ストレージ前提・P0停止範囲の実験モデル。

Why: V03レビュー追加指摘（Message原則の例外定義、未知イベント型と
未知SchemaVersionの区別、オフライン定義の分割、ストレージ不足の
前提条件化、P0ごとの停止範囲明示）を、文章だけでなく決定的に
検証できる形にする。ここで定義する意味論は実験モデルの提案であり、
設計合意・仕様Fix・技術選定Fix・実機検証・製品実装GOではない。
実機の容量・通信・配布経路の成立は証明しない。
"""
from __future__ import annotations

# --- Message原則と例外 -------------------------------------------------
# Why: 原則（1通1宛先、送信済み不変、訂正は元参照の新規Message）を
# 例外で骨抜きにしないため、例外は種類ごとに条件と禁止事項を固定する。
# 例外に該当しない一斉送信・編集・削除は経路自体を作らない。
MESSAGE_PRINCIPLE = {
    "one_recipient_per_message": True,
    "sent_message_immutable": True,
    "correction_is_new_message_referencing_original": True,
    "receipt_alone_does_not_auto_interrupt_work": True,
}

MESSAGE_EXCEPTIONS: dict[str, dict] = {
    "broadcast_instruction": {
        "definition": "人間の一斉指示。UI上は1操作でも、記録は宛先ごとに"
                      "分解した個別Message（各1宛先、共通broadcast_id）とする",
        "conditions": ("recipients_non_empty", "recipients_unique",
                       "recipients_all_registered_members", "reason_required"),
        "prohibitions": ("single_message_with_multiple_recipients",
                         "auto_create_work", "hide_recipient_list_from_human"),
        "effect": "各宛先への指示Messageとして記録されるだけで、Workは"
                  "自動作成されない。受信だけで作業は自動開始・中断しない",
    },
    "system_notice": {
        "definition": "システム通知。人間への表示専用で、メンバー宛の"
                      "指示Messageではない",
        "conditions": ("reason_required", "body_required"),
        "prohibitions": ("address_to_member_as_instruction",
                         "trigger_work_or_dispatch",
                         "be_correction_target_as_if_request"),
        "effect": "人間表示とTrace記録のみ。依頼・訂正・承認・受入の"
                  "いずれの代替にもならない",
    },
}


def validate_message_exception(kind: str, *, reason: str | None) -> dict:
    """Why: 例外経路は理由なしに使えない。理由が残らない例外は
    原則違反と区別できなくなるため、入口で拒否する（提案）。"""
    if kind not in MESSAGE_EXCEPTIONS:
        raise ValueError(f"unknown message exception kind: {kind!r}")
    if not (reason or "").strip():
        raise ValueError(f"message exception {kind} requires reason")
    return MESSAGE_EXCEPTIONS[kind]


# --- 未知イベント型と未知SchemaVersionの区別・upcast候補 ----------------
# Why: 「知らないイベント」と「知っているイベントの知らない版」は
# 対処が違う。前者は意味が分からず変換不能、後者は移行関数（upcast）
# の候補になり得る。混同すると、変換可能なものを捨てるか、意味不明な
# ものを黙って読み飛ばすかのどちらかになる。
SUPPORTED_SCHEMA_VERSIONS = {1}
LEGACY_SCHEMA_VERSION = 0


def classify_restore_anomaly(event_type: str, schema_version: object,
                             known_event_types: set[str]) -> dict:
    """復元時の異常を分類する。正常（既知型・対応版/legacy）はok。"""
    known_type = event_type in known_event_types
    if type(schema_version) is not int:
        return {"classification": "invalid_schema_version_type",
                "known_event_type": known_type, "upcast_candidate": False,
                "action": "reject"}
    if schema_version == LEGACY_SCHEMA_VERSION:
        return {"classification": "legacy_v0" if known_type
                else "unknown_event_type_legacy",
                "known_event_type": known_type,
                "upcast_candidate": known_type,
                "action": "accept_as_legacy" if known_type else "reject"}
    supported = schema_version in SUPPORTED_SCHEMA_VERSIONS
    if known_type and supported:
        return {"classification": "ok", "known_event_type": True,
                "upcast_candidate": False, "action": "accept"}
    if known_type and not supported:
        # 既知型の未知版: 将来版はdowncast不能。過去版ならupcast候補。
        future = schema_version > max(SUPPORTED_SCHEMA_VERSIONS)
        return {"classification": "unknown_future_schema_version" if future
                else "unknown_past_schema_version",
                "known_event_type": True,
                "upcast_candidate": not future,
                "action": "reject"}
    if not known_type and supported:
        return {"classification": "unknown_event_type",
                "known_event_type": False, "upcast_candidate": False,
                "action": "reject"}
    return {"classification": "unknown_event_type_and_schema_version",
            "known_event_type": False, "upcast_candidate": False,
            "action": "reject"}


def upcast_legacy_v0(event_type: str, payload: dict,
                     known_event_types: set[str], *,
                     supplied_envelope: dict | None = None) -> dict:
    """legacy v0（封筒なし）→v1 のupcast候補（提案・未合意）。

    Why: 封筒（時刻・主体）は後から捏造できない。呼び出し側が
    出所明示の封筒を供給した場合だけ付与し、upcast_fromを残す。
    供給がなければ変換せず拒否する。未知型・将来版は変換対象外。
    """
    if event_type not in known_event_types:
        raise ValueError(f"cannot upcast unknown event type: {event_type}")
    if any(k in payload for k in ("occurred_at", "recorded_at",
                                   "source_kind", "source_id",
                                   "schema_version")):
        raise ValueError("payload is not legacy v0 (envelope present)")
    if not supplied_envelope:
        raise ValueError("upcast requires supplied envelope; "
                         "time/source must not be fabricated")
    required = ("occurred_at", "recorded_at", "source_kind", "source_id",
                "envelope_provenance")
    missing = [k for k in required if not supplied_envelope.get(k)]
    if missing:
        raise ValueError(f"supplied envelope missing: {missing}")
    converted = dict(payload)
    for key in ("occurred_at", "recorded_at", "source_kind", "source_id"):
        converted[key] = supplied_envelope[key]
    converted["schema_version"] = 1
    converted["upcast_from_schema_version"] = LEGACY_SCHEMA_VERSION
    converted["envelope_provenance"] = supplied_envelope["envelope_provenance"]
    return converted


# --- オフライン定義の分割 ----------------------------------------------
# Why: 「オフラインで動く」を一括りにすると、初回モデル取得に通信が
# 要ることや更新経路の通信が隠れる。局面ごとに通信要否と、通信なしで
# 主張できる範囲を分ける。いずれも実機・配布経路の証明ではない。
OFFLINE_PHASES: dict[str, dict] = {
    "initial_acquisition": {
        "definition": "アプリ・モデル重みの初回取得",
        "network_may_be_required": True,
        "offline_claim": "主張しない。取得経路・通信量・費用は配布形態の"
                         "P0判断に依存する",
        "must_not": "初回取得の通信・費用を「オフライン動作」の主張から隠す",
    },
    "operation": {
        "definition": "取得済みモデルでの日常の協議・記録・受入",
        "network_may_be_required": False,
        "offline_claim": "通信なしでCore記録・順次推論が回ることが"
                         "スマホ完結の主張範囲（実機未証明）",
        "must_not": "無料API・PC補助を必須経路に入れてオフライン主張を維持する",
    },
    "update": {
        "definition": "アプリ・モデル・基準データの更新とロールバック",
        "network_may_be_required": True,
        "offline_claim": "主張しない。更新失敗時に旧版で運用継続できるかは"
                         "別途検証項目",
        "must_not": "更新必須化で旧版を即時使用不能にする（提案）",
    },
}


def offline_requirement(phase: str) -> dict:
    if phase not in OFFLINE_PHASES:
        raise ValueError(f"unknown offline phase: {phase!r}")
    return dict(OFFLINE_PHASES[phase])


# --- ストレージ不足の前提条件 ------------------------------------------
def _check_bytes(value: object, name: str) -> int:
    if type(value) is not int or value < 0:
        raise ValueError(f"{name} must be a non-negative int (bytes)")
    return value


def check_storage_precondition(*, available_bytes: int,
                               required_bytes: dict[str, int],
                               reserve_bytes: int = 0) -> dict:
    """開始前ストレージ前提条件（提案）。

    Why: モデル配置・イベント蓄積・バックアップは容量不足で途中失敗
    すると部分状態を残す。開始前に内訳（モデル/イベント/成果物/
    バックアップ等）と予備容量を明示し、不足なら開始せず不足分を
    可視化する。実機の空き容量取得方法・他アプリとの競合は未検証。
    ちょうど足りる場合は予備込みで足りる場合のみ開始可とする。
    """
    available = _check_bytes(available_bytes, "available_bytes")
    reserve = _check_bytes(reserve_bytes, "reserve_bytes")
    if not required_bytes:
        raise ValueError("required_bytes breakdown required")
    breakdown = {k: _check_bytes(v, f"required_bytes[{k}]")
                 for k, v in required_bytes.items()}
    total_required = sum(breakdown.values()) + reserve
    shortfall = max(0, total_required - available)
    return {
        "can_start": shortfall == 0,
        "available_bytes": available,
        "breakdown": breakdown,
        "reserve_bytes": reserve,
        "total_required_bytes": total_required,
        "shortfall_bytes": shortfall,
        "action": "start" if shortfall == 0 else "do_not_start_and_notify_human",
        "claim_limit": "前提条件の判定のみ。実機容量・競合・劣化は未検証",
    }


# --- P0ごとの停止範囲 ----------------------------------------------------
# Why: 判断待ちを全体停止にすると進められる作業まで止まり、逆に
# 停止範囲が曖昧だと未決事項を先取りして進む。P0ごとに「止める範囲」
# と「続けてよい範囲」を明示する（提案・未合意）。最終判断はユーザー。
P0_STOP_SCOPES: list[dict] = [
    {"id": "P0-1", "item": "条件付き合格の可否とR2/R6ハードゲート",
     "stops": "合格判定の確定、実機結果の合否主張",
     "continues": "測定ハーネス、判断材料整理、実験モデル検証",
     "decision_owner": "user"},
    {"id": "P0-2", "item": "評価者体制・負担上限・盲検担保",
     "stops": "試行数の確定、評価実施",
     "continues": "負担見積り、ケース設計案、盲検手順案",
     "decision_owner": "user"},
    {"id": "P0-3", "item": "対象端末範囲と主張範囲",
     "stops": "R6成立の一般化主張、低RAM対応の確定",
     "continues": "端末別計測項目定義、主張文言の候補整理",
     "decision_owner": "user"},
    {"id": "P0-4", "item": "系譜不明モデルの扱い",
     "stops": "系譜不明モデルでのR2判定",
     "continues": "系譜確認方法の調査、Registry分類の検証",
     "decision_owner": "user"},
    {"id": "P0-5", "item": "配布形態と費用境界（初回取得・更新含む）",
     "stops": "配布開始、モデル取得の実行、費用ゼロの最終主張",
     "continues": "ライセンス切り分け、オフライン局面定義、容量前提条件",
     "decision_owner": "user"},
    {"id": "P0-6", "item": "ゼロ費用不成立時の撤退範囲",
     "stops": "全体中止・継続の先取り確定",
     "continues": "自動化層と記録・受入価値の分離整理（未決のまま保持）",
     "decision_owner": "user_at_that_time"},
    {"id": "P0-7", "item": "製品AIメンバー数（3者固定にしない）",
     "stops": "なし（3者固定にしないことが確定済み）",
     "continues": "人数可変前提の設計・検証",
     "decision_owner": "decided"},
    {"id": "P0-8", "item": "脅威モデル・削除・署名鍵管理",
     "stops": "真正性保証の主張、完全削除の主張",
     "continues": "破損検出限定のバックアップ、削除要求記録、伏せ字",
     "decision_owner": "user"},
    {"id": "P0-9", "item": "Context本文永続化",
     "stops": "本文永続化の製品確定、入力事後検証の主張確定",
     "continues": "ハッシュ記録、再現可否の明示、漏えい検出検証",
     "decision_owner": "user"},
    {"id": "P0-10", "item": "未知イベント互換性・SchemaVersion移行",
     "stops": "版上げ時の復元可否確定、マイグレーション実施",
     "continues": "未知型/未知版の分類、upcast候補、拒否（Fail Closed）",
     "decision_owner": "user"},
    {"id": "P0-11", "item": "Message原則の例外範囲",
     "stops": "例外の製品確定、一斉指示・システム通知の本番運用",
     "continues": "例外定義の実験モデル反映とテスト",
     "decision_owner": "user"},
    {"id": "P0-12", "item": "R1測定の開始・終了点と予算値",
     "stops": "R1合否判定、予算値の基準化",
     "continues": "区間定義、測定ハーネス、予算候補の提示",
     "decision_owner": "user"},
]


def p0_stop_scope(p0_id: str) -> dict:
    for entry in P0_STOP_SCOPES:
        if entry["id"] == p0_id:
            return dict(entry)
    raise ValueError(f"unknown P0 id: {p0_id!r}")
