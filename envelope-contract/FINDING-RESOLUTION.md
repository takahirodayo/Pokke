# PR #8 残存Finding解消の整理（UNIT-M3-ENVELOPE-CONTRACT）

基準HEAD `c3ad5b04a5c2dc1860b7677dc1a9e4c0dc0b98e1` からの作業。
PR #1／#4／#7接続、Production SQLite Provider、DDL変更、Runtime接続は
対象外。Ready化・merge・Unit完了宣言は行わない。

## 依存関係と実装順序

1. R-08 Bounded Preflight／Writer（符号化の資源境界が他検証の前提）
2. R-01／A-6 snapshot束縛（Hashと実保存bytesの同一性）
3. R-02 不変性／API互換性（公開collectionの所有権）
4. M3-R-03 Receipt-inclusive Replay（membership exact-cover）
5. EventId全履歴一意性（契約とconformance証拠の分離）
6. M3-I-8 Golden Vector三点セット（Hash 4値）

## 1. R-01／A-6 Envelopeと実保存bytesの整合性

- `StoredBytesSnapshot`: 構築時にbytesを所有コピーし、Digestは同一
  コピーから計算する。呼出側配列・取得コピーの変更は影響しない。
- `PayloadSnapshot`: typed payloadからcanonical bytesを1回生成し、
  payloadHashはそのbytesから計算する。
- `PreparedAppendEvent`: EnvelopeのeventType／schemaVersion／版／
  payloadHashがsnapshotと一致しない場合、stage前に型付き拒否する。
- `AppendBoundary.appendBatchPrepared`／`appendSinglePrepared`:
  storedBytesDigestは対応snapshotから計算し、snapshot自体を
  `AppendTransaction.stageStored` へ渡す。既定実装はbytesを黙って
  捨てずFail-closedに拒否するため、保存bytesを受け取るStoreは
  overrideが必須になる。
- Replay: `verifyPayloadProjection=true` で保存bytesをdecodeし、
  canonical projection再生成・入力bytes完全一致・payloadHash再計算を
  照合する（`CanonicalDecoder`）。

### payloadHash対象bytes（Candidate A Design Fix済み）

- **Candidate Aを採用**: payloadHashはtyped canonical payload bytesから算出する。
- Candidate B（物理保存bytesそのものをpayloadHash対象とする案）は採用しない。
- 物理保存形式（canonical bytesをそのまま保存するか、圧縮・別形式にするか）は
  本Design Fixの対象外であり、未確定のまま維持する。
- 物理保存bytesの完全性はstoredBytesDigestで別途束縛する。二つのHashの責務を分離する。
- 物理保存形式がcanonical bytesでない接続では、保存bytesからtyped payload
  projectionを復元する同等検証を接続Unitが供給する必要がある。

残存: Production StoreがstageStoredに渡されたbytesをそのまま保存することの
実証（接続Unit）、および物理保存形式の接続Unit側設計。

## 2. R-02 不変性とAPI互換性

- CanonicalValue複合型は子要素が不変snapshotのため深コピーをやめ、
  list構造だけを所有コピーしてunmodifiableで公開する。構築時の
  入れ子深さ上限（31）で深い再帰・二次コピーを防ぐ。
- `BatchReceipt`／`AppendResult.Committed`／`CommitUnknown`／
  `ReplayPolicy` は所有コピー＋unmodifiable公開。copyは明示提供し
  差し替え時も所有コピー・検証を通す。componentN／destructuringは
  提供しない（字段名参照へ移行する互換性差分として明記）。
- Append Negative Controlは `CanonicalRejection` と `RejectionKind`
  を具体検証し、`FakeStore.stageCalls` でstage未実行を直接証明する。

## 3. R-08 Bounded Preflight／Bounded Writer

- preflightでdomainを含む正確な出力byte長と要素数を割当なしで数え、
  上限超過はsort・escape・大きな割当の前に
  `RESOURCE_LIMIT_EXCEEDED` で拒否する。既存上限値は変更していない。
- Writerは追記前にbyte長を予約し、上限を超える追記自体を行わない。
- Mapキー比較はUTF-8辞書式と等価なcode point比較とし、比較ごとの
  byte配列割当をなくした。形式検査は正規表現から手書き走査へ替え、
  巨大文字列へのregex適用を避けた。
- 境界値（上限ちょうど受理／1byte超過拒否）・domain超過・巨大文字列・
  要素数超過・深い入れ子のNegative Controlを追加した。

## 4. M3-R-03 Receipt-inclusive Replay

- `ReplayVerifier.verifyWithReceipts`: COMMAND_BATCH記録がReceipt
  eventIdsとordered exact-coverで一致し、eventBatchHash再計算が一致
  すること、SINGLE_APPENDがReceiptに含まれないこと、Receiptの
  欠落・余分がないことを検証する。欠落・重複・余分・順序変更は
  全体安全停止。
- Store-origin境界: 入力出所を `ReplayInputOrigin` で区別し、
  STORE_SNAPSHOT主張＋bytes照合が揃わない限り `Verified` には
  ならない（`OriginUnverified`）。主張自体の証明はProviderの
  snapshot読取契約とconformance証拠に依存し、テストFakeの検証成功は
  Production Storeの読取証明ではない。

残存: Providerがrecordsとreceiptsを同一snapshotで読むことの実証
（接続Unit）。

## 5. EventId全履歴一意性

- PR #8内で証明できる範囲: batch内重複のAppend前拒否、Replayでの
  履歴内重複検出、stage契約として「全履歴に対して同一transaction内で
  原子的に拒否する」責務の明記、FakeStoreでの二重Append拒否の形。
- Provider接続後に必要な証拠: Production Providerの一意制約
  （PR #4 DDL UNIQUE等）が実動作で重複を拒否すること、並行Append・
  CommitUnknown回復・再起動後も一意性が保たれることのconformance
  test。DDLにUNIQUEがあることと実動作証明は区別する。
- 範囲拡大禁止のためPR #4／Production Provider実装には触れていない。

残存: Production Provider conformance証拠（接続Unit）。

## 6. M3-I-8 Golden Vector

Hash 4値すべてについて、入力字段・canonical bytes（text／hex）・
期待Hashの三点セットをテストに固定した。期待値はKotlin実装とは
独立したPython計算で算出した。

- payloadHash: GV-1三点（hex追加）
- eventBatchHash／storedEnvelopeHash: 三点化
- preAppendEnvelopeHash: fixture三点。ただしruleVersion型（A-13）と
  sourceKind値集合（A-17）が未確定のためGolden Vector合格とは扱わず、
  Holdは解除していない。旧v1 Vector（GV-13）とは分離している。

残存: A-13／A-17確定後のpreAppend系Vector（GV-1 preAppend部分、
GV-2、GV-3、GV-5、GV-9(c)）の正式固定。
