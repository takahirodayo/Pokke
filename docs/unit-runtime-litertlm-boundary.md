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
- DispatchUnknown stays in the Dispatch ledger until Resolution; normal Close
  is barred while unresolved, emergency Close requires a bound and
  independently verified `RiskAcceptanceRecord` (below), and Resolution never
  auto re-dispatches. Watermark is the largest EffectSequence with all Dispatch
  reports accepted up to it; it does not imply execution success or resolution.
- Structural IDs embed a Runtime Run ID generated at startup and renewed on
  restart; previous-run callbacks are rejected as StaleRun.
- Automatic Runtime tool calling is prohibited at the contract boundary.
- `DeliveryDispatcher` invokes observer/ack/failure callbacks outside its
  internal lock; reentrant and cross-thread dispatch is queued and serialized
  without deadlock. Observer failure is reported once, queued tickets are
  dropped, and the failed ticket is never redelivered.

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
  durably append Admission transitions. An Effect must be executed only
  through `DurableDispatchGate`, which requires a COMMITTED DispatchStarted
  append before calling the host; NOT_COMMITTED, UNKNOWN, and ordinary port
  exceptions prohibit execution (no blind retry; JVM Error propagates).
  Executing an Effect returned by `admit()` without the gate makes no
  durability claim. After execution the caller records the Outcome
  explicitly; the gate never fabricates one.
- Restart replay: `DispatchLedgerReplay` reconstructs ledger, watermark, and
  next EffectSequence from `loadDispatchHistory()`, failing closed on
  duplicate/gapped EffectSequence, Outcome/Resolution for an unstarted
  sequence, duplicate Outcome/Resolution, or Resolution without a prior
  UNKNOWN Outcome. Started-without-Outcome restores as
  `UNKNOWN_UNRESOLVED` (DispatchUnknown) and is never auto-redispatched.
- Not proven here: real Provider durability, crash/power-loss behaviour,
  Admission-transition durability, bounded ingress/Outcome reservation, and
  concrete capacities/timeouts. Fake/in-memory ports prove JVM contract only.

## EmergencyClose RiskAcceptance binding

`EmergencyCloseRequested` carries a typed `RiskAcceptanceRecord`
(approvalId, actorId, targetEpoch, closeOperationId,
unresolvedEffectSequences, reason, evidenceRefs) — not a free-form string.

- Reducer binding check: targetEpoch and closeOperationId must match the
  ingress, and `unresolvedEffectSequences` must exactly equal the current
  unresolved set; otherwise `RISK_ACCEPTANCE_INVALID` with state unchanged.
- Independent verification: `RuntimeAdmission` requires a
  `riskAcceptanceVerifier` (e.g. `DurableDispatchGate.verifyRiskAcceptance`,
  backed by Trace/EventStore) to confirm the exact record exists. No
  verifier, a false result, or a throwing verifier rejects fail-closed.
  Direct Reducer use validates binding only and cannot prove recording;
  Admission is the enforcement boundary. Authentication/authority
  (DR-03/DR-02/DR-01) remains the verifier/provider's responsibility.

## OperationWaiter scope

Subscribe + recheck with polling fallback, implemented in `OperationWaiter`:
query before subscribing, subscribe via `RuntimeAdmission.subscribe`,
re-query after subscribing, wake on notification for the same OperationId
(monitor wait when no sleep is injected), re-query at the finite poll
interval if a notification is lost, and a final query at timeout. Terminal
determination is by re-query only. Unsubscribe happens on exit. Listener
exceptions are isolated in Admission and never affect state.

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
lock-outside callbacks, waiter subscribe/recheck/unsubscribe).

## Not included / separately gated

- Android application/module, LiteRT-LM SDK dependency or concrete SDK calls.
- Model download, storage, license/distribution checks.
- Device tests, performance/RAM/thermal/battery measurements, deployment.
- Real Trace/EventStore Provider durability and Admission-transition
  durability (see boundary above).
