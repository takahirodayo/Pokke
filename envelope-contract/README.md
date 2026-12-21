# envelope-contract（UNIT-M3-ENVELOPE-CONTRACT Phase GO-1）

接続先を持たない共通契約の型・検証・Hash計算・Fail-closed境界のみを置く
独立Gradleモジュール。Domain／Store／Runtimeへ依存せず、既存coreの契約を
書き換えない。PR #1／#4／#7接続、製品EventType／RuleSet具体ID確定、
実機検証、Unit完了主張は含まない。

- `hash`: M3 canonical JSON v2（型タグ付き）とHash 4値
- `envelope`: EventEnvelope／RecordedEvent／BatchReceiptの字段契約
- `append`: Append順序境界（採番前計算→採番→stored計算→同一transaction）
- `replay`: Replay Fail-closed検証（部分Replay禁止、全体安全停止）
- `legacy`: 旧v1検証専用経路（新規作成APIなし）
- `artifact`: Artifact検証4項目とPromotionゲート分離（自動Promotion禁止）
- snapshot束縛（StoredBytesSnapshot／PayloadSnapshot／PreparedAppendEvent）と
  Receipt-inclusive Replay、残存Findingの整理は `FINDING-RESOLUTION.md` を参照

ruleVersionの型（A-13）とsourceKindの値集合（A-17）は未確定であり、
本モジュールはどちらも先取りして確定しない。preAppend入力全体を固定する
Golden Vector（GV-1 preAppend部分、GV-2、GV-3、GV-5、GV-9(c)）は保留であり、
合格対象に含めない。

## WP-7 bundle容量の実測方法（方法の固定まで）

製品bundle単位・容量合格は決めない。実測方法と報告形式のみを固定する。

1. 測定対象: 旧Rule bundleをローカル同梱した場合の、bundle 1版あたりの
   保存bytes（圧縮前／圧縮後）、保持版数、総容量。
2. 測定手順: fixture bundle（製品値ではないテスト専用内容）で
   canonical bytes長と保存bytes長を測り、版数を変えて総容量の増分を記録する。
   実測は接続Unit／実機検証の段階で行い、本モジュールでは実施しない。
3. 報告形式: 対象bundle識別子（fixture明記）、1版bytes、保持版数、総bytes、
   測定環境、測定日時、再現手順を1表で報告する。
4. U-3再判断（J-5）へ戻す条件: 総容量が端末保存容量に対して無視できない
   水準に達した場合、または保持版数の上限を決められない場合に、
   ローカル同梱方式そのものを再判断へ戻す。具体的な閾値はJ-5で決める。
