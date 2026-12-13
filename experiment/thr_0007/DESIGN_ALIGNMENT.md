# THR-0007 整合表・Trace正本範囲・Phase条件・P0判断材料（みゅーちゃん整理 v0.1）

状態: 提案・未合意。設計合意・仕様Fix・技術選定Fix・実機検証許可・
製品実装GOではない。最終判断はユーザー。
前提確定事項: 製品AIメンバー数は3者固定にしない（現在の開発体制と
製品要件を分ける）。ゼロ費用不成立時の撤退範囲は未決であり、
全体中止を先取りしない。

## 1. THR-0004 / DDL v2 整合表

THR-0004（概念）・DDL v2（構造レビュー通過、実ランタイム未完了）と、
検証ブランチ実験モデル（core.py EventStore / coordinator.py）の照合。

| 項目 | THR-0004/DDL v2 | 実験モデル現状 | 判定 | 対応案 |
|---|---|---|---|---|
| append-only | 追記専用、過去書き換え禁止 | UPDATE/DELETEトリガー＋recursive_triggers=ONでREPLACE迂回遮断 | 整合 | 維持。直接SQLは信頼境界外である旨を明記 |
| 現在状態の再構築 | イベント履歴から再構築が基本候補 | Coordinator.reconstructで再構築、遷移・必須・照合検証あり | 整合 | メンバー登録だけは設定再投入（イベント外）である差分を明記 |
| EventId | イベント自体の識別、必須 | evt-連番をCoordinatorが採番、UNIQUE制約 | 部分整合 | 連番採番は再構築時の_event_seq復元に依存。UUID化は選択可能な方式 |
| EventSequence | 記録順。発生順・因果と区別 | seq AUTOINCREMENT、loadはseq順 | 整合 | 維持 |
| MessageId | メッセージ識別・重複追跡、直接属性候補 | payload内。messages辞書で冪等性・内容違い拒否 | 部分整合 | 列化するかpayload内かは未決。部分インデックス要否も未決 |
| ActionId | 外部操作の識別・照合、直接属性候補 | payload内。used_action_idsで全体一意、再利用拒否 | 部分整合 | 同上。照合クエリ性能は実機未測定 |
| CorrelationId | 関連処理をまとめる、必須NOT NULL、Round識別子に再利用しない | payload内に常時付与、Round IDとは別 | 部分整合 | 列化とNOT NULL制約はDDL側に未反映 |
| CausationEventId | 直接因果元、FKなし任意、欠落は警告 | payload内に任意付与（多くはNone） | 部分整合 | 付与規則（どの操作が何を因果元とするか）未定義 |
| OccurredAt / RecordedAt | 発生時刻と記録時刻を区別、UTC ISO 8601 | どちらも保持していない | 不整合 | 時刻変更・順序逆転の扱いと合わせてPhase 1契約で定義が必要 |
| SourceKind / SourceId | human/agent/system＋安定ID | 保持していない（by等のpayload項目で代替） | 不整合 | 自己申告とシステム観測の区別（THR-0004未決）に直結 |
| SchemaVersion | 必須属性候補 | 保持していない | 不整合 | 未知イベント拒否とセットで、互換性方針が未決 |
| Payload検証 | EventTypeごとの必須属性をアプリ側検証 | WorkStateChangedのみ入口検証、復元時は全種必須キー検証 | 部分整合 | 入口検証を全種へ広げるか復元時検証で足りるか未決 |
| Payload形式 | json_validかつobject | CHECK制約＋入口でstrict JSON化（NaN等拒否） | 整合 | 維持 |
| 空文字拒否 | 空白含めCHECK（tab/LF等） | event_id/event_typeのstrip拒否のみ | 部分整合 | DDL側CHECKとアプリ側検証の二重化範囲が未決 |
| 外部操作の区別 | 意図記録・Dispatch結果・後続観測を区別、Unknownを決めつけない | DispatchStarted/Result/Unknown/Resolved、ToolCallDispatched/Outcome | 整合 | ActionDispatchRequested相当はDispatchStartedが兼ねる差分を明記 |
| 初期イベント候補7種 | MessageReceived等は初期候補で確定ではない | 実験モデルは26種（下記カタログ） | 差分あり | 対応付け: MessageReceived→RequestCreated/CorrectionSent、MessageProcessingStarted/Completed→対応なし（MemberRunCompletedが近いが別概念）、ActionDispatchRequested→DispatchStarted、ActionDispatchResult→DispatchResult、ActionOutcomeObserved→ToolCallOutcome/DispatchUnknownResolved、WorkStateChanged→同名 |
| 未知・矛盾・遅延イベント | 未決 | 未知種別は復元拒否（黙殺しない） | 提案先行 | 前方互換（新版イベントを旧版で読む）との衝突をP0/P1で判断 |
| マイグレーション | トリガー扱い含めDDL v2で検討 | なし（CREATE TABLE IF NOT EXISTSのみ） | 未着手 | Room/SQLite実ランタイム選定と合わせて未決 |
| 実ランタイム | プロバイダ/バージョン未決、検証未完了 | Python標準sqlite3のみ | 未証明 | Android実機・Room・ネイティブSQLiteは別途検証 |

結論: 概念の骨格（append-only、再構築、ID分離、Unknown区別）は整合。
時刻・主体・スキーマ版・列化の4点が不整合または未反映であり、
「Traceが正本」と主張できる範囲はこの4点を除く範囲に限る。

## 2. Trace正本範囲表

| 対象 | 正本か | 根拠 | 主張できないこと |
|---|---|---|---|
| Work状態・停止・承認・差し戻し・指示変更 | イベントが正本 | 永続化成功が遷移成立条件、復元検証あり | 発生時刻・操作主体の真正性 |
| Dispatch開始・結果・Unknown・照合解消 | イベントが正本 | ActionId全体一意、再利用拒否、復元後も再開不可保持 | 外部副作用が実際に起きたかどうか（照合証跡の真偽） |
| ツール呼び出し経路 | イベントが正本（経路内のみ） | Policy/Approval→Action→Dispatch、承認束縛 | 経路外実行が存在しないこと（OS/Android権限未検証） |
| 成果物Version・ハッシュ | イベントが正本 | 内容とsha256復元時照合 | 内容の正しさ（内容検証・人間受入と分離） |
| Round・独立初期見解 | イベントが正本 | 初期見解不変、提出状況をスナップショットから除外 | 判断独立性そのもの（系譜・品質未証明） |
| メンバー履歴・共有ワークスペース | イベントが正本（実験モデル） | MemberHistoryAdded/WorkspaceShared復元 | Context本文永続化の是非（未合意）、意味的漏えい不在 |
| メンバー登録・役割・モデル割当 | 設定が正本、交換のみイベント | register_memberはイベント化せず再投入 | 登録履歴の追跡 |
| Contextスナップショット | ハッシュ＋本文永続化時のみ再現可能 | verify_snapshotが再現可否を明示 | 本文非永続化時の入力内容事後検証 |
| バックアップ | 鍵なし=破損検出のみ、HMAC=改ざん検出 | 再計算型改ざんは鍵なしで検出不可をテスト固定 | 真正性保証、署名鍵管理、完全削除 |
| 時刻・主体・因果 | 正本ではない | OccurredAt/SourceKind未保持 | いつ・誰が・何が原因かの証明 |

## 3. イベントカタログ（実験モデル31種、提案・未合意）

分類: Canonical=状態再構築に必須、Observational=観測記録、
（Ephemeral=永続化しないものは現状なし。Chunk等は未決）

| EventType | 分類 | 主なpayload | 復元時の検証 |
|---|---|---|---|
| RequestCreated | Canonical | request_id/message_id/recipient/body | 重複・宛先 |
| CorrectionSent | Canonical | message_id/original_message_id/recipient/body | 元Message存在 |
| WorkCreated | Canonical | assignee/instruction | 担当存在、重複拒否 |
| WorkStateChanged | Canonical | to | 遷移妥当性 |
| DeliverableSubmitted | Canonical | deliverable_id/author/version/content/sha256 | Version連番、ハッシュ照合 |
| RoundStarted | Canonical | round_id/deliverable_id/required_reviewers | 成果物存在 |
| OpinionSubmitted | Canonical | round_id/member_id/opinion | 必須レビュアー、初期見解不変 |
| RoundCompleted | Canonical | round_id/revision_version/no_revision_reason | 必須全提出 |
| MemberRunCompleted | Observational | member/model/runtime/process_run_id/入出力ハッシュ | 連番復元・再利用防止 |
| MemberModelSwapped | Canonical | member_id/old/new model_id | メンバー存在 |
| MemberHistoryAdded | Canonical（範囲未合意） | member_id/text | メンバー存在 |
| WorkspaceShared | Canonical | key/value/shared_ref_for | 参照先存在 |
| StopRequested / StopConfirmed | Canonical | by | 要求→確認の順序、未開始確認拒否（提案） |
| WorkApproved / WorkRejected | Canonical | by/reason | 終端Work拒否 |
| InstructionChanged | Canonical | instruction/version/by | 承認リセット（提案・未合意） |
| ActionRequested | Canonical | action_id/tool/args_hash/instruction_version/instruction_hash | 対象Actionと指示Versionの固定 |
| ApprovalGranted | Canonical | approval_id/tool/args_hash/approved_by/expires_at_tick/instruction_hash | 人間承認・期限・指示Hashの追跡 |
| ApprovalConsumed | Canonical | approval_id/action_id/tool/args_hash/instruction_hash | ApprovalGranted後の一回消費を検証 |
| DispatchStarted | Canonical | action_id | 全体一意、開始前記録 |
| DispatchUnknown | Canonical | action_id | 開始済みであること |
| DispatchResult | Canonical | action_id/succeeded | ActionId照合 |
| DispatchUnknownResolved | Canonical | action_id/outcome/evidence/resolved_by | 照合者・証跡必須 |
| ToolCallDispatched / ToolCallOutcome | Canonical | tool/args_hash/approval_id/outcome | 承認束縛、Unknown分離 |
| ContextSnapshotRecorded | Observational | snapshot_id/member_id/sha256/body_persisted | 重複拒否 |
| DeletionRequested | Canonical | target_kind/target_id/by/reason | 伏せ字対象の記録（完全削除ではない） |
| AcceptanceRecorded | Canonical | deliverable_id/version/format_ok/content_ok/human_decision/human_by | Version存在 |
| SystemNoticeRecorded | Observational | message_id/body/reason | 重複拒否、人間表示専用 |
| BroadcastInstructionRecorded | Canonical | broadcast_id/message_id/recipient/body/reason | 宛先存在、1通1宛先へ分解 |

未対応のTHR-0004候補: MessageReceived（RequestCreatedで代替）、
MessageProcessingStarted/Completed（処理開始・完了の明示記録なし）。
追加するか代替で足りるかは未決。

## 4. Phase開始・終了・撤退・差し戻し条件（提案）

| Phase | 開始条件 | 終了条件 | 撤退・差し戻し |
|---|---|---|---|
| Gate0 基準固定 | P0判断材料が揃う | 条件付き合格可否・ハードゲート・評価者負担上限・対象端末・主張範囲をユーザーが承認 | 承認なしに数値基準を固定しない。負担が上限超なら基準・試行設計へ差し戻し |
| Phase 1 Core契約 | Gate0承認 | ID/状態遷移/Eventカタログ/原子性/復元検証/時刻・主体・SchemaVersionの契約がレビュー通過 | Spike結果が契約と矛盾すれば契約へ差し戻し（実装で吸収しない） |
| Phase 2 単一実モデルSpike | 実機検証・モデル取得の明示許可、対象端末固定 | ロード/実行/解放/キャンセル/RAM/発熱/電池の計測記録、失敗条件の判定 | 解放未確認・予算超過が常態ならRuntime候補差し戻し。単一モデル成功を独立協働の証明にしない |
| Phase 3 複数モデル独立性 | Phase 2終了＋系譜確認可能なモデル候補 | Gate0基準で判定（合格/不合格/判定不能を分離） | 判定不能は合格に丸めない。系譜不明のみなら未証明のまま差し戻し |
| Phase 4 日常利用 | Phase 3判定＋配布・更新・費用境界の確定 | 継続運用の実績と費用ゼロ確認 | 追加費用が発生する経路は必須経路から外す。撤退範囲はその時点でユーザー判断 |

各Phase共通: 開始には前Phase終了条件の証跡が必要。差し戻しは
失敗ではなく通常経路として記録する。Phase飛ばし（例: Gate0なしの
実機合格主張）は禁止候補。

## 5. P0未決事項と判断材料

| P0項目 | 選択肢 | 判断材料 | 決めない場合の影響 |
|---|---|---|---|
| 条件付き合格の可否とR2/R6ハードゲート | 許容/不許容、ゲート対象の範囲 | 思想縮小リスク、判定不能の扱い（measurement.pyで3判定実装済み） | 基準が事後調整可能になる |
| 評価者体制・負担上限・盲検担保 | たかひろ単独/複数評価者/自動採点併用 | evaluator_burden見積り、kappa、盲検手順の実行可能性 | 試行数が現実離れするか、判定の信頼性が主張できない |
| 対象端末範囲と主張範囲 | 自分の端末のみ/低RAM含む/一般化 | device_claim_scope、実機スペック未確認 | R6が反証不能になる |
| 系譜不明モデルの扱い | 未証明として除外/条件付き許容 | registry.pyの3分類、系譜・教師・データ重なりの確認可能性 | R2ゲートが空洞化する |
| 配布形態と費用境界 | サイドロード/ストア配布/端末内取得 | 重みライセンス、登録費用、更新経路、通信量 | 追加費用ゼロの主張範囲が定まらない |
| ゼロ費用不成立時の撤退範囲 | 未決（その時点で判断、確定済み方針） | 自動化層のみ閉じる案、記録・受入価値の分離 | 先取りしないこと自体が確定事項 |
| 製品AIメンバー数 | 3者固定しない（確定） | 役割分離と人数可変の両立、Round必須レビュアーの可変化 | 確定済み。設計は人数可変前提 |
| 脅威モデル・削除・署名鍵 | 同一端末内破損検出に限定/真正性まで | HMAC実験、鍵管理未検証、append-onlyと削除の衝突 | バックアップ用途の主張範囲が定まらない |
| Context本文永続化 | 本文保持/ハッシュのみ | 再現性と漏えい・容量・削除のトレードオフ | 入力事後検証の可否が定まらない |
| 未知イベント互換性 | 復元拒否/読み飛ばし＋警告 | 前方互換と黙殺禁止の衝突、SchemaVersion未導入 | 版上げ時の復元可否が定まらない |

## 6. 追加異常系・境界テスト（今回）

プローブで素通りを確認し、最小修正＋テスト固定した項目:
空/空白member_id、request_id重複上書き、空依頼本文、訂正の未知宛先、
空work_id/指示、未知Work/未知作者/空内容の成果物提出、入口拒否時の
イベント無残留、NaN/Infinity/非シリアライズpayloadのValueError統一、
ネスト重複キー・-Infinity・末尾ゴミJSON、Wilsonのbool/負z/NaN z、
ゲート閾値範囲・負のmin_trials/重大見逃し、負担負数、kappa非bool、
空白系譜の不明扱い、負のサイズ/RAM/切替見積り、予算ちょうどの境界。
詳細はtest_boundary.py。意味論は提案であり仕様Fixではない。

## 7. 追加整理（封筒・受入連鎖・R1測定・カタログ自動照合・ファズ）

状態: 提案・未合意。第1節の「OccurredAt/RecordedAt・SourceKind/SourceId・
SchemaVersionは不整合」という判定は、本節の実験モデル反映により
「実験モデルでは反映済み、製品契約としては未合意」へ更新される。
旧判定を消さず、更新理由をここに残す。

### 7.1 イベント封筒（OccurredAt/RecordedAt・SourceKind/SourceId・SchemaVersion）

実験モデル反映内容:
- 全emitイベントに occurred_at / recorded_at（UTC ISO 8601、末尾Z）、
  source_kind（human/agent/system）、source_id、schema_version=1 を付与。
- 時刻源は注入可能。naiveな時計は拒否し、原子性により状態も戻る。
- source推定: by/human_by/resolved_by は human、author/member_id は
  agent、それ以外は system/coordinator。これは自己申告の記録であり、
  主体の真正性・なりすまし耐性の証明ではない。
- 復元検証: 封筒が全く無い旧イベントは legacy v0 として件数を数えて
  区別する。部分封筒、bool/float/strのschema_version、未知の将来版、
  不正source_kind、空source_id、naive/offset付き時刻、
  recorded_at < occurred_at は拒否する（Fail Closed）。
- 時刻逆転（端末時刻変更）は順序権威がEventSequenceのため拒否せず、
  clock_regressionsとして可視化する。時刻で順序を決めない。

P0/P1判断材料:
| 論点 | 選択肢 | トレードオフ |
|---|---|---|
| 未知将来版イベント | A 復元拒否（現実験） / B 読み飛ばし＋隔離＋警告 / C 移行関数で変換 | Aは黙殺防止だが前方互換なし。Bは可用性と引き換えに状態欠落の見落としリスク。Cは移行関数の正しさ検証が別途必要 |
| legacy v0の扱い | 期限付き受理 / 即時拒否 / 一括移行 | 受理は移行容易だが封筒なし履歴が残る。拒否は既存バックアップを切る |
| 主体の真正性 | 自己申告記録のみ / 端末内署名 / OS認証連携 | 署名は鍵管理未検証と衝突。自己申告では「誰が」の証明にならない |
| 時刻の信頼 | 端末時刻 / 単調時計併記 / 外部時刻 | スマホ完結・オフライン前提では外部時刻は必須経路にできない |
| 列化 | payload内封筒（現実験） / DDL列化＋NOT NULL・部分インデックス | 列化は照合性能と制約が強いがRoom/SQLite実ランタイム未検証 |

### 7.2 Acceptance置換連鎖

実験モデル反映内容:
- judgment_kind を initial（初回確認）/ recheck_replacement（再確認置換）/
  additional（追加確認）に分離し、acceptance_id、replaces_acceptance_id、
  references_acceptance_id、reasonを記録する。旧判断は上書き・削除しない。
- 同一Deliverable+Versionへのinitial二重記録、分岐置換、別Versionへの
  置換、additionalの置換、置換先・参照先の不在、理由なし再確認/追加確認、
  形式・内容未検証でのacceptedを拒否する。復元時も同じ検証を通す。
- 有効判断は置換連鎖の先頭から導出する。additionalは有効判断を変えず、
  判断の食い違い（additional_conflict）と、参照先が後で置換されたこと
  （additional_references_superseded）を可視化する。
- 旧形式AcceptanceRecorded（種別なし）はinitialとして連鎖へ取り込む。

未決: additionalが有効判断と食い違う場合に人間へどう提示するか、
再確認でVersionが上がった場合の旧受入の扱い、受入者と提出者の
同一性制限（自己受入禁止の要否）。いずれも実験モデルで固定しない。

### 7.3 R1介入測定ハーネス

- intervention.py: 介入種別（stop/instruction_change/reject/approve）ごとに
  requested→acknowledged→reflected→confirmed の段階時刻を分離記録する。
- 未完了・失敗試行は成功統計へ入れず、分母（total/complete/failed/
  incomplete）を分けて返す。段階順序違反・時刻逆転は拒否する。
- 集計はack/reflect/confirm遅延のp50/p95/max（最近順位方式と明示）と、
  予算超過件数。予算値は提案であり、実機応答時間の証明ではない。
- P0判断材料: 予算値そのもの、測定区間の開始・終了定義（タップ時点か
  受付記録時点か）、試行数、失敗試行の扱いをGate0で固定する必要がある。
  ハーネスが動くことと、実機で予算を満たすことは別である。

### 7.4 イベントカタログ自動照合

- coordinator.py の EVENT_CATALOG（31種、分類と必須payloadキー）を
  コード側の候補正本とし、復元のknown集合とemit入口検証がこれを使う。
- test_envelope_acceptance.py が本書第3節の表を解析し、コード側カタログと
  集合一致を検証する。文書だけ・コードだけの追加はテストで落ちる。
- emitリテラルがカタログ外であることも静的に検出する。
- 限界: 表の「主なpayload」列の網羅性までは照合していない。必須キーの
  意味的正しさはレビュー対象のままである。

### 7.5 追加境界・ファズ拡張

- 決定的シードファズ: 状態遷移・停止・Dispatch・Unknown解消・指示変更・
  成果物提出のランダム列（60試行×40操作）で、自動再試行禁止、Unknown時
  再開不可、seq連番、カタログ外イベント不在、封筒妥当性、復元等価性
  （Work状態・Dispatch状態・使用済みActionId・成果物Version数）を検証。
- 受入連鎖ファズ: ランダムな種別・置換先で分岐が起きないことと、
  復元後の記録数一致を検証（30試行×12操作）。
- 境界: 封筒の型すり抜け（bool/float/str版）、部分封筒、将来版、
  naive/offset時刻、時刻逆転、百分位の定義と範囲、介入段階順序。
- 限界: ファズは実験モデルの不変条件確認であり、実機・実モデル・
  判断独立性の証拠ではない。カバレッジ網羅も主張しない。

### 7.6 P0判断材料の追加

上記に加え、次をP0/P1の判断材料として保持する（採否は未決）:
- 封筒導入により「いつ・誰が」は記録されるが証明はされないことの
  主張範囲の明示（Trace正本範囲表の時刻・主体行の更新要否）。
- SchemaVersion移行（マイグレーション）は依然未着手。版上げ時の
  復元可否、トリガー扱い、Room選定とセットで判断する。
- R1予算と測定定義、受入連鎖の提示方法、additional衝突時の扱い。
- 製品AIメンバー数は3者固定にしない（確定）、ゼロ費用不成立時の
  撤退範囲は未決（その時点で判断）という前提は本節でも維持する。


## 8. 追加整理（Message例外・承認/受入分離・互換性・オフライン/容量・R1区間・P0停止範囲）

状態: 提案・未合意。設計合意・仕様Fix・技術選定Fix・実機検証許可・
モデル取得・製品実装GOではない。最終判断はユーザー。
前提維持: 製品AIメンバー数は3者固定にしない（確定）。ゼロ費用
不成立時の撤退範囲は未決（その時点で判断）であり先取りしない。

### 8.1 Message原則の例外定義と実験モデル反映

原則: 1通1宛先、送信済みMessage不変、訂正は元Messageを参照する
新規Message、受信だけで作業を自動中断・無効化しない。
例外は次の2種だけを実験モデルに置き、理由必須とする
（governance.MESSAGE_EXCEPTIONS）。

| 例外 | 定義 | 条件 | 禁止 | 効果 |
|---|---|---|---|---|
| broadcast_instruction（一斉指示） | UI上1操作でも記録は宛先ごとに分解した個別Message（各1宛先、共通broadcast_id） | 宛先非空・重複なし・全員登録メンバー・理由必須 | 複数宛先を1通に詰める、Work自動作成、宛先一覧を人間から隠す | 指示Message記録のみ。受信だけで作業を開始・中断しない |
| system_notice（システム通知） | 人間への表示専用でメンバー宛指示ではない | 理由・本文必須 | メンバーへ指示として宛てる、Work/Dispatch発生、依頼の訂正対象化 | 人間表示とTrace記録のみ。依頼・訂正・承認・受入の代替にならない |

反映: Coordinator.send_broadcast_instruction /
send_system_notice、イベントBroadcastInstructionRecorded /
SystemNoticeRecorded（カタログ28種へ更新）、復元検証、
create_request/send_correctionの複数宛先型拒否。
未決: 例外の製品確定、通知の表示優先度・頻度上限、一斉指示への
返信集約方法。実験モデルで固定しない。

### 8.2 Approval / Acceptance 混同防止

区別する3つ:
- Work承認（WorkApproved/approval_state）: 作業を進めてよいかの人間判断。
  指示変更でリセットされる（提案）。
- ツール承認（PolicyGate Approval）: 副作用ツールの個別実行可否。
  引数ハッシュ・指示Hash束縛、一回限り、期限付き。ApprovalGranted / ApprovalConsumedをTraceへ永続化し、再起動後はTraceから状態を再構築する。
- 成果物受入（AcceptanceRecorded）: Deliverable Versionへの人間判断。
  形式検証・内容検証と分離し、置換連鎖で履歴を残す。

反映: Coordinator.approval_acceptance_status が分離表示し、
approval_implies_acceptance / acceptance_implies_approval を
常にFalseとして返す。テストで、Work承認しても受入は未成立、
受入してもWork承認はpendingのまま、ツール承認消費は受入にも
Work承認にもならない、指示変更は承認だけリセットし受入履歴を
消さないことを固定した。
未決: UI文言（「承認」「受入」の表示名）、自己受入禁止の要否。

### 8.3 未知イベント型と未知SchemaVersionの区別・upcast候補

| 分類 | 意味 | upcast候補 | 実験モデルの扱い |
|---|---|---|---|
| ok | 既知型・対応版 | - | 受理 |
| legacy_v0 | 既知型・封筒なし旧形式 | 可（条件付き） | 件数を数えて区別し受理 |
| unknown_future_schema_version | 既知型・将来版 | 不可（downcast不能） | 拒否。分類を明示 |
| unknown_past_schema_version | 既知型・未知の過去版 | 候補 | 拒否し、移行関数検討対象として明示 |
| unknown_event_type | 未知型・対応版 | 不可（意味不明） | 拒否 |
| unknown_event_type_and_schema_version | 未知型・未知版 | 不可 | 拒否。両方を明示 |
| unknown_event_type_legacy | 未知型・封筒なし | 不可 | 拒否 |
| invalid_schema_version_type | 版がintでない（bool含む） | 不可 | 拒否 |

反映: governance.classify_restore_anomaly を復元入口で使い、
拒否理由に分類・event_type・schema_version・upcast候補可否を
含める。upcast_legacy_v0 は、呼び出し側が出所
（envelope_provenance）明示の封筒を供給した場合だけv1化し、
upcast_from_schema_versionを残す。時刻・主体の捏造はしない。
未知型・将来版・封筒ありpayloadは変換拒否。
未決: 前方互換（読み飛ばし＋隔離）の採否、移行関数の検証方法、
マイグレーション実施時期。いずれもP0-10として停止範囲を分ける。

### 8.4 オフライン定義の分割とストレージ不足の前提条件

オフラインは局面で分ける（governance.OFFLINE_PHASES）:
- initial_acquisition（初回取得）: アプリ・モデル重みの初回取得。
  通信が要り得る。オフライン主張をしない。取得経路・通信量・
  費用は配布形態のP0判断に依存し、主張から隠さない。
- operation（運用）: 取得済みモデルでの協議・記録・受入。
  通信なしでCore記録・順次推論が回ることがスマホ完結の主張範囲
  （実機未証明）。無料API・PC補助を必須経路に入れない。
- update（更新）: アプリ・モデル・基準データの更新とロールバック。
  通信が要り得る。オフライン主張をしない。更新失敗時に旧版で
  運用継続できるかは別途検証項目とし、更新必須化で旧版を即時
  使用不能にしないことを提案として置く。

ストレージ前提条件（governance.check_storage_precondition）:
開始前に内訳（モデル/イベント/成果物/バックアップ等）と予備容量を
明示し、空き容量が内訳合計＋予備以上でのみ開始可とする。
不足時は開始せず、不足バイト数を可視化して人間へ通知する。
ちょうど足りる境界、1バイト不足、bool/負数/空内訳の拒否を
テスト固定した。実機の空き容量取得・他アプリ競合・容量劣化は
未検証であり、判定関数の成立は実機成立の証明ではない。

### 8.5 R1測定の開始・終了点定義

区間定義（intervention.PHASE_DEFINITIONS、提案・未合意）:
- ui_tap: 人間がUIで介入操作を確定した時点。requestedとは別区間
  （ui_to_core）として記録し、ack/confirm遅延に含めない。
- requested: Coreが介入要求を永続記録し受付を返した時点。
  測定区間の開始点であり、タップ時点ではない。
- acknowledged: 対象Member/Runtimeが受付を返した時点。
  受付は反映・停止完了を意味しない。
- reflected: 介入が作業状態・指示版・承認状態へ反映され、
  その反映が永続化された時点。
- confirmed: 反映結果が人間へ確認表示可能になった時点。
  測定区間の終了点。
区間: ui_to_core=ui_tap→requested、ack=requested→acknowledged、
reflect=acknowledged→reflected、confirm_total=requested→confirmed。
confirmedの種別別意味: stop=停止確認と再開可否表示、
instruction_change=新指示版反映と旧指示継続有無表示、
reject=差し戻し反映と対象Version・理由表示、
approve=承認反映と承認対象・承認者表示（受入成立を意味しない）。
反映: InterventionTrial.ui_tap_at、summaryへの
ui_to_core遅延・区間定義・種別別意味の同梱、
requested<ui_tapの拒否。予算値そのものは未決（P0-12）であり、
ハーネスの成立は実機応答時間の証明ではない。

### 8.6 P0ごとの停止範囲明示

governance.P0_STOP_SCOPES にP0-1〜P0-12の「止める範囲」
「続けてよい範囲」「判断者」を明示した。要点:
- P0-1 条件付き合格・ハードゲート: 合否主張を止め、測定・整理は継続。
- P0-2 評価者・負担・盲検: 試行数確定と評価実施を止め、見積り・設計案は継続。
- P0-3 対象端末・主張範囲: 一般化主張を止め、計測項目定義は継続。
- P0-4 系譜不明: 系譜不明モデルでのR2判定を止め、確認方法調査は継続。
- P0-5 配布・費用境界: 配布・モデル取得・費用ゼロ最終主張を止め、
  ライセンス切り分け・容量前提は継続。
- P0-6 ゼロ費用撤退範囲: 全体中止・継続の先取り確定を止める
  （未決、その時点でユーザー判断）。
- P0-7 製品AIメンバー数: 停止なし。3者固定にしないことが確定済み。
- P0-8 脅威・削除・署名鍵: 真正性・完全削除の主張を止め、
  破損検出限定・削除要求記録は継続。
- P0-9 Context本文永続化: 製品確定と事後検証主張を止め、
  ハッシュ記録・再現可否明示は継続。
- P0-10 未知イベント互換・移行: 版上げ復元可否確定と
  マイグレーション実施を止め、分類・upcast候補・拒否は継続。
- P0-11 Message例外範囲: 例外の製品確定と本番運用を止め、
  実験モデル反映とテストは継続。
- P0-12 R1区間・予算: 合否判定と予算基準化を止め、
  区間定義とハーネスは継続。
判断待ちを全体停止にせず、未決事項の先取りもしないための整理であり、
採否・合意・Fixではない。

## 9. 運用境界の整理（2026-12-13、提案・未合意）

operations.py に6項目を実験モデルとして追加した。いずれも設計合意・
仕様Fix・技術選定Fix・実機検証・製品実装GOではない。v0.3本文は
変更していない。

### 9.1 代理実行時の記録主体二重性

記録主体を principal（権限帰属）／executor（実行者）／recorder
（記録者）に分離する。代理実行は delegation_id・委任範囲・期限
（seq上限）が必須で、範囲外・期限切れは入口拒否。本人実行への
委任ID付与は、後から代理と読み替えられるため拒否。実行者の
自己承認は禁止。記録は自己申告であり真正性の証明ではない
（authenticity_proven=False を明示）。委任の発行・失効手続き、
主体認証方式は未決。

### 9.2 単調時計と順序正本

順序正本は EventSequence、区間計測は同一boot内の単調時計、
壁時計（OccurredAt/RecordedAt）は表示・概算用に限定する。
壁時計逆転は順序を変えず可視化のみ。boot変更を跨ぐ単調時計
比較は禁止し、区間は測定不能として明示する。同一boot内の
単調時計逆転も異常として可視化し、区間値を出さない。
実機の時計取得方法・boot識別方法は未検証。

### 9.3 ストレージ不足時復旧手順

復旧順序を固定する: 新規Dispatch停止→正本イベントとマニフェスト
保全→不足内訳を人間へ通知→派生キャッシュのみ自動解放→
ストレージ前提条件の再確認→前提を満たす場合のみ再開。
自動解放可は derived_cache / thumbnail / temp_chunk のみ。
canonical_event / deliverable / backup / model_weights と
分類不明は自動削除経路に置かず、人間判断へ回す。
計画が立つことと実機で容量が戻ることは別であり、再開は
前提条件再確認後でのみ許可する。実機容量・競合は未検証。

### 9.4 削除とappend-only衝突の方式比較

方式は未決のまま、主張範囲とセットで比較する。
- tombstone: 削除要求追記＋利用停止。本文は残るため
  「物理的に消えた」とは主張できない。
- crypto_shredding: 対象鍵破棄で復号不能化。鍵複製・
  バックアップ内鍵が未検証のため完全削除とは主張できない。
- compaction_with_manifest: 対象を除く新世代＋移行記録。
  旧世代・バックアップからの消滅は主張できない。
- physical_rewrite: 直接削除。append-only正本の完全性主張と
  両立しない。
いずれも方式採用は未決（ユーザー判断）であり、許容主張以外の
文言は自動許可せず人間確認へ回す。

### 9.5 評価者負担・盲検の運用設計

盲検で隠す項目に author_id / model_id / prior_conclusion /
other_evaluations / submission_status / submission_count /
lineage を含める（提出状況・件数も追随の手がかりになるため）。
自己評価禁止、同一ケース・同一評価者の重複割当禁止、
評価者ごとの負担上限（分）超過は計画段階で拒否。
不一致裁定者は評価者・作者と分離し、最終判断はユーザーであり
裁定はその代替ではない。計画妥当性と運用時の盲検担保・判定品質は
別であり、後者は未証明。負担上限値・試行数は未決（P0-2）。

### 9.6 モデル配布形態・ライセンス判断材料

形態ごとに再配布の問い・費用リスク・更新経路を分ける:
bundled_in_app（同梱）／download_on_first_use（初回取得）／
user_provided_file（ユーザー持ち込み）／sideload_apk（ストア外）。
ランタイムと重みのライセンスは別々に確認し、重みライセンス不明
または再配布可否が真でない場合は blocked_unknown_license とし
「再配布可」と主張しない。追加費用不明・正の場合は
「追加費用ゼロ」と主張しない。材料が揃っても公式条件確認と
ユーザー判断なしに配布形態の採用確定とは主張しない。
ゼロ費用不成立時の撤退範囲は未決のまま先取りしない。
