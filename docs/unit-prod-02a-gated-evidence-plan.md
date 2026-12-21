# UNIT-PROD-02A/02B — Gated persistence and side-effect evidence plan

Status: evidence-plan addendum for the approved storage-neutral Unit-02A/02B scope. This document decomposes existing NotVerified matrix cells; it does **not** authorize or implement an Android provider/runtime Spike, device testing, credential integration, ArtifactStore selection, or external dispatch.

Related contract: `docs/unit-prod-02a-eventstore-contract.md`  
Related schema proposal: `docs/unit-prod-02a-schema-v1.sql`  
Traceability source: THR-0007 v1.3, sections 1–4 (PB–PG, T-07–T-10, INV-1–6, R1–R6, XREQ-01–06).

## 1. Evidence rules

1. Every result is scoped to an exact source commit, test/tool version, provider/runtime version, device/OS, database generation, and fault-injection point.
2. A host SQLite or in-memory oracle may validate a contract or test harness. It cannot establish Android Runtime/provider behavior, process-kill durability, fsync/WAL guarantees, hardware power-loss durability, or trusted credential authenticity.
3. A process kill is not a power-loss test. A successful reopen is not proof that all storage layers honored a durability promise.
4. A failure to observe a row is not proof of NotCommitted unless the provider's authoritative transaction boundary and read path establish that conclusion. Otherwise retain CommitUnknown/RecoveryRequired.
5. Every test needs a positive control and a negative control. A test that passes when the relevant safety guard is deliberately bypassed is not acceptable evidence.
6. Unrun, unavailable, or inconclusive cells remain NotVerified. Do not infer coverage from adjacent cells.
7. Evidence must be raw and independently inspectable: test output, injector record, before/after DB snapshots or hashes, process identity/timestamps, provider/runtime metadata, and exact commit/run references.
8. Independent evaluation is a separate evidence dimension. Without an independent reviewer and documented independence basis, the result is NotVerified for independent evaluation.

## 2. Provider transaction contract (FI-PROVIDER-01..07)

### 2.1 Required provider boundary

The selected provider adapter must expose one atomic command operation with these preconditions and postconditions:

- The opened DB's singleton WorkspaceId equals the requested WorkspaceId.
- The active ProcessRun and current WriterEpoch are checked inside the same write transaction that inserts Events and the immutable Receipt. A preflight check alone is insufficient.
- CommandId lookup precedes append. Same CommandId + same RequestHash returns the existing immutable Receipt; same CommandId + different RequestHash returns Conflict without mutation.
- ExpectedSequence is checked against the committed tail inside that transaction.
- Event sequence insertion is contiguous; each immutable Receipt range begins immediately after the previous Receipt range, does not overlap, and covers an existing contiguous Event range.
- An Action identity row must reference the creating CommandReceipt and an Event sequence inside that Receipt's committed range; Workspace binding must match the DB singleton.
- Event batch validation completes before publication: non-empty batch, unique EventIds, allowlisted type/schema, valid source role and payload/hash constraints.
- Event rows, Receipt, and any in-scope Approval/identity/claim ledger changes commit atomically.
- Rejected/Conflict is state-neutral. No partial Event, Receipt, sequence, Approval consumption, or identity ledger update may survive.
- Approval grants begin PENDING and transition at most once to CONSUMED or INVALIDATED; terminal states cannot be reopened. ProcessRun closure/interruption invalidates every still-pending grant in the same database transaction boundary.
- Grant issuance and consumption require an ACTIVE ProcessRun. Consumption time must satisfy issuedAt <= consumedAt < expiresAt using the same ProcessRun monotonic clock; expiry-boundary consumption is rejected.
- A provider exception or lost acknowledgement does not imply rollback. The caller retains CommitUnknown until read-only reconciliation provides authoritative evidence.
- Reconciliation validates CommandId, RequestHash, Receipt range, contiguous sequence, EventIds, envelope hashes, batch hash, WorkspaceId and provenance. It never re-executes the command.

### 2.2 Provider acceptance matrix

| Evidence ID | Failure point / injector | Required oracle and positive control | Negative control (must fail) | Required raw evidence | Existing traceability |
|---|---|---|---|---|---|
| U02-EV-P01 | Transaction begin/lock acquisition fails before writes; inject begin error, busy/locked, interrupted connection | Event/Receipt/Approval/Action ledger and sequence snapshot unchanged; a clean subsequent command succeeds once | Bypass transaction error handling and report Committed, or allow any row/sequence change | Provider error code, transaction trace, before/after row dump + hashes, test log | FI-PROVIDER-01; T-07-01, T-10-01; PE-01/E-0 |
| U02-EV-P02 | Failure after physical Event INSERT and before Receipt INSERT; deterministic hook inside transaction | Full rollback after connection close/reopen; no EventId or sequence reservation survives; retry with same CommandId commits exactly once | Remove rollback/atomicity guard; any orphan Event or consumed sequence must make test red | Hook position, SQL trace, raw DB snapshot before/after reopen, Receipt/Event counts, retry trace | FI-PROVIDER-02; T-07-01; PE-01/E-0 |
| U02-EV-P03 | Failure after Receipt INSERT and before COMMIT | Full rollback of Event + Receipt + related ledger rows; retry commits once | Permit Receipt-only or Event-only state; test must detect mismatch | Same as P02 plus Receipt row/hash and foreign-key/integrity results | FI-PROVIDER-03; T-07-01, T-07-02; PE-01/E-0 |
| U02-EV-P04 | Commit succeeds but process is terminated before application acknowledgement | On reopen, exactly one immutable Receipt and exact Event range/hash exist; same CommandId+Hash reconciliation returns that Receipt; no re-execution | Force caller to treat timeout/exception as NotCommitted and submit a new CommandId; duplicate append must be detected | Kill boundary marker, process exit status, DB generation, reopen log, row dumps, exact Receipt/Event hashes, invocation count | FI-PROVIDER-04; T-07-02, T-09-02, T-09-06; PE-01/E-0 |
| U02-EV-P05 | WAL checkpoint/fsync/power interruption at documented persistence boundaries | Result must be either authoritative committed state or explicit Unknown/RecoveryRequired; never false NotCommitted or false Committed | Replace real power interruption with process kill, or infer durability from host SQLite; harness must reject this evidence substitution | Device/OS, provider/native SQLite versions, PRAGMA values, journal/synchronous settings, storage medium, power-cut procedure, raw DB/WAL/SHM artifacts, reopen/integrity results | FI-PROVIDER-05; T-08-04, T-08-07, T-09-06; PE-01/E-0 |
| U02-EV-P06 | Two actual processes/independent connections contend; stale WriterEpoch attempts a write | MVP permits at most one active owner; stale epoch/run is rejected inside transaction; no stale process commits after ownership changes | Same-process Mutex-only test or sequential fake authority is not accepted as cross-process fencing evidence | Process IDs, barrier schedule, owner/epoch history, SQL transaction traces, raw Event/Receipt ledger, stale write count | FI-PROVIDER-06; T-07-03, T-10-01, T-10-02; PE-01/E-0; XREQ-01 candidate |
| U02-EV-P07 | Restart with committed, unacknowledged, partial/corrupt or unavailable evidence | Exact Receipt/Event range/hash reconciliation; consistent state resumes; missing/contradictory evidence enters RecoveryRequired and blocks mutation/dispatch | Treat missing Receipt, truncated Event range, wrong hash, or read error as NotCommitted and retry | Before/after DB snapshots, sequence/hash recomputation, recovery state, mutation/dispatch attempt counters | FI-PROVIDER-07; T-07-02, T-09-02, T-09-06; PE-01/E-0 |

### 2.3 Schema migration acceptance (T-08-04)

| Evidence ID | Failure point / injector | Required oracle and positive control | Negative control (must fail) | Required raw evidence | Existing traceability |
|---|---|---|---|---|---|
| U02-EV-M01 | Inject failure before migration, after each DDL/data step, after schema ledger write but before COMMIT, after COMMIT before app acknowledgement, and during restart/retry | Each attempt leaves either the complete prior schema/version or the complete target schema/version; migration versions append without gaps; Workspace schema_version follows the immutable migration ledger; checksum and pre/post invariants match; retry is deterministic and idempotent; no mixed schema/ledger state is accepted | Allow schema version/ledger to advance while only part of DDL/data migration applied; skip a migration version; roll schema_version behind/ahead of ledger; skip checksum/invariant validation; treat process kill as power-loss evidence | Before/after sqlite_schema and table snapshots, schema/user_version and migration ledger rows/checksums, Workspace schema_version, provider/native SQLite version, transaction trace, restart/retry log, integrity/foreign-key checks, exact commit/run | T-08-04; T-08-01/03 where their legacy/contradiction cases apply; PE-01/E-0 |

This row is a migration-specific plan. Event/Receipt staging failures in P02/P03 are command-transaction atomicity evidence and do not close T-08-04. Migration execution remains NotVerified until a selected provider/runtime runs this injector matrix.

### 2.4 Provider implementation gate

The above tests are specifications, not currently runnable evidence. Before implementing the provider adapter, a separate authorization must identify the target Android Runtime/provider and the permitted device/test scope. Before claiming durability, execute the relevant rows on that exact provider/runtime/device configuration. A host SQLite run can be retained as a schema/SQL compatibility check only.

## 3. Security, recovery, dispatch, and workspace-fork evidence

| Evidence ID | Failure point / injector | Required oracle and positive control | Negative control (must fail) | Required raw evidence | Existing traceability |
|---|---|---|---|---|---|
| U02-EV-S01 | Human/Owner credential verifier receives non-Human, non-Owner, expired, stale, replayed nonce, cancelled or unavailable proof | Only the authenticated Workspace Owner with fresh per-approval proof can authorize; verifier unavailable fails closed; no Approval grant/consume or dispatch intent is appended on rejection | Boolean/caller-asserted identity, stale proof, replayed nonce or non-Owner must not pass | Platform authenticator result, principal/role binding, nonce lifecycle, policy version, verifier build/version, event/receipt snapshot | FI-SECURITY-01; T-09-03, T-09-04, T-10-05; PD-04; XREQ-02 candidate |
| U02-EV-S02 | Executor attestation is invalid, stale, scoped to another Action/Workspace/target, or cryptographically unverifiable | Evidence authenticity/scope verifier rejects it; incident remains OPEN; no NotExecuted decision is appended | Treat arbitrary JSON, unsigned text, timeout, process exit, cancellation or log gap as authoritative non-execution | Signed attestation bytes, signer/key identity and trust chain, target query reference, Action/Workspace binding, verifier output, decision-store snapshot | FI-SECURITY-02; T-09-04; PD-04; PE-05 |
| U02-EV-D01 | Kill/failure before and after DispatchStarted around real Executor invocation | Before durable DispatchStarted: Executor calls = 0. After DispatchStarted with lost outcome: DispatchUnknown; no automatic redispatch. Only authoritative target attestation can resolve NotExecuted | Retry on timeout/process exit, or infer Executor not called from missing log | Dispatch intent/started receipt, exact process boundary, Executor invocation trace, target-side idempotency/query result, verifier evidence | FI-DISPATCH-01; T-07-02, T-09-01, T-09-02, T-09-07; XREQ-03 candidate |
| U02-EV-C01 | Clone/restore while pending Approval, active Writer, unresolved Action, or DispatchUnknown exists | Fork opens under a new WorkspaceId in read-only RecoveryFork mode; inherited pending Approval/Claim cannot be consumed; unresolved Action cannot dispatch; newly created Actions use new IDs | Reopen clone as the original writable Workspace or dispatch inherited unresolved Action | Source/target WorkspaceId, backup generation, DB hashes, fork manifest, inherited ledger comparison, attempted mutation/dispatch counters | FI-CLONE-01; T-07-03, T-09-06, T-09-07; DR-04/DR-13 |
| U02-EV-A01 | Artifact publication interrupted before/after blob finalize, reference commit, backup, restore, GC, rename/fsync | No published reference without immutable blob whose hash/length match; unauthorized read is existence-obscuring; dangling/corrupt reference fails closed; GC cannot remove in-flight or referenced content | Permit ref-before-blob, mutable blob, BodyRef-as-capability, hash/size mismatch, or treat process kill as fsync/power-loss proof | Blob bytes/hash/length, manifest/reference, DB transaction, directory/WAL state, backup generation, GC lease/decision, access decision, raw fault trace | FI-ARTIFACT-01; PE-02/03/04; T-08-06 (P1); DR-05/DR-06/DR-07 |

### 3.1 Explicit authorization boundaries

- U02-EV-S01 requires separately approved platform credential/Keystore integration; no concrete OS API is selected here.
- U02-EV-S02 and U02-EV-D01 require a trusted external Executor/target protocol. The current provider-neutral RecoveryCoordinator and test verifier are not that integration.
- U02-EV-C01 defines expected clone/restore safety behavior; it does not authorize implementing backup/restore or a device-level fork workflow in this unit.
- U02-EV-A01 defines the fixed cross-mode Artifact safety invariants only. Mode A/B, capacity, retention, deletion, backup/export, GC implementation and physical durability remain unselected/gated. Do not implement either physical mode under this plan.
- Multi-process contention is a negative test of the MVP rejection boundary, not a commitment to support concurrent multi-process writing.

### 3.2 Recovery command hash integrity

RecoveryResolutionCommand RequestHash is canonicalized from the incident reference, resolution, reason, Human principal, reauthentication proof reference, monotonic decision timestamp, ordered evidence references/kinds, replacement ActionId, and full replacement Approval binding. CommandId is excluded as the idempotency key. The coordinator recomputes the hash from its immutable evidence snapshot; mismatch is rejected before Store reconciliation, owner authentication, evidence verification, or append. Negative controls must mutate each semantic input while retaining the prior hash and confirm no Store/Verifier call occurs.

The storage-neutral verifier ports have the following mandatory trust contract:

- Owner/Human verification must authenticate the proof reference, bind it to the exact principal and Workspace, establish current HUMAN + Workspace Owner authority, enforce freshness for this decision, and reject stale/replayed challenges. A caller-supplied role flag or a non-empty reference is not evidence. Verifier or credential-store unavailability fails closed.
- NotExecuted verification must validate the referenced evidence bytes, provenance/signature or authoritative source, freshness, non-replay, and exact Workspace/incident/original-Action scope. A pre-dispatch proof must establish that Executor invocation was impossible before durable DispatchStarted. A post-dispatch proof must be an authoritative target-side attestation/query. Local timeout, process exit, cancellation, log gap, or recollection is insufficient.
- Replacement Approval verification must validate that the replacement ActionId is newly allocated/unused, and validate grant authenticity, unused status, strict expiry (now < expiresAt), current ProcessRun, Workspace, replacement ActionId, canonical replacement RequestHash, target Version, PolicyVersion, issuing Human principal, and nonce. It fails closed if the monotonic clock or approval ledger is unavailable. Verification does not consume the grant; consumption belongs atomically with the replacement Command's Event/Receipt commit.
- RecoveryDecisionStore.appendIfOpen must atomically compare-and-set OPEN and recheck WorkspaceId, original ActionId, DispatchOutcome, and DispatchStarted-recorded facts against the verified snapshot before appending the immutable record. A stale snapshot must be rejected without a decision.
- RecoveryDecisionStore reconciliation is read-only: ConfirmedNotApplied requires authoritative durable evidence; otherwise it returns RemainsUnknown. Same CommandId + same hash returns the original record; a different hash conflicts.
- The append-only RecoveryResolutionRecord retains the reauthenticationProofRef, ordered evidence references, evidence-verification reference, both original dispatch facts (DispatchOutcome and whether DispatchStarted was recorded), and replacement Action/Approval identifiers so the decision can be audited without treating a RequestHash as a substitute for its evidence references.

These are adapter obligations, not claims that a real credential, evidence, or Approval adapter exists. The current in-memory verifier is a contract test double only.

## 4. Requirement-to-evidence traceability

This plan reuses existing requirement IDs and does not create or promote new P0 requirements.

| Requirement / invariant | Evidence rows | Contract / test family | Status rule |
|---|---|---|---|
| T-07-01 Atomic batch | P01–P03 | Provider transaction atomicity | NotVerified until target provider tests pass |
| T-07-02 Commit ACK loss / reconciliation | P03–P04, P07, D01 | Receipt/Event reconciliation and no re-execution | NotVerified until provider + dispatch boundary evidence exists |
| T-07-03 ProcessRun / Writer competition | P06, C01 | WriterEpoch fencing and RecoveryFork identity | In-memory oracle is not provider fencing evidence |
| T-08-04 DDL migration fault injection | M01 | Migration transaction/reopen/retry and schema ledger integrity | NotVerified until provider migration tests run |
| T-08-07 Provider transaction and durability (P1) | P01–P06 | Provider-specific transaction/locking/durability | Separate provider/device gate |
| T-09-01 Operation × failure × ACK | D01 | Dispatch/Approval/receipt boundary | NotVerified until real Executor boundary exists |
| T-09-02 CommitUnknown reconciliation | P04, P07, D01 | Exact same-command reconciliation | In-memory/stub tests remain limited evidence |
| T-09-03 RecoveryRequired allow/deny | S01, S02, P07 | Security-gated Recovery mode | Real identity and trusted evidence adapter required |
| T-09-04 Recovery resolution | S01–S02, D01 | Owner, reauth, evidence authenticity | NotVerified until real verifier integrations exist |
| T-09-06 Startup recovery | P04–P07, C01 | Reopen, recovery barrier, dispatch suppression | NotVerified until provider/runtime integration |
| T-09-07 ActionId reuse / duplicate dispatch | D01, C01 | Workspace-scoped identity and external idempotency | NotVerified until target-side evidence exists |
| T-10-01 Single-writer enforcement | P01, P06 | Provider lock/epoch transaction | Same-process fake does not close this requirement |
| T-10-02 Deterministic concurrency | P06 | Barrier-controlled concurrent append/approval/claim | NotVerified until independent connections/processes run |
| PE-01 / E-0 durability | P01–P07 | Provider/runtime/device evidence | NotVerified; host SQLite is supplemental only |
| PE-02/03/04 retention, security, Context body | A01 | Artifact/retention/backup contract | NotVerified; physical ArtifactStore not selected |
| PE-05 diagnostic evidence independence | S02 | Evidence provenance/failure-domain review | NotVerified until independent storage/trust basis is demonstrated |
| PD-04 actor-authentication scope | S01–S02 | Human/AI/Executor principal separation | NotVerified pending real platform/target verifier |
| XREQ-01/02/03 | P06, S01, D01 | Candidate crosswalk only | Candidate namespace only; not formally adopted P0 |

PB–PG closure remains 0/32 unless each original item independently satisfies its full evidence/decision closure conditions. The mapping above is a navigation aid, not a Pass assertion. T-08-07 remains P1; PE-02/03/04 and T-08-06 are not promoted to P0.

## 5. Evidence bundle format

Each executed row should produce one immutable evidence bundle with:

- `EvidenceId`, row ID, requirement IDs, contract version and test procedure version;
- exact Git commit SHA, workflow run/job IDs, test names and result;
- provider/runtime/native SQLite versions, PRAGMA output, device model, OS/API, storage/journal configuration;
- DB identity (WorkspaceId), schema version, backup generation, ProcessRunId and WriterEpoch where applicable;
- injector name, exact injection boundary, seed/barrier schedule, UTC timestamps and process IDs;
- before/after raw database snapshots or canonical row dumps, WAL/SHM artifacts where relevant, hashes and integrity-check output;
- Event/Receipt/Approval/Action counts, sequence range, Event batch hash, command/dispatch invocation counts;
- verifier inputs and outputs, trust-chain metadata, and decision record where applicable;
- positive-control and negative-control outcomes;
- raw observation references, reviewer identity, independence basis, adjudication and explicit Pass/Fail/Inconclusive/NotRun/NotVerified status.

Evidence correction is append-only: preserve the original bundle and add a superseding record with reason. Never overwrite a failed or inconclusive observation.

## 6. Current execution state and next gates

- Current PR #4 tests cover provider-neutral in-memory oracles and deliberately inconsistent provider-result stubs. They do not execute U02-EV-P01..P07 against a persistent provider.
- The checked-in schema validator uses host Python sqlite3. It is a schema/constraint smoke test, not Android Runtime/provider, WAL/fsync, process-kill or power-loss evidence.
- No Android provider/runtime, credential adapter, trusted Executor, ArtifactStore physical mode or backup/restore implementation is selected or authorized by this document.
- The next authorized action is documentation/contract refinement and mapping only. Any actual provider, device, Keystore, external dispatch, ArtifactStore, backup/restore, or model/runtime Spike requires separate explicit user authorization.
- Unit-02A/02B completion, THR-0007 FormalPass, and independent evaluation remain unclaimed.


## PR #4 workspace-core reconciliation acceptance addendum (2026-12-21)

PR #4 is workspace-core-only. NoReceiptCandidate is an observation only and must
map to Unknown. ConfirmedNotCommitted is not exposed by the PR #4 EventStore or
Coordinator reconciliation APIs.

A CommandBatchExpectation is created only by CommandCoordinator from the exact
deep immutable batch snapshot submitted to the Store, bound to that invocation's
CommandId and RequestHash. It carries positive eventCount and eventBatchHash as
one opaque value. CommitUnknown returns the expectation so the same in-process
attempt can be reconciled. After restart, if the original Intent and its binding
cannot be recovered, reconciliation returns Unknown without relying on Receipt
and Event self-consistency.

The expectation guarantees same-invocation batch identity, not semantic
correctness of upstream Intent construction. The sole Application Owner must
derive CommandRequest and PendingEvent batch from the same immutable Intent.
RequestHash and EventBatchHash are distinct hash domains.

ConfirmedCommitted requires exact request/expectation identity, Receipt binding,
expected count/hash, exact contiguous Event range, unique EventIds, and readback
batch hash equality. Missing or inconsistent evidence fails closed.

Negative controls:
- NC-PR4-01: Receipt absence maps to Unknown; no retry authorization.
- NC-PR4-02: arbitrary evidenceRef cannot produce NotCommitted (API variant removed).
- NC-PR4-03: no original expectation => Unknown, Store lookup skipped.
- NC-PR4-04: expectation from another CommandId/RequestHash is rejected.
- NC-PR4-05: Receipt/Event self-consistency cannot override a different original batch expectation.
- NC-PR4-06: count mismatch is rejected.
- NC-PR4-07: batch hash mismatch is rejected.
- NC-PR4-08: expectation reuse across commands is rejected.
- NC-PR4-09: restart without recoverable Intent provenance remains Unknown.
- NC-PR4-10: readback unavailable/incomplete/malformed cannot confirm.
- NC-PR4-11: historical WriterEpoch/ProcessRunId differences alone do not reject.
- NC-PR4-12: reconciliation is read-only and never calls execute.
- NC-PR4-13: CommandCoordinator is not an Application Owner or ActiveSnapshot publisher.

Separate Receipt/Event reads require Provider conformance proof of atomic Event +
Receipt commit, append-only immutability, complete range reads, and fail-closed
behavior. No Provider durability claim is made by the in-memory oracle.


Additional negative control:
- NC-PR4-15: expectation reuse with a different WorkspaceId, ExpectedLastSequence, WriterEpoch, ProcessRunId, or canonicalizationVersion is rejected before Provider lookup, even when CommandId and RequestHash are unchanged.
