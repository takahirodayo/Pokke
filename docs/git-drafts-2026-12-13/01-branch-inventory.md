# Gitブランチ棚卸し表（下書き・2026-12-13）

状態：ローカル下書き。ブランチ削除・統合・マージ・PR作成は行っていない。分類は提案であり、実施はユーザー明示承認が必要。
確認方法：GitHub読み取りツールで既知9ブランチのHEADとコミット履歴（各最大100件）を確認。全ブランチ一覧の取得は行っていないため、未知ブランチの有無は未確認。
リポジトリ：takahirodayo/Pokke（Public、default branch main、open PR 0件、open issue 0件を2026-12-13確認）

| ブランチ | HEAD | 履歴件数* | 目的 | mainとの差分概要 | 分類案 | 理由・注意 |
|---|---|---:|---|---|---|---|
| main | 46efe8d2fab26ac8d14a68053280d04dee8040c2 | 6 | 正式な土台。Fake Runtime実験とworkflow | 基準 | 保持 | 検証作業は未反映。READMEは構想段階記述のまま |
| experiment/thr-0007-myuchan-feasible-tests | 2ed722f80bb48d5b954de7766369f8cd0ab4e4c7 | 16 | みゅーちゃん検証。253件ローカルテスト、CI未確認 | main分岐後に実験モデル・テスト・DESIGN_ALIGNMENT等を追加。正確なファイル差分は未取得 | 保持（統合候補だが要判断） | Core契約の実験証跡。main統合は仕様Fix・実装GOと混同され得るため、統合する場合は実験範囲明記が必須 |
| experiment/thr-0007-chappy-verification | 61fc234e136c7ec8fe7a95e0a012ffc78a1ab0d6 | 11 | チャッピー検証。adversarial 13件、expectedFailure 6件 | 0365acbから分岐。みゅーちゃん側で一部解消済みの穴を含む | 保持（統合前に差分整理必須） | そのまま統合すると解消済み穴の再混入・重複の恐れ。統合候補は差分整理後 |
| feature/mobile-pwa-local-app | 66f196dac2d7f69ab351b09f0937e54f47513b54 | 24 | AI部分を除くスマホPWA試作。LAN HTTP起動修正済み | mobile-pwa一式。実機起動成功は確認済み、遷移・保存・再起動保持は未確認 | 保持（統合候補だが要判断） | 試作の限定許可範囲。createId(undefined)テスト補正が未実施。製品実装GOではない |
| experiment/thr-0006-phase2 | 833a95afdcd8e1edc639b5b6a899b5329d4eb2b7 | 17 | Fake Runtime段階2。最終CI成功はチャッピー報告 | Fake Runtime拡張、SQLite候補検証等 | 保持（履歴） | 実験証跡。削除するとCI対象コミットへの参照が追いにくくなる |
| experiment/thr-0006-negative-control | 14a8e46c4753a84285f9245e81f8ee0b3dd3874a | 8 | CI負の対照実験（意図的失敗） | 負の対照用workflow・実験 | 保持（履歴）／削除候補は要判断 | 意図的失敗の証跡。削除可否は証跡保持方針の判断が必要 |
| design/mobile-ui/inbox-first | c05a5988898f23995716728b5d0b139733cc8d44 | 8 | モバイルUI案A | SVGワイヤーフレーム＋README | 保持（設計履歴） | 3案比較の履歴。採用案決定後に整理判断 |
| design/mobile-ui/workspace-dashboard | 7bf4e35359a2f99077a381d29860b5ebcccf5888 | 8 | モバイルUI案B | SVGワイヤーフレーム＋README | 保持（設計履歴） | 同上 |
| design/mobile-ui/conversation-hub | d86290f78114af6d1669e73acb1512915c69e574 | 8 | モバイルUI案C | SVGワイヤーフレーム＋README | 保持（設計履歴） | 同上 |

*履歴件数はHEADから辿れるコミット数（最大100件取得）。mainとの ahead/behind の正確な数値ではない。mainは6件で、他ブランチは共通祖先609bfaeを含む。

## 分類の考え方（提案）
- 保持：実験証跡・設計履歴・試作として参照価値があるもの。現時点で削除候補と断定できるブランチはない。
- 統合候補：検証ブランチとPWAブランチ。ただし統合は「実験・試作の取り込み」であり、仕様Fix・技術選定Fix・製品実装GOではないことをコミット・READMEに明記する必要がある。統合順序・範囲はユーザー判断。
- 削除候補：現時点ではなし。negative-controlとmobile-ui 3案は、証跡保持方針とUI採用判断が決まってから削除可否を判断する候補。

## 未確認
- 全ブランチ一覧（未知ブランチの有無）
- 各ブランチの正確なファイル差分・行数
- ブランチ保護ルールの有無
- Actions実行結果（みゅーちゃんは直接読めない。CI成功主張はチャッピー／たかひろ報告に依存）

## 実施に必要な承認
ブランチ削除・統合・mainマージ・PR作成はいずれもユーザー明示承認が必要。本表は下書きであり実施許可ではない。
