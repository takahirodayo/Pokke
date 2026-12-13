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

## 3. イベントカタログ（実験モデル26種、提案・未合意）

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
| DispatchStarted | Canonical | action_id | 全体一意、開始前記録 |
| DispatchUnknown | Canonical | action_id | 開始済みであること |
| DispatchResult | Canonical | action_id/succeeded | ActionId照合 |
| DispatchUnknownResolved | Canonical | action_id/outcome/evidence/resolved_by | 照合者・証跡必須 |
| ToolCallDispatched / ToolCallOutcome | Canonical | tool/args_hash/approval_id/outcome | 承認束縛、Unknown分離 |
| ContextSnapshotRecorded | Observational | snapshot_id/member_id/sha256/body_persisted | 重複拒否 |
| DeletionRequested | Canonical | target_kind/target_id/by/reason | 伏せ字対象の記録（完全削除ではない） |
| AcceptanceRecorded | Canonical | deliverable_id/version/format_ok/content_ok/human_decision/human_by | Version存在 |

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

- coordinator.py の EVENT_CATALOG（26種、分類と必須payloadキー）を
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
