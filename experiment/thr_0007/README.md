# THR-0007 実施可能テスト（みゅーちゃん）

実機・モデル取得・追加費用なしで実施可能な範囲だけを検証する実験。
技術選定Fix・実装GOではない。実モデル品質・スマホ性能・発熱・電池・
背景制約・独立レビュー品質は証明しない。

対象:
- R1 人間介入: 停止要求・停止確認・Work中断の分離、無効遷移拒否
- DispatchUnknown: 自動再試行禁止、再開不可保持、二重Dispatch拒否
- R3 分離: メンバー別スナップショット、漏えい検出
- R4 復元: SQLite append-onlyイベント、重複拒否、状態再構成、不正JSON拒否
- R5 検証分離: ハッシュ形式検証と内容検証・人間受入の分離
- JSON厳密判定、ID生成の明示None分岐（テスト補正観点）
- R2 ハーネス: 埋め込み誤り発見・追随検出の測定器自体の動作

実行:
```
python3 -m unittest discover -s experiment/thr_0007 -v
```

## 未確定事項テスト追加（2026-12-13）

たかひろ指示により、未確定事項も実施可能範囲でテスト項目に加えた。
ここで定義した意味論は実験モデルの提案であり、仕様Fix・実装GOではない。

追加対象（test_undecided.py、18件。合計32件）:
- R1 承認・差し戻し・指示変更の分離、完了後拒否、未開始への停止確認拒否
- DispatchUnknown解消・人間照合（証跡・照合者必須、解消≠再実行、
  not_executed時のみActionIdを手放し自動再Dispatchしない）
- R3 間接漏えい（空白挿入・全角の正規化検出。言い換えは検出不可と明記）、
  欠落した共有参照の明示
- R4 ファイル永続化と再オープン復元、INSERT OR REPLACE迂回の遮断
  （PRAGMA recursive_triggers=ON）、payload入口検証と配列JSON拒否
- R5 内容検証・人間受入の分離（形式・内容OK前は人間受入不可）
- JSON重複キー・NaN/Infinity拒否、ID生成の不正戻り値・例外時fallback
- R2 誤検出測定、有害追随と正しい先行結論への追随の区別

最小修正の理由: 境界プローブで確認した穴（REPLACE迂回、NaN受理、
重複キー後勝ち、不正ID素通し、payload検証不足、欠落参照の黙殺）は
テストで記録するだけでは「厳密」「append-only」の主張が虚偽になるため、
実験モデルの範囲で塞ぎ、テストで固定した。製品コード・仕様の変更ではない。

未証明のまま: 実機、実モデル品質、ロード/切替/解放、RAM・発熱・電池・
背景制約、意味的漏えい検出、独立レビュー品質そのもの。CIは未確認
（workflowはmain pushのみで本ブランチのテストはCI対象外）。

## Coordinator end-to-end骨格追加（2026-12-13）

たかひろ指示により、みゅーちゃん検証ブランチで引き続き実装した。
個別契約が一連のワークフローとしてつながるかを検証する実験モデルで、
仕様Fix・技術選定Fix・製品実装GOではない。

追加対象（coordinator.py、test_coordinator_e2e.py 18件。合計50件）:
- MemberId/Role/RuntimeId/ModelId分離、モデル交換後も履歴・成果物保持
- Request作成のMessageId冪等性、内容違い再送の拒否、1通1宛先
- 訂正Messageは元Message参照の新規Messageで、受信だけで自動中断しない
- DeliverableId/Version分離、提出＝Work完了・受入ではない
- Round正常完了（必須全提出＋改訂版または理由付き改訂不要）と
  未完了終了の区別、初期見解の不変性
- 独立初期見解スナップショットに他者見解・提出状況・件数を含めない
- 人間途中介入（指示変更で承認リセット、停止要求/確認/再開の分離）
- DispatchUnknown未解消では再開不可・自動再試行禁止、照合解消後再開可
- ModelSlotによる単一モデル順次ロード・実行・解放、解放失敗時は
  次モデル起動を止める、漏えい検出時はロード前にDispatchを止める
- 順次実行のTrace記録（Member/Model/Runtime/ProcessRunId/
  入力スナップショットハッシュ/結果）
- 形式検証・内容検証・人間受入の分離をCoordinator経由で実施
- Coordinator破棄後の永続イベントからの再構築（Request/Work/
  Deliverable/Round/受入）、Version欠落の整合性異常検出
- Runtime出力の厳密JSON判定（末尾ゴミ・配列・重複キー・NaN拒否）

未証明のまま: 実機、実モデル品質、判断独立性、ロード/切替/解放の
実RAM・時間、発熱・電池・背景制約、意味的漏えい検出。
Fake Runtime応答は固定でありR2独立性の証拠にならない。
CIは未確認（workflowはmain pushのみで本ブランチはCI対象外）。

## 人間介入・Dispatch永続化とマニフェスト復元追加（2026-12-13）

たかひろ指示により、みゅーちゃん検証ブランチで引き続き実装した。
前回骨格でイベントに残らなかった停止・承認・指示変更・Dispatch状態を
永続化し、再構築で失われないことを検証する実験モデルで、
仕様Fix・技術選定Fix・製品実装GOではない。

追加対象（coordinator.py拡張、test_persistence_e2e.py 15件。合計65件）:
- ActionId一意性をCoordinator全体で管理（Workをまたぐ重複拒否、
  not_executed解消後も同一ActionId再利用拒否、新規IDでの再Dispatchは
  自動ではなく明示操作）
- Dispatch開始・Unknown・結果・人間照合解消のイベント永続化と復元
  （Unknown未解消では再開不可を再構築後も保持）
- 停止要求・停止確認・承認・差し戻し・指示変更（承認リセット含む）の
  永続化と復元、介入者の必須化
- バックアップ用マニフェスト（件数・連番・内容ハッシュ）出力と、
  改ざん・欠落・件数不一致・未知形式を拒否してから取り込む復元
  （署名鍵管理は未検証で含めない）

未証明のまま: 実機、実モデル品質、判断独立性、ロード/切替/解放の
実RAM・時間、発熱・電池・背景制約、意味的漏えい検出、署名付き
バックアップの鍵管理。CIは未確認（workflowはmain pushのみで
本ブランチはCI対象外）。

## 原子性・復元検証強化追加（2026-12-13）

たかひろ指示により、整理の間もみゅーちゃん検証ブランチ実装を進めた。
重点レビューPR-01〜PR-07の穴を実験モデルで塞ぐ追加で、
仕様Fix・技術選定Fix・製品実装GOではない。

追加対象（coordinator.py拡張、test_atomicity_restore.py 16件。合計81件）:
- PR-03原子性: append失敗時にメモリ状態を変更前へ戻し、永続化成功を
  遷移成立条件にする（Dispatch/Work状態/成果物提出で検証）
- PR-01復元遷移検証: completed->in_progress、DispatchStartedなしUnknown、
  必須payload欠落、必須見解なしRound完了を復元時に拒否
- PR-02照合対象照合: DispatchUnknown解消・結果・UnknownのActionId不一致拒否
- PR-05成果物照合: 復元時に内容とsha256を照合。鍵なしハッシュ再計算型
  改ざんは検出できないことを明示テストで残し、真正性を主張しない
- PR-06/PR-07マニフェスト厳密化: count=True、必須キー欠落、payload非
  オブジェクトを検証エラーとして拒否。未知イベントは黙殺せず拒否
- 復元範囲拡大: CorrectionSent、MemberRunCompleted（ProcessRunId連番）、
  モデル交換、メンバー履歴・共有ワークスペースをイベントから復元
  （Context本文永続化範囲は未合意の実験モデル提案）

未証明のまま: 実機、実モデル品質、判断独立性、ロード/切替/解放の
実RAM・時間、発熱・電池・背景制約、意味的漏えい検出、署名付き
バックアップの鍵管理・真正性。CIは未確認（workflowはmain pushのみで
本ブランチはCI対象外）。

## 限界まで追加（2026-12-13）

たかひろ指示「もっと進めよっか、みゅーちゃんの限界まで」により、
実機・実モデル・追加費用なしで検証可能な契約を可能な限り追加した。
実験モデルの提案であり、仕様Fix・技術選定Fix・製品実装GOではない。

追加モジュール:
- policy.py: Policy/Approval分離、デフォルト拒否、副作用は承認必須を
  強制、承認の引数ハッシュ束縛・一回限り・期限、推論の不明と
  副作用の不明（UnknownKind）の分離、決定的拒否と曖昧失敗の区別
- runtime_port.py: 成功／確定失敗／不明の3値、タイムアウトは不明、
  キャンセル要求・確認・不明の分離とキャンセル後Session破棄、
  closeとメモリ解放確認の分離、切替時ピークRAM保守的見積り
- measurement.py: Wilson信頼区間、合格／不合格／判定不能の3判定
  （点推定80%でも小標本は判定不能）、重大見逃しハード条件、
  必要試行数見積り、評価者負担総量、Cohen's kappa
- registry.py: 系譜・蒸留教師による相関疑い、系譜不明は未証明、
  重みライセンス不明では配布可と主張しない、ストレージ予算、
  端末RAMと主張範囲の結び付け

Coordinator拡張:
- dispatch_tool_call: Policy/Approval→Action→Dispatch管理経路。
  承認なし・引数差し替え・未登録はDispatch前に停止し実行しない。
  決定的拒否=failed、曖昧失敗=副作用Unknown＋自動再試行禁止。
  ActionId重複時は承認を消費しない
- recover_inflight_dispatches: Dispatch開始Commit後・確認前クラッシュを
  再起動時にUnknownへ移し人間照合キューへ。冪等。unknown_queueで可視化
- record_context_snapshot / verify_snapshot: 本文永続化時のみ再現可能と
  明示し、ハッシュのみは照合不能として返す
- request_deletion / export_redacted_manifest: append-onlyと削除要求の
  衝突を明示し、削除要求をイベント化、エクスポート本文だけ伏せる
  （完全削除の証明ではない）
- export_signed_manifest / import_signed_manifest: HMAC署名で
  ハッシュ再計算型改ざんも検出。鍵管理自体は未検証
- EventStore並行append直列化（4スレッド×50件で連番一意性確認）
- 決定的シードファズ（200試行×30操作）でUnknown自動再試行禁止と
  再開不可保持が崩れないことを確認
- test_scenario.py: 依頼→設計→独立見解→人間介入→ツールUnknown照合→
  改訂→検証・受入→署名バックアップ→復元の一続きシナリオ

テスト: 合計129件成功（ローカル。既存81＋advanced44＋scenario4）。

未証明のまま: 実機、実モデル品質・日本語品質、判断独立性そのもの、
ロード/切替/解放の実RAM・時間、発熱・電池・背景制約、意味的漏えい
検出、低スペック成立性、追加費用ゼロ継続運用、署名鍵管理、完全削除。
CIは未確認（workflowはmain pushのみで本ブランチはCI対象外）。

追加（2026-12-13 境界・整合）:
- test_boundary.py: 空ID・request_id上書き・未知宛先/Work/作者・
  NaN payload・型すり抜け（bool/負数）等の入口検証32件
- DESIGN_ALIGNMENT.md: THR-0004/DDL v2整合表、Trace正本範囲表、
  イベントカタログ26種、Phase開始・終了・撤退・差し戻し条件、
  P0未決事項と判断材料。提案・未合意
- 最小修正: coordinator入口検証、core payload strict JSON化、
  measurement/registry/runtime_portの負数・型検証

追加（2026-12-13 封筒・受入連鎖・R1測定）:
- coordinator.py: 全イベントへ封筒（occurred_at/recorded_at UTC、
  source_kind/source_id、schema_version=1）付与、注入可能時計、
  EVENT_CATALOG 26種をコード側候補正本化、Acceptance置換連鎖
  （initial/recheck_replacement/additional、有効判断導出、衝突可視化）
- intervention.py: R1介入測定ハーネス（段階分離、未完了を成功に
  数えない、p50/p95/max、予算超過件数。予算は提案）
- test_envelope_acceptance.py: 封筒境界、カタログ文書↔コード自動照合、
  受入連鎖、R1測定、決定的ファズ拡張34件
- DESIGN_ALIGNMENT.md 第7節: 反映内容とP0/P1判断材料を追加
- テスト: 合計195件成功（ローカル。既存161＋34）
- CIは未確認（workflowはmain pushのみで本ブランチはCI対象外）。
  提案・未合意であり、設計合意・仕様Fix・技術選定Fix・実機検証・
  製品実装GOではない

追加（2026-12-13 Message例外・分離・互換性・前提条件）:
- governance.py: Message原則例外定義（一斉指示は宛先ごと分解、
  システム通知は人間表示専用、理由必須）、未知イベント型と
  未知SchemaVersionの分類・upcast候補（封筒捏造禁止）、
  オフライン局面分割（初回取得/運用/更新）、ストレージ開始前
  前提条件（内訳＋予備、不足時は開始せず不足分可視化）、
  P0-1〜P0-12ごとの停止範囲・継続範囲・判断者
- coordinator.py: send_broadcast_instruction /
  send_system_notice、イベント2種追加（カタログ28種）、
  複数宛先型拒否、approval_acceptance_status分離表示、
  復元拒否理由への分類明示
- intervention.py: R1測定区間定義（ui_tap別区間、requested=
  Core受付永続化が開始点、confirmed=確認表示可能が終了点、
  種別別confirmed意味）
- test_governance.py: 上記25件
- DESIGN_ALIGNMENT.md 第8節に全文整理
- テスト: 合計220件成功（ローカル。既存195＋25）
- CIは未確認（workflowはmain pushのみで本ブランチはCI対象外）。
  提案・未合意であり、設計合意・仕様Fix・技術選定Fix・実機検証・
  製品実装GOではない

追加（2026-12-13 運用境界）:
- operations.py: 代理実行の記録主体分離（principal/executor/recorder、
  委任範囲・期限・自己承認禁止）、単調時計と順序正本
  （EventSequenceが正本、壁時計は表示用、boot跨ぎ比較禁止）、
  ストレージ不足復旧手順（Dispatch停止→正本保全→派生のみ解放→
  前提再確認→再開、正本自動削除なし）、削除とappend-only衝突の
  方式比較（tombstone/crypto_shredding/compaction/physical_rewrite、
  主張範囲付き・方式未決）、評価者負担・盲検運用設計
  （隠す項目・自己評価禁止・負担上限・裁定者分離）、
  モデル配布形態・ライセンス判断材料（形態別・不明は主張禁止）
- test_operations.py: 上記33件
- DESIGN_ALIGNMENT.md 第9節に全文整理。v0.3本文は変更なし
- テスト: 合計253件成功（ローカル。既存220＋33）
- CIは未確認（workflowはmain pushのみで本ブランチはCI対象外）。
  提案・未合意であり、設計合意・仕様Fix・技術選定Fix・実機検証・
  製品実装GOではない
