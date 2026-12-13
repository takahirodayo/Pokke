# Git対応下書き一式 索引（2026-12-13）

状態：ローカル下書き・読み取り確認まで。Notion本文編集は保留中のため触っていない。コード変更・コミット・push・PR作成・ブランチ削除・マージ・workflow変更は行っていない。いずれの実施もユーザー明示承認が必要（workflowは加えてたかひろ自身のpushが必要）。

1. `01-branch-inventory.md` — ブランチ棚卸し表（既知9ブランチ、HEAD・目的・差分概要・分類案）。削除候補と断定できるものは現時点でなし。
2. `02-correspondence-jsonl-spec.md` — 対応表JSONL雛形（173行＋FI43候補行の必須フィールド・不変条件・検証ルール）。
   - `02-correspondence-sample.jsonl` — 代表7行のサンプル（実データ転記は未実施）。
   - `02-validate-correspondence.py` — 検証スクリプト案。サンプルでローカル実行確認済み（形式OK、検証済み0行）。不正入力ではエラー終了することも確認済み。
3. `03-readme-current-state-draft.md` — README現在地更新文案（検証端末指定済み、主張範囲、検証済み0行、FI未実施、7パケット採用、個別判断未承認）。
4. `04-public-repo-inventory.md` — 公開リポジトリ棚卸し継続（検索範囲明記。「秘密情報なし」とは結論しない）。
5. `05-ci-scope-proposal.md` — CI対象整理案（案A最小／案B分離／案C現状維持。推奨候補は案B、未決）。
   - `05-thr-0007-verification.yml.draft` — workflow案下書き（未反映）。
6. `06-pwa-test-fix-proposal.md` — PWAテスト修正案・差分案（createId(undefined)→createId(null)。適用は承認必要）。
