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
3. Look up CommandId: same RequestHash returns the existing immutable Receipt without append; different RequestHash returns Conflict with no mutation. Read-only reconciliation must expose the different-hash case as explicit CommandHashConflict, not RemainsUnknown.
4. Compare ExpectedSequence with the current committed event tail; mismatch is Rejected/StaleSequence with no mutation.
5. Validate the complete batch before writing: non-empty, unique EventIds, known event catalog/schema, source role, payload hash/size limits.
6. Allocate contiguous sequence values from the current tail.
   The schema rejects skipped Event sequence numbers and requires each Receipt range to begin immediately after the previous Receipt and cover exactly the existing contiguous Event rows. Action identity provenance must point to an Event inside its creating Receipt range.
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
Grant status is one-way: PENDING -> CONSUMED or INVALIDATED. Terminal grants cannot be reopened. Closing/interruption of a ProcessRun invalidates its remaining pending grants. Grant issuance/consumption requires an ACTIVE ProcessRun, and consumption time must satisfy issuedAt <= consumedAt < expiresAt on that ProcessRun's monotonic clock.

## Recovery

CommitUnknown is resolved by EventStore evidence only. DispatchUnknown is not resolved by the EventStore and must never cause automatic external redispatch. Recovery decisions append new facts; they never rewrite historical dispatch facts. ConfirmedNotExecuted requires independent evidence, not timeout, process exit, cancellation request, missing log, or user recollection.

## Schema

docs/unit-prod-02a-schema-v1.sql contains the proposed schema. scripts/validate_unit_prod_02a_schema.py executes the checked-in SQL and checks key constraints using host Python sqlite3 for Workspace identity, ProcessRun lifecycle/active-run gating, contiguous Event/Receipt ranges, ActionId creation provenance, WriterEpoch, append-only Events, immutable CommandReceipts, and one-way/expiry-bound Approval grant consumption and restart invalidation.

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
No automatic retry is performed. Reconciliation is read-only. ReceiptCandidate is
untrusted provider evidence; NoReceiptCandidate is only an observation and maps
to Unknown. PR #4 never emits ConfirmedNotCommitted and never treats Receipt/Event
absence as proof of rollback. A ReceiptCandidate can become ConfirmedCommitted
only when the Coordinator has the opaque CommandBatchExpectation from the original
execute invocation and the Receipt plus exact persisted Event range/count/hash
all match that expectation.

A returned Receipt is checked against CommandId, RequestHash,
canonicalizationVersion, the mandatory expected event count, and the mandatory
expected eventBatchHash from CommandBatchExpectation. Missing original expectation
returns Unknown without Store lookup. Any mismatch becomes RecoveryRequired; it
is never reported as Committed. WriterEpoch and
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
  advance the incident from OPEN to its terminal state.
  The Coordinator must compare the complete Store-returned `RecoveryResolutionRecord`
  for both `Appended` and `AlreadyApplied` with the exact immutable decision submitted.
  A mismatch after append is `RecoveryRequired`, never a successful resolution. Same CommandId + same
  RequestHash is idempotent; a different hash conflicts. Acknowledgement loss
  is `CommitUnknown`; reconciliation is read-only and does not reapply the
  resolution.

`RecoveryResolutionHasher` derives RequestHash from the incident reference, resolution, reason, Human principal, reauthentication proof reference, monotonic decision timestamp, ordered evidence references/kinds, replacement ActionId, and every replacement Approval binding. CommandId is excluded as the idempotency key. The coordinator recomputes the hash from the immutable evidence snapshot and rejects a mismatch before reconciliation, authentication, verification, or append.

The JVM Core delegates owner authentication, evidence authenticity and
replacement Approval validation to `RecoverySecurityVerifier`. This contract
does not implement credential APIs or a persistent Provider. Provider
durability and Human credential integration remain unverified pending their
separately authorized implementation/Spike.


Recovery retry semantics: `resolve` first performs read-only reconciliation by
CommandId + RequestHash. The provider returns an `AppliedCandidate`, not a
semantic confirmation; `resolve` compares the complete record with the immutable
command before returning AlreadyApplied. The public key-only
`lookupByIdempotencyKey` API also returns only an AppliedCandidate. Only
`reconcile(command)` may return ConfirmedApplied after exact semantic comparison.
Hash mismatch is Conflict; unresolved evidence remains CommitUnknown and is never
re-applied.
For ConfirmedNotExecuted, the verifier's verification reference is retained in
the immutable decision record as provenance.


The coordinator snapshots the caller-owned evidence collection before any
validation or verifier call and stores an unmodifiable evidence list in the
decision record. Before resolving, it reconciles CommandId + RequestHash:
the provider's AppliedCandidate is compared with the full immutable command
before the existing record is returned; hash conflict returns Conflict, and
unresolved reconciliation blocks append. This prevents both duplicate
terminal decisions and a second append after acknowledgement loss.


## Receipt/Event batch integrity

Each `CommandReceipt` carries an `eventBatchHash`. The canonical envelope hash
covers Event type/schema version, EventId, all typed payload fields and source
provenance (SourceKind/SourceId). Set-valued fields are sorted canonically.
The ordered batch hash commits to the sequence of envelope hashes.

Before invoking WriterAuthority or the Store, CommandCoordinator snapshots the caller-owned Event batch; later caller mutation cannot replace the submitted batch.

Before reporting a fresh command execution Committed, CommandCoordinator validates:
- Receipt WriterEpoch and ProcessRunId exactly match the CommandRequest used for this append;
- Receipt starts exactly at ExpectedLastSequence + 1;
- Receipt command/hash/canonicalization/result code and event count match;
- the persisted EventPage covers the exact Receipt sequence range contiguously;
- every returned Event at zero-based offset `i` has `sequence == firstSequence + i`; count, first/last metadata and aggregate hash alone do not prove continuity;
- the hash recomputed from persisted Events equals Receipt.eventBatchHash and
  the original pending batch hash.

Historical reconciliation is intentionally different: a valid historical Receipt may carry an older WriterEpoch or ProcessRunId than the current caller. Reconciliation verifies the original CommandId/RequestHash and immutable Receipt/Event evidence, but must not compare historical provenance to the current WriterClaim. A fresh execute response with mismatched WriterEpoch or ProcessRunId is contradictory evidence and returns RecoveryRequired, never Committed.

Read-only reconciliation repeats the Receipt/Event range check against the
mandatory original CommandBatchExpectation. Missing, truncated, shifted,
reordered, source-mutated or payload-mutated Event rows are not reported as
Committed. Provider read failure remains unverified/unknown.
The DDL proposal stores the aggregate as command_receipts.event_batch_sha256.


## Failure Model × Persistence Point × Operation matrix (v0.1)

This matrix separates failures exercised by the provider-neutral in-memory
contract oracles from failures that require the still-unselected persistent
provider. An in-memory PASS is not SQLite/Android durability evidence.

| ID | Operation / persistence point | Injector / test | Oracle and negative control | Evidence status |
|---|---|---|---|---|
| FI-CMD-01 | Writer preflight before Store call | Advance WriterEpoch; `staleWriterIsRejectedBeforeStoreIsCalled` | Rejected; Store execute call count remains zero | Verified by current same-HEAD CI |
| FI-CMD-02 | Empty batch before Store call | Empty event list; `emptyBatchIsRejectedBeforeStoreIsCalled` | Rejected; Store execute call count remains zero | Verified by current same-HEAD CI |
| FI-STORE-01 | Event rows staged, before Receipt staging | `AFTER_EVENT_STAGING`; `preCommitFailuresAtEachStagingBoundaryLeaveNoPartialRowsAndCanBeRetried` | Event/Receipt snapshots unchanged; same CommandId can commit once afterward | Verified in-memory oracle |
| FI-STORE-02 | Receipt staged, before atomic publication | `AFTER_RECEIPT_STAGING`; same test | Event/Receipt snapshots unchanged; no partial publication | Verified in-memory oracle |
| FI-STORE-03 | Commit completed, acknowledgement lost | `loseNextCommitAcknowledgement`; `commitUnknownCanBeReconciledWithoutReexecution` | CommitUnknown; read-only reconcile finds original Receipt; one Event only | Verified in-memory oracle |
| FI-STORE-04 | Duplicate EventId within batch | Duplicate EventId; `duplicateEventIdBatchIsRejectedAtomically` | Rejected; no Event or Receipt rows | Verified in-memory oracle |
| FI-STORE-05 | Existing CommandId with different RequestHash | Change hash; `sameCommandWithDifferentHashConflictsWithoutMutation` | Conflict; before/after snapshots equal | Verified in-memory oracle |
| FI-STORE-06 | ExpectedSequence is stale | Stale sequence; `staleSequenceIsRejectedAndStateNeutral` | Rejected; before/after snapshots equal | Verified in-memory oracle |
| FI-RECEIPT-01 | Receipt firstSequence does not follow ExpectedLastSequence | Fake mismatched Receipt; `receiptFirstSequenceMustFollowExpectedSequenceTail` | RecoveryRequired; never report Committed | Verified with negative-control stub |
| FI-RECEIPT-02 | Receipt sequence range has wrong event count | Fake range; `receiptSequenceRangeMustMatchEventBatchSize` | RecoveryRequired | Verified with negative-control stub |
| FI-EVENT-01 | Persisted Event payload/source differs from submitted batch | Tampered EventPage; `committedReceiptRequiresMatchingPersistedEventPayloadAndSource` | Recomputed Event batch hash mismatch; RecoveryRequired | Verified with negative-control stub |
| FI-EVENT-02 | Store changes both Receipt hash and persisted Events | Changed batch hash + matching tampered page; `receiptAndPersistedEventsCannotAgreeOnAChangedBatch` | Receipt hash differs from original submitted batch; RecoveryRequired | Verified with negative-control stub |
| FI-EVENT-03 | EventPage contains duplicate, skipped, reordered or non-contiguous per-row Sequence values while count/first/last/hash metadata are self-consistent | Fake EventPage with sequences `[1,1,3]` and matching recomputed batch hash; `reconciliationRejectsDuplicateAndSkippedSequencesEvenWhenBatchHashMatches`; contiguous positive control | RecoveryRequired for malformed range; valid `[1,2,3]` remains accepted | Verified with negative-control stub |
| FI-EVENT-03 | Reconciliation returns a different persisted Event batch | Tampered EventPage; `reconciliationRejectsPersistedEventBatchHashMismatch` | Reconciliation cannot confirm committed | Verified with negative-control stub |
| FI-EVENT-04 | Intent-bound expectation differs from Receipt/Event batch | Expectation generated from a different immutable batch; `reconciliationRejectsExpectationForDifferentBatch` | Reconciliation returns RecoveryRequired before commit confirmation | Verified with negative-control stub |
| FI-RECON-01 | Receipt lookup returns no row | `NoReceiptCandidate`; `receiptAbsenceIsOnlyAnObservationAndMapsToUnknown` | Unknown; no retry permission or NotCommitted result | Verified with negative-control stub |
| FI-RECON-02 | Original expectation is unavailable after restart | Call reconcile without expectation; `missingOriginalExpectationReturnsUnknownWithoutStoreLookup` | Unknown; Store is not queried | Verified with negative-control stub |
| FI-RECON-03 | Expectation is bound to another CommandId | Reuse expectation from another command; `expectationFromAnotherCommandCannotConfirmReceipt` | RecoveryRequired; Store is not queried | Verified with negative-control stub
| FI-RECOVERY-01 | Weak non-execution evidence only | Timeout/process exit/cancellation/log gap/user recollection tests | Rejected; incident remains OPEN; append not called | Verified with negative controls |
| FI-RECOVERY-02 | Owner Human reauthentication denied | Owner verifier false; `ownerReauthenticationIsMandatory` | Rejected; no decision append | Verified with test verifier |
| FI-RECOVERY-03 | Recovery decision fails before atomic publication | `failBeforeCommit`; `preCommitFailureLeavesIncidentOpenAndNoDecision` | Incident remains OPEN; no decision record | Verified in-memory oracle |
| FI-RECOVERY-04 | Recovery commit completed, acknowledgement lost | `loseNextAcknowledgement`; `acknowledgementLossIsReconciledWithoutReapplying` | CommitUnknown; read-only reconcile finds one decision | Verified in-memory oracle |
| FI-RECOVERY-05 | Recovery CommandId reused with another hash | Change RequestHash; `sameCommandDifferentHashConflicts` | Conflict; no second decision | Verified in-memory oracle |
| FI-RECOVERY-06 | Abandonment after DispatchUnknown | New ActionId + Approval; `riskAcceptanceRequiresNewActionAndApprovalAndPreservesUnknown` | Original DispatchUnknown retained; old Action not retried | Verified with test verifier |
| FI-RECOVERY-07 | Store returns an Appended/AlreadyApplied record whose fields differ from the exact immutable decision submitted | Mutate returned record reason/evidence/bindings after store acceptance; `storeReturnedRecoveryRecordMustMatchTheRequestedDecision` | RecoveryRequired; never report successful resolution; durable append is not silently undone | Verified with negative-control in-memory oracle |

### Provider / Runtime cells still NotVerified

| ID | Operation / persistence point | Required injector | Required oracle / negative control | Status |
|---|---|---|---|---|
| FI-PROVIDER-01 | SQLite transaction begin / lock acquisition | Provider transaction-begin failure | No Event, Receipt, Approval or sequence mutation | NotVerified; provider not selected |
| FI-PROVIDER-02 | After physical Event INSERT, before Receipt INSERT | Abort/kill at exact transaction point | Full rollback; no partial rows after reopen | NotVerified; provider not selected |
| FI-PROVIDER-03 | After Receipt INSERT, before COMMIT | Abort/kill at exact transaction point | Full rollback; no partial rows after reopen | NotVerified; provider not selected |
| FI-PROVIDER-04 | COMMIT returned by SQLite, process killed before app acknowledgement | Process kill at commit/ack boundary | Reopen and reconcile exactly one Receipt/Event batch | NotVerified; device Spike separately gated |
| FI-PROVIDER-05 | WAL/fsync/power-loss boundary | Platform-level interruption | Durable commit or explicit unknown; never false NotCommitted | NotVerified; device Spike separately gated |
| FI-PROVIDER-06 | Competing process / stale WriterEpoch | Two real processes and stale epoch | Provider transaction fences stale writer atomically | NotVerified; MVP multi-process unsupported |
| FI-PROVIDER-07 | Restart and Receipt/Event reconciliation | Process restart with persisted DB | Exact sequence/hash/range verification after reopen | NotVerified; provider not selected |
| FI-SECURITY-01 | Workspace Owner Human / reauthentication | Real platform credential verifier | Non-Human, non-Owner, stale proof and replayed proof all fail closed | NotVerified; Keystore/device API separately gated |
| FI-SECURITY-02 | Executor attestation authenticity | Invalid signature, wrong Action, stale query, wrong target | Evidence rejected; incident remains OPEN | NotVerified; trusted Executor adapter absent |
| FI-DISPATCH-01 | DispatchStarted / external side-effect ambiguity | Kill around real Executor call | DispatchUnknown never auto-redispatched; NotExecuted needs target attestation | NotVerified; External Executor separately gated |
| FI-ARTIFACT-01 | Artifact publish/read/GC/backup crash boundaries | Blob store crash/rename/fsync/backup faults | No dangling published ref; hash/size mismatch fails closed | NotVerified; ArtifactStore A/B unselected |
| FI-CLONE-01 | Clone/Restore RecoveryFork | Clone/restore with unresolved Action/Approval | New WorkspaceId; inherited unresolved Actions cannot dispatch | NotVerified; provider/fork implementation absent |

### Evidence interpretation

- “Verified in-memory oracle” means only the deterministic JVM test double behaved
  as specified. It does not establish persistence, process-crash behavior, fsync,
  WAL, cross-process fencing or platform credential authenticity.
- “Verified with negative-control stub” means the Coordinator rejected deliberately
  inconsistent provider evidence. It does not establish that a real provider
  produces authentic evidence.
- Provider/Runtime/security/dispatch/artifact cells remain NotVerified until their
  separately gated implementation and fault injection exist. No unrun cell is
  inferred from a neighboring passing test.


## PR #4 Design Fix scope (2026-12-21)

This PR is a **workspace-core-only, storage-neutral EventStore foundation**.
Its sequence/API/DDL do not claim support for runtime or supervisor-audit Streams
and do not define a Workspace-global sequence. Three-Stream integration belongs
to a later Unit.

WorkspaceApplicationService remains the sole Application-level Command Owner
and ActiveSnapshot publisher. CommandCoordinator is a subordinate
transaction/Receipt/Event verifier only; it is not a second Application command
entrypoint and does not publish ActiveSnapshot. It remains public for the current
module contract; consumers must not expose it as an Application ingress.

### Reconciliation proof boundary

- PR #4 has no ConfirmedNotCommitted result at either Provider or Coordinator
  reconciliation boundary. NoReceiptCandidate means only that one lookup found
  no Receipt; Coordinator maps it to Unknown. It is not proof of transaction
  rollback, absence of Events, or inability of an old writer to commit later.
- CommandCoordinator.execute snapshots the actual submitted Event batch and
  creates an opaque CommandBatchExpectation bound to that invocation's
  CommandId and RequestHash, with positive event count and ordered batch hash.
  On CommitUnknown (including ambiguous Store exception or unavailable
  post-commit readback), this expectation is returned to the caller for
  read-only reconciliation.
- reconcile(request, expectation) requires that opaque value. It validates
  CommandId/RequestHash binding, Receipt command/hash/canonicalization/result,
  expected count and batch hash, exact contiguous Event range, unique EventIds,
  and readback batch hash. Only full agreement yields ConfirmedCommitted.
- reconcile(request) without the original expectation returns Unknown without
  querying the Store. An expectation from another CommandId/RequestHash is
  rejected before Store lookup.
- The opaque expectation proves that the expected batch came from the exact
  immutable batch snapshot submitted in the original Coordinator invocation and
  is associated with that invocation's CommandId/RequestHash. It does not
  independently prove that an upstream caller derived the request and batch
  from the same business Intent. The Application Owner must bind both from one
  immutable intent. PR #4 adds no durable Intent/PlanPrepared storage; after
  restart, if that provenance cannot be recovered, the result remains Unknown.
  RequestHash and EventBatchHash are separate hash domains.
- Receipt and Event reads may remain separate only where a Provider contract
  guarantees atomic Event+Receipt commit, immutable append-only rows, complete
  range reads, and fail-closed behavior on missing/mutated data. A Provider
  unable to establish these guarantees cannot yield ConfirmedCommitted.
- Provider/SQLite implementation and Attempt-bound NoCommit/NoLateCommit proof,
  durable Intent persistence, three Streams, ActiveSnapshot integration and
  UNIT-PROD-02 full Acceptance remain later gates.


### Full CommandRequest binding for CommandBatchExpectation (2026-12-21)

The opaque expectation binds not only CommandId and RequestHash, but the complete
stable CommandRequest identity: WorkspaceId, CommandId, RequestHash,
ExpectedLastSequence, WriterEpoch, ProcessRunId and canonicalizationVersion.
A changed value in any of these fields is rejected before Provider reconciliation.
This prevents reusing an expectation across Workspace or across a changed retry
fence even when the logical CommandId/RequestHash pair is unchanged.
