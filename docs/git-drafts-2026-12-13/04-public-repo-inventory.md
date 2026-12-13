# 公開リポジトリ棚卸し継続（下書き・2026-12-13）

状態：読み取り確認の記録。リポジトリ設定変更は行っていない。Private化・課金上限変更等はユーザー承認が必要。
対象：takahirodayo/Pokke（ID 1492530803、Public、2026-12-11に公開化）

## 今回確認した範囲（2026-12-13）
- GitHubコード検索（default branch対象）で以下を検索し、結果を確認した。
  - api_key：0件（incomplete_results=false）
  - password：0件（incomplete_results=false）
  - secret：0件（incomplete_results=false）
  - token：0件（incomplete_results=false）
  - gmail：0件（incomplete_results=false）
  - BEGIN PRIVATE：0件（incomplete_results=false）
  - notion：1件。docs/README.md の「正式な仕様はNotion正本を参照」という参照文のみで、URL・ID・本文転載は含まれていなかった。
- open PR 0件、open issue 0件。
- 既知9ブランチのHEADコミットを確認。author emailはGitHub noreply形式。

## 結論として言えること／言えないこと
- 言えること：上記検索範囲・検索語では、秘密情報らしい文字列は見つからなかった。
- 言えないこと：「秘密情報なし」とは結論できない。理由は以下。
  - コード検索はdefault branchが対象で、全ブランチ・全履歴の差分スキャンは未完了。
  - 検索語に一致しない形式の秘密情報（分割・符号化・別名・画像内・バイナリ内）は検出できない。
  - コミットメッセージ・PR・issue・Actionsログ・アーティファクトは検索対象外。
  - 公開期間中に第三者が閲覧・cloneした可能性は否定できず、後からPrivate化しても取り消せない。

## 残りの棚卸し候補（読み取り・下書き範囲）
1. 全ブランチのファイル一覧と、設定ファイル・環境ファイルらしい名前（.env、credentials、*.pem、*.key等）の有無確認。
2. 全履歴のコミットメッセージ走査（秘密情報・個人情報らしい文字列）。
3. Actionsの権限設定・課金上限（$0設定か否か）の確認材料整理。みゅーちゃんはActions結果を直接読めないため、設定画面の確認はたかひろ操作が必要な可能性がある。
4. 公開を継続するかPrivate化するかの判断材料整理（公開の利点：Actions無料枠等／欠点：設計・議論内容の公開範囲）。

## 実施に必要な承認
Private化、Actions課金上限変更、履歴書き換え（force push等）はユーザー明示承認が必要。万一秘密情報が見つかった場合は、削除より先に該当キーの失効・ローテーションが優先であり、その判断もユーザーに仰ぐ。
