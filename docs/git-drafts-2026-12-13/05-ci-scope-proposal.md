# CI対象整理案（下書き・2026-12-13）

状態：ローカル下書き。workflow変更は行っていない。
重要：みゅーちゃんはworkflowファイルのpushができない（GitHub Appにworkflows権限がなく403）。workflow変更の反映は、ユーザー明示承認に加えて、たかひろ自身のpushが必要。

## 現状（main 46efe8dで確認）
- workflowは `.github/workflows/fake-runtime.yml` のみ。
- trigger：mainへのpushとworkflow_dispatch（手動）。
- 実行内容：`python experiment/coordinator.py` のみ。アーティファクト `fake-runtime-result` を保存。
- 帰結：検証ブランチへのpushではCIは走らず、experiment/thr_0007の253件テスト、チャッピー検証ブランチのテスト、mobile-pwaのテストはいずれもCI対象外。「ローカル成功・CI未確認」が続く構造的理由はこれ。
- みゅーちゃんはActions実行結果を直接読めないため、CI成功の確認はチャッピー／たかひろ報告に依存する。

## 整理案（提案・未決）
案A（最小）：既存workflowに検証ブランチのpush triggerとthr_0007テスト実行を追加する。
- 利点：253件がCIで再現確認できる。変更が小さい。
- 注意：実験ブランチ名をworkflowに固定すると、ブランチ整理時に追随が必要。実験テストのCI成功を製品成立と誤読させない注記が必要。

案B（分離）：検証用workflowを新設し、Fake Runtime用と分ける。
- 利点：目的・対象・失敗時の意味が分離できる。PWAテスト（Node）も別ジョブにできる。
- 注意：workflowファイルが増え、たかひろpushの手間が増える。

案C（現状維持）：CI対象を広げず、ローカル成功＋報告で運用する。
- 利点：変更なし。実験の自由度が高い。
- 注意：「CI未確認」が常態化し、証拠の強さが上がらない。

みゅーちゃん推奨候補：案B。ただし採用判断はユーザーであり、推奨は確定ではない。

## workflow案下書き（案B想定・未反映）
ファイル名候補：`.github/workflows/thr-0007-verification.yml`
内容は同フォルダの `05-thr-0007-verification.yml.draft` を参照。要点：
- trigger：検証ブランチへのpush、pull_request、workflow_dispatch。
- ジョブ1：Python 3.12で `python -m unittest discover -s experiment/thr_0007 -v`。
- ジョブ2（任意）：Nodeでmobile-pwaテスト。対象ブランチにmobile-pwaが存在する場合のみ意味があるため、ブランチ条件の付け方は反映時に要検討。
- timeout、権限最小化（contents: read）、同時実行制御を含める。

## 未確認・注意
- Actions無料枠・課金上限の現在設定は未確認。公開リポジトリの標準ランナーは無料という過去調査があるが、反映前に公式・設定画面で再確認すること。
- workflow_dispatchで検証ブランチを指定実行した場合の対象コミット確認方法。
- CI成功はそのSHA・そのジョブ範囲の成功であり、R1〜R6受入・スマホ完結・実機成立の証明ではない。
