# Runtime boundary (UNIT-RUNTIME-LITERTLM)

Android-independent JVM Runtime pipeline for a future LiteRT-LM adapter.
No Android module, LiteRT-LM SDK dependency, model, or device work is included;
those remain separate gates. Draft/Open/unmerged; no Ready/merge/Unit
completion is claimed. Dispatcher/durable-dispatch implementation in this PR
is under the user's implementation GO for this slice (2026-12-20); Android,
SDK, model, device, and real Provider durability remain separately gated.

## Contract

- Single Admission owner serializes Ingress; the Reducer is the sole transition
  and EffectInstruction issuer. Admission mints EffectIds and returns results.
- Resource phase and Generation phase are orthogonal axes.
- Observer Delivery ledger (`pendingDeliveries`) and Effect/Dispatch ledger
  (`dispatchLedger`) are separate and never mixed.
- `RuntimeOptions` / `GenerationRequest` travel Ingress -> Effect -> Host and
  are never copied into `PipelineState`. Prompt text is not persisted in Trace;
  metadata is allowlist-classified, unknown items fail closed.
- Host boundary is stateless (`RuntimeHostBoundary`): the host executes
  Effects and returns observations as Ingress. The old `RuntimePort`,
  `RuntimeLifecycle`, and `GenerationEventGate` are removed.
- Operation terminal state is authoritative; notifications only wake waiters,
  which re-query (before/after subscribing, on notification, at a finite
  interval, and finally at timeout). A Pending wait timeout never fails the
  Operation.
- PrimaryFault is first-fault-wins. FAULTED-state late same-generation events
  are absorbed with a saturating diagnostic counter (best effort; unpersisted
  diagnostics are not treated as persisted and may be lost on restart).
- The unresolved-for-close set is the single shared definition
  (`PipelineState.unresolvedForCloseEffectSequences`): `PENDING_REPORT`
  (Effect emitted, Outcome not yet reported) plus `UNKNOWN_UNRESOLVED`
  (DispatchUnknown reported, not yet Resolved), including records restored
  from a previous Run. Normal Close is barred while this set is non-empty
  (checked after epoch/phase/ID classification, so stale or malformed Close
  keeps its own decision); emergency Close requires a bound and
  independently verified `RiskAcceptanceRecord` covering exactly this set
  (below); Resolution never auto re-dispatches. Watermark is the largest
  EffectSequence with all Dispatch reports accepted up to it; it does not
  imply execution success or resolution.
- Structural IDs are exactly `(runId, localSequence)` for Epoch, Operation,
  and Generation (P1-1): no nullable-Run or arbitrary-String legacy form
  exists in the production contract. `RuntimeIdAllocator` is the sole
  allocator, sharing one monotonic local sequence across the three kinds
  within a Run; after `Long.MAX_VALUE` it is exhausted and further
  allocation fails closed instead of wrapping/reusing. The Run ID is
  generated at startup and renewed on restart (sequences may then restart);
  any foreign-Run Epoch/Operation/Generation ingress is rejected as
  StaleRun, state-neutral. Allocator sharing is a composition contract:
  uniqueness holds only within one `RuntimeIdAllocator` instance, whose
  constructor is public with a caller-chosen first sequence, so two
  allocators for the same Run mint duplicate `(runId, localSequence)`
  IDs. The production composition root must create exactly one allocator
  per Run and share it with Admission, the Host boundary, and every
  minting call site. This slice has no composition root / RunContext
  enforcing that; single-instance sharing is a production integration
  gate, pinned visible by the negative-control test
  `two_allocators_for_same_run_mint_duplicate_ids` (same localSequence
  under a different RunId stays a distinct, allowed ID).
- Automatic Runtime tool calling is prohibited at the contract boundary.
- `DeliveryDispatcher` invokes observer/ack/failure/discard callbacks outside
  its internal lock; reentrant and cross-thread dispatch is queued and
  serialized without deadlock. Observer failure is reported once, every
  queued ticket is drained with an explicit `onDeliveryDiscarded` fact (never
  silently cleared), later tickets in the failed state are discarded the
  same way, and no ticket is redelivered. JVM Error drains/discards queued
  tickets explicitly and then propagates; the ticket current at the Error
  is neither acknowledged nor reported failed/discarded (its consumption is
  unknown and invoking another callback during a JVM Error is unsafe) and
  is retained explicitly as `DeliveryDispatcher.unresolvedTicket` --
  fail-closed pending for caller reconciliation, never silently dropped or
  redelivered (P1-2). Callers can re-query at any time via
  `ticketState(ticket)` (`QUEUED` / `DELIVERING` / `UNRESOLVED_ERROR` /
  `NOT_QUEUED`), `unresolvedTicket`, and `isFailed`; re-query is a snapshot
  only and never redelivers or acknowledges.

## Dispatch ledger vs Trace/EventStore (durability boundary)

Trace/EventStore is the sole authoritative dispatch history; there is no
second Dispatcher journal. The in-memory `dispatchLedger` is a projection
only.

- `RuntimeTracePort` is the storage-neutral append/read port:
  `appendDispatchStarted` / `appendDispatchOutcome` /
  `appendDispatchResolution` / `appendRiskAcceptance` return
  `COMMITTED` / `NOT_COMMITTED` / `UNKNOWN`; `verifyRiskAcceptance` checks a
  record exists in the authoritative history; `loadDispatchHistory` reads the
  full history for replay. EventType/schema/upcast and ArtifactStore details
  are undecided and are not fixed by this port.
- Persistence boundary, explicitly: `RuntimeAdmission.admit()` does **not**
  durably append Admission transitions. The supported execution boundary is
  `RuntimeEffectExecutor` (Admission -> Gate composition): every emitted
  Effect runs only through `DurableDispatchGate` with the DispatchStarted
  record derived from the Admission ledger projection (exact
  Run/Epoch/EffectId/EffectSequence/kind target; EffectSequence is minted
  only by the Reducer, in instruction order), requiring a COMMITTED append
  before calling the host; NOT_COMMITTED, UNKNOWN, BindingMismatch, and
  ordinary port exceptions prohibit execution (no blind retry; JVM Error
  propagates). The Gate's `expectedRunId` is mandatory: every
  DispatchStarted record must belong to that Run, so a direct Gate caller
  cannot pair an Epoch Effect from another Run with that Run's record
  (Epoch IDs always carry their Run), and the Executor requires the Gate
  Run to equal the Admission
  Run. The Executor then appends the Outcome and reports it back to
  Admission; host exceptions record UNKNOWN, never FAILED.
- Executor halt / reconciliation (P0-1): Gate NotCommitted / CommitUnknown /
  BindingMismatch, an Outcome append that is not COMMITTED, and a Host
  exception (Outcome UNKNOWN) all halt the batch -- no later Effect is
  dispatched and no Host observation is re-admitted past the uncertain
  boundary (`RuntimeExecutionResult.halted`, held observation surfaced as
  `pendingObservation`, never silently dropped). Except for proven
  NotCommitted (DispatchStarted proven absent, Host provably not called;
  explicit retry of the same Effect is safe), the Effect is retained in the
  Executor's unresolved reconciliation state and re-execution through that
  Executor is refused as `BlockedUnresolved` with no Host call and no
  append: no re-dispatch, expiry, or FAULTED recovery. If the Host already
  executed and only the Outcome append was proven NOT_COMMITTED,
  `retryOutcomeAppend` retries that append alone (then the held observation
  may be admitted); an UNKNOWN Outcome append is never blindly re-appended.
  Executing an
  Effect description by hand outside this composition is unsupported and
  makes no durability claim. Admission-transition durability, bounded
  ingress/Outcome reservation, Artifact descriptor storage, and Provider
  durability remain separately gated / unimplemented.
- Executor/Gate concurrency, order, and Error contract (audit 2026-12-20):
  `admitAndExecute` / `executeAdmitted` / `retryOutcomeAppend` are
  serialized on one fair Executor lock (`admitAndExecute` holds it across
  Admission + Dispatch + Outcome append + Admission report + Observation
  re-admission), and every Gate operation is serialized on the Gate lock,
  so the same AdmissionResult can never execute twice and Admission /
  Dispatch / Outcome / Observation / retry steps never interleave across
  threads. Each DispatchTarget (and each Outcome target at the Gate) is
  claimed before its irreversible append/Host boundary; only proven
  NOT_COMMITTED releases a claim. DispatchStarted records append strictly
  in EffectSequence order (next expected sequence initialised from Replay,
  advanced only on proven COMMITTED Started): an out-of-order Effect is
  refused as `BlockedOutOfOrder` with no Host call and no append, for the
  caller to retry after the earlier Effect. A JVM Error (or any Throwable)
  escaping the Started append, Host, Outcome append, Admission report, or
  `retryOutcomeAppend` propagates unchanged, but the claim plus an
  unresolved entry (`EXECUTION_ERROR_UNKNOWN`, or
  `OUTCOME_APPEND_UNKNOWN` at the Outcome-append step) are retained first,
  so the Effect is never re-dispatched and the Outcome never blindly
  re-appended through that Executor/Gate afterwards; a Gate-boundary Error
  or CommitUnknown also makes Started order ambiguous, refusing later
  sequences until restart Replay / Resolution reconciles it.
  `retryOutcomeAppend` releases its hold only after the Admission report
  completes and is accepted, atomically under the execution lock
  (`unresolvedDispatches` is read under the same lock), so no concurrent
  retry/execute/observer can see or act on a half-reconciled state; a
  non-accepted report keeps an unknown hold and halts instead of admitting
  the observation. Exact-match already-reported case (Rejected only): if
  an out-of-band report landed first so the Admission ledger already shows
  the exact same target/status/outcome as the committed Trace Outcome, the
  Executor's own report is Rejected (`INVALID_STATE`, the duplicate-report
  decision) but reconciled as already-reported (no hold, observation
  admitted / retry hold released), because ledger and authoritative
  history provably agree. Accepted likewise requires the exact ledger
  match. Nothing else reconciles: a different Outcome, a still
  PENDING_REPORT ledger, a Rejected report with any other reason, and
  ProtocolViolation / Absorbed / StaleEpoch / StaleRun decisions all keep
  the unknown hold and halt the batch, on both the execute and retry
  paths, even if a ledger row happens to match exactly -- those decisions
  are not proven already-reported, so they stay fail-closed.
- Target binding: `EffectDispatchReported` and `DispatchResolved` carry the
  exact `DispatchTarget` (Run/Epoch/EffectId/EffectSequence). Previous-Run
  callbacks are StaleRun, wrong-Epoch callbacks StaleEpoch, both
  state-neutral; sequence alone never identifies an Effect across Runs.
- Resolution evidence: `DispatchResolutionRecord` carries ResolutionId,
  classification (CONFIRMED_DISPATCHED / CONFIRMED_NOT_DISPATCHED /
  STILL_UNKNOWN), actor/Acceptance identity, exact target, reason,
  EvidenceRefs, and a construction-verified canonical hash. Exact
  id+hash re-delivery is idempotent, conflicting id reuse is rejected,
  STILL_UNKNOWN stays unresolved with no release, and no classification
  auto re-dispatches.
- Restart replay and sequence scope (P1-5): EffectSequence is global and
  monotonic over the whole authoritative Trace history, across Epochs and
  Runs; it never resets to 1 while history exists (a fresh state starting
  at 1 is valid only for an empty history). History is a single
  append-ordered entry list. `DispatchLedgerReplay` validates that order
  itself (never sorts): Started sequences must arrive 1,2,3,...;
  Outcome/Resolution must follow their Started entry and match its exact
  target; duplicate/gap, Run/Epoch mismatch, duplicate Outcome, second
  confirmed Resolution, conflicting ResolutionId, and Resolution without
  prior UNKNOWN all fail closed. Started records of one Run must form a
  single contiguous segment -- a Started from an earlier Run after a newer
  Run fails closed (split-brain), while Outcome/Resolution reconciliation
  entries for an earlier Run may still follow. DISPATCHED vs FAILED and
  Resolution classification are preserved. Started-without-Outcome
  restores as `UNKNOWN_UNRESOLVED` (DispatchUnknown) and is never
  auto-redispatched.
- Restart factory / recovery barrier: `RuntimeEffectExecutor.restore(trace,
  host, newRunId)` replays the history and injects the projection (ledger
  including old-Run unresolved records, watermark, global
  nextEffectSequence, Resolutions, and every recorded RiskAcceptance
  approval as consumed/reserved -- replay cannot prove an approval was not
  consumed before a crash) into a new Admission under a renewed RunId
  (reuse of any Run in the history is refused). The restored Admission
  starts CLOSED; old-Run unresolved records bar normal Close in the new
  Run and are reconciled only by exact-target Resolution (an exact
  restored-ledger target is not StaleRun) or RiskAcceptance bound to the
  complete unresolved-for-close set. Constructing an Executor over a Trace
  history whose records the Admission ledger does not already contain
  (with covering nextEffectSequence/consumed approvals) fails closed, so a
  fresh Admission cannot restart EffectSequence at 1 over existing
  history. AdmissionOrdinal resets per Run; Effect identity across Runs is
  the exact DispatchTarget (Run/Epoch/EffectId/EffectSequence), and the
  Executor ledger lookup is bound to its own Run and a still-pending
  record, so an old-Run record can never be re-dispatched.
- Not proven here: real Provider durability, crash/power-loss behaviour,
  Admission-transition durability, bounded ingress/Outcome reservation, and
  concrete capacities/timeouts. Fake/in-memory ports prove JVM contract only.

## EmergencyClose RiskAcceptance binding

`EmergencyCloseRequested` carries a typed `RiskAcceptanceRecord`
(approvalId, acceptanceId, resolutionId, actorId, targetEpoch,
closeOperationId, unresolvedEffectSequences, reason, evidenceRefs,
typed `RiskAcceptanceDeadline` (ProcessRun-bound, fixed five-minute monotonic TTL; expiry derived from monotonic issuance, never caller-extended, wall clock irrelevant), reauthenticationRef, construction-verified
canonicalHash) — not a free-form string.

- Reducer binding check: targetEpoch and closeOperationId must match the
  ingress, `unresolvedEffectSequences` must exactly equal the complete
  unresolved-for-close set (`PENDING_REPORT` + `UNKNOWN_UNRESOLVED`,
  including restored old-Run records -- an UNKNOWN-only or empty approval
  never authorises EmergencyClose over a pending report; an empty set
  cannot even be constructed), and the one-shot approvalId must be
  unconsumed (consumed ids are recorded in state); otherwise
  `RISK_ACCEPTANCE_INVALID` with state unchanged. The Admission verifier
  context binds the same complete set.
- Independent verification: `RuntimeAdmission` checks the typed deadline
  (this Run, `[issuedMonotonicMillis, expiresMonotonicMillis)`, fixed five
  minutes) before verification and re-checks
  it after the verifier returns, under the admission lock atomically with
  the state transition: a verification that straddles the expiry (clock
  at or after `expiresAtMillis` when the verifier confirms; exactly at
  expiry is already expired) is rejected `RISK_ACCEPTANCE_INVALID` with
  no Close effect and no one-shot Approval consumption. The re-check uses
  monotonic time only: wall-clock changes cannot extend or shorten
  validity, and a previous Run's deadline is never valid in a new Run. It also requires
  a `RiskAcceptanceVerifier` whose result binds approvalId,
  canonicalHash, and actorId exactly. The Trace-backed adapter
  (`DurableDispatchGate.riskAcceptanceVerifier()`) confirms the exact record
  was appended to the authoritative history (`recordRiskAcceptance` by the
  authorised human acceptance flow, before EmergencyClose) and that
  epoch/operation/unresolved-set/TTL match the context. No verifier, a
  mismatched/false result, or a throwing verifier rejects fail-closed.
  Direct Reducer use validates binding only and cannot prove recording;
  Admission is the enforcement boundary. Authentication/authority and
  reauthentication proof (DR-03/DR-02/DR-01) remain the
  verifier/provider's responsibility.
- Issuance trust boundary: `RiskAcceptanceDeadline`'s constructor is
  public and `issuedMonotonicMillis` is caller-supplied, and
  `recordRiskAcceptance` appends without checking that the deadline
  contains the current instant. The Runtime slice therefore proves the
  fixed five-minute width, Run binding, recorded existence, and
  consumption inside the window -- not that the five minutes started at
  actual Human acceptance, and not that issuance was free of
  future-dating (a future-dated deadline is merely not yet valid; see
  negative-control test
  `future_dated_deadline_is_not_yet_valid_but_constructible`). A trusted
  Approval issuer in a separate authentication/issuance boundary must
  sample the same ProcessRun monotonic clock at acceptance, bind RunId
  and instant together, never future-date, and record immediately.
  Until that issuer is implemented and verified, issuance-instant
  authenticity is an unverified integration gate; this slice does not
  over-claim it.

## OperationWaiter scope

Subscribe + recheck with polling fallback, implemented in `OperationWaiter`:
query before subscribing, subscribe via `RuntimeAdmission.subscribe`,
re-query after subscribing, wake on notification for the same OperationId
(monitor wait when no sleep is injected), re-query at the finite poll
interval if a notification is lost, and a final query at timeout. Terminal
determination is by re-query only. Unsubscribe happens on exit. Listener
exceptions are isolated in Admission and never affect state. Elapsed time
uses a monotonic ticker (`System.nanoTime` by default), never the wall
clock; no deadline is computed by addition -- elapsed is a signed ticker
difference compared with a saturated timeout, so ticker wraparound and
huge timeouts cannot overflow into an expired deadline (P2-1).

## Legacy test migration mapping (old 21 -> existing 2 + new 19)

Old `RuntimeLifecycleTest` (21 tests, deleted) maps to 19 new tests in
`RuntimeMigrationTest` plus 2 pre-existing tests. "Uncovered" lists old
sub-assertions with no direct equivalent; semantic changes are noted, not
hidden.

| # | Old test | New / existing test | Uncovered or changed sub-assertions |
|---|---|---|---|
| 1 | start_is_rejected_until_open_is_confirmed | Migration: duplicate_open_and_mismatched_open_success_are_rejected | INITIALIZING phase and generation-accepted-after-open not asserted here (covered by Admission accepted_requests_return_effects_without_executing_them). Mismatched open success: old state-neutral false -> new ProtocolViolation/FAULTED (stronger, changed). |
| 2 | only_one_generation_can_be_active_and_ids_are_not_reused | Migration: second_generation_start_is_rejected_while_generating | Same-ID reuse after completion and new-ID acceptance after completion not asserted here; ID non-reuse after close/reopen covered by Reducer operation_generation_and_epoch_ids_cannot_be_reused_after_close_and_reopen and generation_ids_cannot_be_reused_and_delivery_ids_are_minted_fresh. Immediate post-completion reuse: uncovered. |
| 3 | cancel_request_is_not_cancellation_confirmation | Migration: cancel_acceptance_keeps_cancelling_until_terminal | None material. |
| 4 | normal_completion_can_win_cancel_race | Existing Reducer: completion_observed_after_cancel_request_wins_admission_order | invalidatedConversationGenerationId == null not asserted (new model: invalidatedGenerationId only set on Cancelled ack). |
| 5 | cancelled_conversation_must_be_recreated_before_next_generation | Migration: generation_before_recreation_is_rejected | Successful recreation -> READY not asserted here (covered by Reducer cancelled_ack_requires_a_fresh_conversation_epoch); generation accepted after recreation: uncovered. Mismatched recreation: old false -> new ProtocolViolation (changed). |
| 6 | conversation_reset_failure_faults_and_requires_close_before_reopen | Migration: reset_failure_faults_until_close_then_reopen | Recreated-after-reset-failure rejection and generation rejection while FAULTED not asserted here. |
| 7 | missing_terminal_event_faults_and_blocks_new_work | Migration: missing_terminal_faults_without_fabricating_sdk_event | Open rejection while FAULTED not asserted here (covered in #6 migration test). |
| 8 | generation_failure_faults_and_stale_callbacks_do_not_mutate_state | Migration: generation_failure_faults_and_stale_callback_is_neutral | Late Completed: old rejected/false -> new Absorbed with diagnostic counter (changed); full state equality not asserted, PrimaryFault/ordinal equality asserted. |
| 9 | close_requires_matching_operation_and_success_returns_to_closed | Migration: mismatched_close_success_is_rejected | CLOSING phase after mismatched success not asserted here (covered by Reducer close_invalidates_epoch_before_close_result_arrives). |
| 10 | close_failure_blocks_reopen | Migration: close_failed_rejects_reopen_and_foreign_epoch_retry | None material; retry-against-invalidated-epoch acceptance added. |
| 11 | generation_event_gate_serializes_and_rejects_events_after_terminal | Migration: token_delta_after_terminal_is_rejected | Observer seen-list/order, hasTerminalEvent, and late Cancelled rejection not asserted; late TokenDelta: old false -> new ProtocolViolation (changed). |
| 12 | generation_event_gate_poisons_on_event_before_started | Migration: events_after_poison_are_absorbed_without_delivery | Subsequent Started/Completed delivery suppression asserted only via Absorbed + empty pendingDeliveries; hasTerminalEvent equivalent (terminalObservation == null) not asserted. Also Reducer current_epoch_event_before_started_fails_closed. |
| 13 | generation_event_gate_poisons_on_duplicate_started | Migration: duplicate_started_is_protocol_violation | Post-poison TokenDelta/Completed suppression and seen-count not asserted. |
| 14 | reentrant_observer_delivery_poisons_event_gate | Migration: reentrant_observer_delivery_is_serialized | Semantic change by design: old poison + IllegalStateException -> new queued serialization, both events delivered in order. Post-reentrancy rejection assertions intentionally dropped. |
| 15 | generation_id_mismatch_poisons_event_gate | Migration: generation_id_mismatch_three_way_classification | Semantic change: old IllegalArgumentException + poison for any mismatch -> new three-way StaleEpoch / ProtocolViolation / Absorbed classification. |
| 16 | observer_failure_poisons_event_gate_without_retrying_delivery | Migration: non_terminal_observer_failure_faults_without_redelivery | Observer exception propagation to caller: old throws -> new onDeliveryFailed callback, no throw. Post-failure Started/TokenDelta/Completed suppression not asserted. |
| 17 | terminal_observer_failure_does_not_allow_terminal_redelivery | Existing Reducer: observer_failure_preserves_terminal_observation_and_faults_without_redelivery | hasTerminalEvent equivalent asserted as terminalObservation retained; duplicate Completed redelivery attempt not asserted. |
| 18 | operation_ids_cannot_be_reused_across_open_and_close | Migration: operation_id_cross_reuse_is_rejected | Reuse of open ID for a later open after close, and fresh-ID open acceptance, not asserted here (covered by Reducer operation_generation_and_epoch_ids_cannot_be_reused_after_close_and_reopen). |
| 19 | concurrent_generation_starts_allow_exactly_one_winner | Migration: concurrent_generation_starts_allow_one_winner | Workers 12 with start latch -> 8 threads without latch; GENERATING phase assertion dropped. |
| 20 | runtime_options_reject_automatic_tool_execution | Migration: runtime_options_reject_automatic_tool_execution | None. |
| 21 | fake_port_does_not_report_cancelled_until_terminal_observation | Migration: cancel_does_not_notify_cancelled_until_terminal | FakeRuntimePort open/close observer callbacks and recreateConversation -> READY not asserted (old RuntimePort removed); event-list equality replaced by notification/delivery assertions. |

Additional new-contract tests beyond the 21: Migration
options_and_request_travel_ingress_to_effect_without_state_copy,
dispatch_unknown_blocks_normal_close_until_resolution,
stale_run_callback_is_rejected_state_neutral,
waiter_requeries_and_pending_timeout_does_not_fail_operation,
dispatch_started_must_commit_before_effect_execution; plus
RuntimeDesignAlignmentTest (RiskAcceptance verification/binding, replay
reconstruction and fail-closed history, gate CommitUnknown, dispatcher
lock-outside callbacks, waiter subscribe/recheck/unsubscribe) and
RuntimeBlockerFixTest (B1-B7: stale Run/Epoch callbacks, Resolution
classification/idempotency, RiskAcceptance TTL/Trace-verify/one-shot, Gate
identity mismatch, Replay append-order/target validation and outcome
preservation, Executor Admission->Gate path and append-result matrix,
explicit Delivery discard + Error propagation) and RuntimeP0P1FixTest
(P0/P1 follow-up: Executor halt on Gate/Outcome uncertainty with Host-call,
Outcome-append and Observation re-admission assertions, PENDING_REPORT
Close barrier and complete-set EmergencyClose binding, mandatory Gate
expected RunId, restart factory/global sequence/old-Run unresolved
recovery) and RuntimeExecutorConcurrencyTest (concurrency/Error audit:
same AdmissionResult from two threads, concurrent admitAndExecute Started
order, out-of-order refusal incl. after NotCommitted, retryOutcomeAppend
racing itself/normal execution and its hold-release atomicity window,
Host re-entry, direct Gate duplicate/Error claim, and JVM Error from Host,
Started append before/after record, Outcome append, retry append, and
observation listener -- each asserting Host at most once, no duplicate
Started/Outcome, Started in EffectSequence order, and restart Replay
success). Composition coverage is RuntimeEffectExecutor +
RuntimeAdmission + FakeTracePort throughout those files.

## Not included / separately gated

- Android application/module, LiteRT-LM SDK dependency or concrete SDK calls.
- Model download, storage, license/distribution checks.
- Device tests, performance/RAM/thermal/battery measurements, deployment.
- Real Trace/EventStore Provider durability and Admission-transition
  durability (see boundary above).
