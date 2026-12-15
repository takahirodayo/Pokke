# UNIT-PROD-02A — EventStore persistence contract (draft implementation artifact)

Status: implementation in progress. The schema below is a proposed SQLite contract, not proof of Android Runtime/provider behavior. ArtifactStore remains outside this unit's selected physical design.

## Canonical command hash

CanonicalRequestHasher emits compact UTF-8 JSON with:
- fixed top-level key order: arguments, canonicalizationVersion, commandType, targetId;
- argument keys sorted by ordinal UTF-16 ordering;
- JSON string escaping, explicit null, and rejection of unpaired UTF-16 surrogates;
- canonicalizationVersion = 1 included in the hash input.

SHA-256 is calculated over the exact UTF-8 bytes. CommandId, ExpectedSequence, WriterEpoch and ProcessRunId are not part of the logical request hash. Callers must normalize semantic values before hashing. Do not hash floating-point values or locale-dependent formatting.

Changing canonicalization requires a new version and golden vectors. Historical RequestHash values are never recomputed using a newer canonicalizer.

## Atomic command transaction

The provider implementation must use a write transaction that serializes competing writers (candidate: SQLite BEGIN IMMEDIATE; exact behavior remains provider-gated).

1. Verify the DB singleton WorkspaceId matches the requested WorkspaceId.
2. Read the persisted WriterEpoch and ProcessRunId; reject stale claims before mutation.
3. Look up CommandId: same RequestHash returns the existing immutable Receipt without append; different RequestHash returns Conflict with no mutation.
4. Compare ExpectedSequence with the current committed event tail; mismatch is Rejected/StaleSequence with no mutation.
5. Validate the complete batch before writing: non-empty, unique EventIds, known event catalog/schema, source role, payload hash/size limits.
6. Allocate contiguous sequence values from the current tail.
7. Insert all Event rows, ApprovalConsumption rows and associated identity/claim updates.
8. Insert the CommandReceipt with the exact first/last sequence range.
9. Commit once. Return Committed only when the commit outcome is known.

Rejected/Conflict must leave Event, Sequence, Receipt, Approval, Claim, Projection and IntegrityStatus unchanged. No persistent Rejected Receipt is written.

If commit acknowledgement is ambiguous, return CommitUnknown. Reopen/read and reconcile using the same CommandId + RequestHash + Receipt + Event range + Sequence + WriterEpoch. Never retry with a new CommandId. Inconsistent or unavailable evidence remains Unknown/RecoveryRequired.

## WriterEpoch and ProcessRun

- One DB file represents exactly one Workspace; workspace_meta must contain exactly one singleton row.
- Every process start creates a new ProcessRun. Previous pending approvals become unusable.
- WriterEpoch is persisted and monotonically increases on successful ownership acquisition.
- Every mutating command carries the acquired epoch and ProcessRunId. A stale epoch/run is rejected without mutation.
- The MVP supports only one process/Coordinator/Writer per Workspace. Cross-process support is not implied.
- Process-local Mutex is not a fencing primitive. Provider-level transaction serialization and epoch comparison are required.

## Approval one-shot boundary

ApprovalGrant is bound to WorkspaceId, ProcessRunId, ActionId, canonical RequestHash, target VersionId, PolicyVersion, Human principal and unique nonce. It expires at now >= expiresAt using a monotonic clock and cannot exceed five minutes.

Approval consumption must be committed in the same transaction as the durable DispatchStarted intent/receipt. Unique constraints on ApprovalId and nonce prevent reuse. Reauthentication and device credential proof must be validated by the platform security adapter; the current pure JVM module does not implement Keystore/device credential APIs.

## Recovery

CommitUnknown is resolved by EventStore evidence only. DispatchUnknown is not resolved by the EventStore and must never cause automatic external redispatch. Recovery decisions append new facts; they never rewrite historical dispatch facts. ConfirmedNotExecuted requires independent evidence, not timeout, process exit, cancellation request, missing log, or user recollection.

## Schema

docs/unit-prod-02a-schema-v1.sql contains the proposed schema. scripts/validate_unit_prod_02a_schema.py executes the checked-in SQL and checks key constraints using host Python sqlite3 for Workspace identity, ProcessRun, WriterEpoch, append-only Events, immutable CommandReceipts, ActionId ledger, and one-shot Approval grants/consumptions.

The schema intentionally does not implement ArtifactStore mode A or B. It also does not claim that SQLite triggers, deferred foreign keys, WAL, fsync, lock behavior, migration behavior or crash durability have been validated on the target Android Runtime/provider. That requires a separate user-authorized device/provider Spike.

## Test/evidence boundary

The in-memory EventStore under src/test is a contract oracle only. It is not a persistence implementation and cannot establish crash consistency, fsync durability, cross-process fencing, or provider compatibility.

Before Unit completion:
- execute the full build/test suite on the same commit;
- add provider-backed transaction and failure-injection tests after the provider is authorized/selected;
- cover same/different CommandId hash, stale sequence, stale epoch, duplicate EventId, Receipt/Event mismatch, commit-ack loss, approval one-shot and process restart;
- add negative controls and mutation evidence;
- obtain the required independent review. If an independent evaluator is unavailable, mark NotVerified.

## CommandCoordinator boundary (storage-neutral)

`CommandCoordinator` performs a preflight WriterAuthority check, snapshots the
pending event batch, and invokes the TransactionalEventStore exactly once.
The preflight is not a fencing guarantee: the provider MUST re-check Workspace,
ProcessRun and WriterEpoch inside the atomic Event + Receipt transaction.

A store exception is conservatively surfaced as CommitUnknown because the caller
cannot infer whether the provider committed before acknowledgement failed.
No automatic retry is performed. Reconciliation is read-only and preserves
ConfirmedCommitted, ConfirmedNotCommitted and RemainsUnknown as distinct facts.

A returned Receipt is checked against CommandId, RequestHash,
canonicalizationVersion, and (when known) the expected event count. Any mismatch
becomes RecoveryRequired; it is never reported as Committed. WriterEpoch and
ProcessRunId remain immutable provenance on the Receipt and are not required to
equal the reconciling request: an existing Receipt may have been committed by a
different ProcessRun or epoch. Current Writer ownership is checked separately
before a new command, and the provider must re-check it inside the atomic
transaction.

Mutable event collections are snapshotted before passing them to the store.
This currently includes RoundOpened.requiredReviewers. This layer does not
validate domain authorization or implement a persistence provider.


## In-memory atomicity fault-injection oracle

The test-only `InMemoryTransactionalEventStore` stages Event rows, EventId
ledger entries and Receipt data off to the side. Two injected pre-commit failure
points (after Event staging and after Receipt staging) must leave the published
snapshot unchanged; a subsequent same-CommandId retry can then commit exactly
once. A separate post-commit acknowledgement-loss injection returns CommitUnknown
while reconciliation finds the original Receipt.

These tests exercise the contract oracle's modeled transaction boundary only.
They do not prove SQLite transaction rollback, fsync/WAL behavior, process-kill
recovery or Android provider durability.


## Recovery state transition and evidence gate (provider-neutral)

Recovery is an append-only decision boundary. It does not dispatch, retry, or
rewrite the original operation outcome.

- `OPEN` may transition once to `RESOLVED_NOT_EXECUTED` or
  `ABANDONED_WITH_RISK_ACCEPTED`. A terminal incident cannot receive another
  resolution.
- Every resolution requires verifier-backed authenticated HUMAN Workspace
  Owner authority, fresh reauthentication proof reference, a non-empty reason
  and evidence references. A caller-supplied boolean is not accepted as proof.
- `CONFIRMED_NOT_EXECUTED` has only two eligible evidence paths:
  1. `NOT_STARTED` and no recorded `DispatchStarted`, plus independently
     verified proof that Executor invocation was impossible at the pre-dispatch
     boundary.
  2. `DISPATCH_UNKNOWN` with recorded `DispatchStarted`, plus authenticated
     authoritative non-execution attestation from the side-effect target.
- Timeout, process exit, cancellation, log gap, elapsed time and user
  recollection are context only and cannot establish non-execution. Eligible
  references must also pass an injected authenticity/scope verifier.
- `ABANDONED_WITH_RISK_ACCEPTED` is allowed only for `DISPATCH_UNKNOWN`.
  It requires a different new `ActionId` and a fresh `ApprovalGrant` bound to
  that ActionId and Workspace. The record retains original `DISPATCH_UNKNOWN`;
  the old Action is not retried or rewritten.
- The decision store must atomically append the immutable resolution record and
  advance the incident from OPEN to its terminal state. Same CommandId + same
  RequestHash is idempotent; a different hash conflicts. Acknowledgement loss
  is `CommitUnknown`; reconciliation is read-only and does not reapply the
  resolution.

The JVM Core delegates owner authentication, evidence authenticity and
replacement Approval validation to `RecoverySecurityVerifier`. This contract
does not implement credential APIs or a persistent Provider. Provider
durability and Human credential integration remain unverified pending their
separately authorized implementation/Spike.


Recovery retry semantics: `resolve` first performs read-only reconciliation by
CommandId + RequestHash. A previously applied identical decision returns the
existing record even though the incident is now terminal; a hash mismatch is
Conflict; unresolved evidence remains CommitUnknown and is never re-applied.
For ConfirmedNotExecuted, the verifier's verification reference is retained in
the immutable decision record as provenance.


The coordinator snapshots the caller-owned evidence collection before any
validation or verifier call and stores an unmodifiable evidence list in the
decision record. Before resolving, it reconciles CommandId + RequestHash:
confirmed-applied returns the existing record, hash conflict returns Conflict,
and unresolved reconciliation blocks append. This prevents both duplicate
terminal decisions and a second append after acknowledgement loss.


## Receipt/Event batch integrity

Each `CommandReceipt` carries an `eventBatchHash`. The canonical envelope hash
covers Event type/schema version, EventId, all typed payload fields and source
provenance (SourceKind/SourceId). Set-valued fields are sorted canonically.
The ordered batch hash commits to the sequence of envelope hashes.

Before reporting a command Committed, CommandCoordinator validates:
- Receipt starts exactly at ExpectedLastSequence + 1;
- Receipt command/hash/canonicalization/result code and event count match;
- the persisted EventPage covers the exact Receipt sequence range contiguously;
- the hash recomputed from persisted Events equals Receipt.eventBatchHash and
  the original pending batch hash.

Read-only reconciliation repeats the Receipt/Event range check. Missing,
truncated, shifted, reordered, source-mutated or payload-mutated Event rows are
not reported as Committed. Provider read failure remains unverified/unknown.
The DDL proposal stores the aggregate as command_receipts.event_batch_sha256.
