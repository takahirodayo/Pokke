#!/usr/bin/env python3
"""対応表JSONL検証スクリプト案（下書き・2026-12-13）。

使い方: python3 02-validate-correspondence.py <file.jsonl>
検証は形式・不変条件の一部のみ。内容の正しさ・証拠の十分性は判定しない。
「検証済み」件数や数える候補件数は報告するが、確定値として扱わない。
"""
import json
import sys
from collections import Counter

REQUIRED = [
    "schema_version", "record_id", "record_kind", "series", "title",
    "status", "evidence_status", "source_comment_id", "source_checked_at",
    "owner_candidate", "verifier_candidate", "dependencies", "packet",
    "related_packets", "fi_classification", "parent_record_id",
    "counting_candidate", "stop_scope", "note", "updated_at", "supersedes",
]
STATUSES = {"未対応", "対応中", "修正済み・証拠未確認", "検証済み", "保留（判断待ち）", "却下"}
KINDS = {"existing_finding", "fi_candidate"}
FI_CLASSES = {"独立実施", "子", "親", "統合候補別名", "横断ハーネス", "保留"}


def main(path: str) -> int:
    errors: list[str] = []
    records = []
    with open(path, encoding="utf-8") as f:
        for lineno, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                rec = json.loads(line)
            except json.JSONDecodeError as e:
                errors.append(f"{lineno}行目: JSON解釈失敗 {e}")
                continue
            if not isinstance(rec, dict):
                errors.append(f"{lineno}行目: オブジェクトではない")
                continue
            for field in REQUIRED:
                if field not in rec:
                    errors.append(f"{lineno}行目: 必須フィールド欠落 {field}")
            records.append(rec)

    ids = [r.get("record_id") for r in records]
    for rid, count in Counter(ids).items():
        if count > 1:
            errors.append(f"record_id重複: {rid} x{count}")
    id_set = set(ids)

    for rec in records:
        rid = rec.get("record_id")
        if not isinstance(rid, str) or not rid.strip():
            errors.append(f"record_id不正: {rid!r}")
        if rec.get("record_kind") not in KINDS:
            errors.append(f"{rid}: record_kind不正 {rec.get('record_kind')!r}")
        if rec.get("status") not in STATUSES:
            errors.append(f"{rid}: status不正 {rec.get('status')!r}")
        if rec.get("status") == "検証済み" and rec.get("evidence_status") != "確認済み":
            errors.append(f"{rid}: 検証済みだが証拠未確認")
        if rec.get("status") == "却下" and not str(rec.get("note") or "").strip():
            errors.append(f"{rid}: 却下だが理由（note）が空")
        if rec.get("record_kind") == "fi_candidate":
            if rec.get("fi_classification") not in FI_CLASSES:
                errors.append(f"{rid}: fi_classification不正 {rec.get('fi_classification')!r}")
            if rec.get("fi_classification") in {"親", "統合候補別名", "横断ハーネス"} \
                    and rec.get("counting_candidate"):
                errors.append(f"{rid}: 親/別名/ハーネスを数える候補にしている")
        for dep in rec.get("dependencies") or []:
            if dep not in id_set:
                errors.append(f"{rid}: 依存先が存在しない {dep}")
        parent = rec.get("parent_record_id")
        if parent is not None and parent not in id_set:
            errors.append(f"{rid}: 主親が存在しない {parent}")

    kinds = Counter(r.get("record_kind") for r in records)
    verified = sum(1 for r in records if r.get("status") == "検証済み")
    counting = sum(1 for r in records if r.get("counting_candidate") is True)
    print(f"総行数: {len(records)}（種類別: {dict(kinds)}）")
    print(f"検証済み: {verified}行")
    print(f"仮分類上の数える候補: {counting}行（確定値ではない）")
    if errors:
        print("エラー:")
        for e in errors:
            print(f"  - {e}")
        return 1
    print("形式検証: OK（内容・証拠の十分性は判定していない）")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print(__doc__)
        raise SystemExit(2)
    raise SystemExit(main(sys.argv[1]))
