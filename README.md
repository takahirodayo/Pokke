# Pokke

人間と複数AIが協働するワークスペース。

AIを単なるチャット相手ではなく、それぞれ独立した作業者として扱い、ユーザー自身もメンバーとして参加して、議論・指示・承認・中断・判断に介入できるプラットフォームを目指します。

現在はUnit単位で設計・実装・検証を進めています。製品全体の仕様・採用判断はUnitごとの受入確認とユーザー判断を経て確定します。

## 関連

- Pokke RPA: 従来のWindows操作自動化プロジェクト（別リポジトリ）


## WorkspaceCore の実行モデル（UNIT-PROD-01）

- `WorkspaceCore` は単一スレッドからのみ操作する。呼び出し側は append / view / context read を直列化すること。
- このUnitではスレッドセーフ性・並行呼び出しの安全性を保証しない。同期・排他・Storeとの整合性は後続Runtime/Store境界の責務とする。
- Commandの拒否はライブ状態を変更しない。信頼済み永続履歴のReplayとは別の経路で検証する。

## UNIT-PROD-01 / UNIT-02 boundary — restoration

- UNIT-PROD-01 provides the in-memory domain Replay contract (ReplayResult.Healthy / ReplayResult.Restricted) and the WorkspaceApplicationService publication boundary.
- Restart-time restoration of a WorkspaceApplicationService from persisted history, including adoption of a healthy replay result and recovery from RequiresReconciliation, is explicitly deferred to UNIT-02 (persistent Trace Store / EventStore integration). UNIT-PROD-01 does not provide a restore/adopt factory or reconciliation-clear API.
- UNIT-02 acceptance must prove: (1) restoration from persisted history resumes at the correct next sequence, (2) retry of an already-applied identical command is idempotent after restoration, and (3) a service blocked by RequiresReconciliation can recover only after authoritative Store readback/replay reconciliation, without guessing or replaying an unknown dispatch.
- This scope decision does not authorize PR #1 Ready/merge or declare UNIT-PROD-01 complete.
