# UNIT-PROD-01 DP / Test / Unit Crosswalk

Status: evidence map for the current product branch snapshot; not a claim that every DP is accepted or that Unit-01 is complete.

## Current evidence snapshot — 2026-12-20

This is the only current snapshot in this document. Every older HEAD, CI run, test count, and Mutation result below is historical evidence for the snapshot named next to it; none of it is evidence for the current HEAD unless this section says so.

- Product branch: `unit-prod-01-domain-contract`
- Product-code HEAD evidenced here: `e25d1b4e7a074ac0b8f528a14c4582ed0e043a34` (PR #1 Major fix: same-Service reentrant Command during `Store.commit` is rejected with the typed `ReentrantExecutionRejected` result before Store commit). This documentation-only commit advances the branch HEAD beyond that SHA without changing product code; the documentation commit's own CI result is recorded in the PR body, not asserted here.
- Exact-HEAD PR CI for `e25d1b4e7a074ac0b8f528a14c4582ed0e043a34`: Run ID `50575205615` completed/success. Test count was not recounted from CI logs and is not asserted here.
- Independent review of the previous HEAD `54ae02645b193f5dd79c5785f3675c65b6ac9123` found no Blocker, one Major (the reentrancy issue fixed at `e25d1b4`), and this Minor (mixed current/historical evidence). Independent re-review of the new HEAD, user Acceptance, Ready, and merge remain pending; GitHub formal review submissions were 0 at the last check.
- Mutation 98.9% (MutKt Run #16) targeted product HEAD `eb34069c3956bebad802e289d428d07c98d35d4d`, not the current HEAD, and product-code blob identity with the current HEAD was not verified. It must not be cited as current-HEAD Mutation evidence.
- M1 author/co-author exclusion, M2 human always-view + Trace recording, and M3 RuleSet/Reducer provenance Replay are user decisions that remain code-unimplemented. Service restore/adopt and reconciliation recovery remain deferred to UNIT-02.

## Historical evidence snapshots (superseded; retained for traceability)

- Historical product branch HEAD: `79d7ae68b4e9bee08eefc21a2855d07e9b43aab3` (A-6 Store.commit exception handling).
- Historical PR CI: Run #149 (ID `50478906078`) completed/success for HEAD `79d7ae68b4e9bee08eefc21a2855d07e9b43aab3`; 85 PASS / 0 FAIL.
- F-1 regression tests cover: pre-completed Round rejection + later Round success, ADDITIONAL Round reuse rejection, and Replay rejection of invalid persisted history.
- Historical PR CI Run #125: `49567518671` completed/success for HEAD `8c849d0b99f3d8517792c51c3974fd15e085c9e8`; `gradle --no-daemon clean test` BUILD SUCCESSFUL, 58/58 PASS, 0 failed, 0 skipped. Run: https://github.com/takahirodayo/Pokke/actions/runs/49567518671.
- Isolated MutKt Run #8: `49567594697` completed/success against the same product HEAD via experiment branch `e136584ec1837a90596b86fc7e33cd13edddf3a3`; 208 mutants, 205 killed, 3 survived, score 98.6%, TIMEOUT/NO_COVERAGE/ERROR 0. Clean-test 58/58 PASS. Full report Artifact `16895081114`; JUnit Artifact `16895555078`.
- Three survivors: IntegrityFaultCleared dispatch is unreachable after actor validation; `completedSequence == priorDecisionSequence` is impossible because distinct accepted events have unique contiguous sequences; Replay sequence <= 0 is unreachable through RecordedEvent construction, which enforces sequence > 0. MutKt's probed-class baseline detects its own `$mutktProbes` field in a reflection test and falls back to whole-suite mutation execution; score is whole-suite evidence, not line coverage.
- Earlier Run #6 (97.2%, six survivors) is superseded by Run #8 after removing redundant additional-round state.

## DP mapping

| DP | Contract / intended evidence | Current test methods | Unit | Assessment |
| --- | --- | --- | --- | --- |
| DP-01 | Work completion is not Acceptance | `dp01_work_completed_is_not_acceptance` | Unit-01 | Direct test present |
| DP-02 | Deliverable versions are immutable; v1 and v2 remain distinct | `deliverable_version_is_immutable`, `dp02_distinct_deliverable_versions_coexist_immutably` | Unit-01 | Direct coverage for immutable v1/v2 coexistence |
| DP-03 | Acceptance does not inherit to a later Version | `dp03_acceptance_is_not_inherited_by_next_deliverable_version` | Unit-01 | Direct test present |
| DP-04 | Missing required reviewers are not treated as submitted; incomplete Round cannot be accepted | `dp14_incomplete_round_cannot_accept`, `dp05_incomplete_closed_round_never_discloses_other_opinions`, `dp04_complete_round_requires_every_required_reviewer` | Unit-01 | Direct coverage: missing reviewer blocks COMPLETE; command rejection leaves Core healthy; completion succeeds after all opinions |
| DP-05 | Initial opinions remain private until all required opinions and COMPLETE closure; unauthorized resource existence is hidden | `dp05_private_until_all_submit`, `dp05_visible_after_complete_closure`, `dp05_incomplete_closed_round_never_discloses_other_opinions`, `dp05_unverified_principal_cannot_select_another_member_view`, `dp05_access_policy_hides_unshared_resource_existence`, `dp05_non_reviewer_cannot_observe_round_existence_before_complete_even_if_policy_allows`, `authenticated_actor_cannot_submit_opinion_for_another_member`, `round_target_metadata_is_hidden_when_deliverable_read_is_denied` | Unit-01 | Direct coverage for Round and Deliverable target metadata privacy |
| DP-06 | StopRequested alone does not change WorkState | `dp06_stop_requested_does_not_change_work_state` | Unit-01 | Direct test present |
| DP-07 | Stop confirmation and state observations remain separate; missing/contradictory evidence is not inferred | `dp07_stop_confirmation_and_interruption_observation_are_order_independent`, `dp07_missing_stop_confirmation_or_state_observation_stays_incomplete`, `dp07_work_completion_does_not_imply_stop_confirmation` | Unit-01 | Direct tests present |
| DP-08 | Same trusted event history deterministically rebuilds the same projection | `dp08_same_event_sequence_rebuilds_identical_projection`, `dp08_replay_rebuilds_projection_without_command_ingress`, `dp08_replay_accepts_system_source_for_system_observation` | Unit-01 | Healthy history, SYSTEM observation provenance, and structured restricted-result coverage |
| DP-09 | Persisted history sequence/order, duplicate EventId, and terminal-transition corruption is detected | `command_second_terminal_event_rejects_without_restricting`, `command_reverse_sequence_rejects_without_restricting`, `command_sequence_rejection_is_atomic_and_does_not_restrict`, `command_duplicate_event_is_idempotent_only_for_identical_retry`, `replay_rejects_sequence_gap_and_wrong_source_role`, `replay_returns_metadata_only_diagnostic_for_unknown_schema_duplicate_and_invalid_transition`, `integrity_fault_cleared_remains_unavailable_and_does_not_consume_sequence` (including double-terminal history and accepted event count) | Unit-01 | Command rejection remains healthy/state-neutral; persisted-history corruption returns structured diagnostics |
| DP-10 | Invalid payload, unknown schema, and undefined domain transitions fail closed | `dp10_invalid_evidence_payload_is_rejected_at_construction`, `dp10_undefined_round_transition_is_rejected`, `command_unknown_schema_rejects_without_restricting_or_consuming_sequence`, `round_opened_v1_is_discussion_only_for_append_and_replay` | Unit-01 | Command schema rejection is state-neutral; legacy persisted invalid schema transition returns a structured Replay diagnostic |
| DP-11 | Legacy ApprovalGranted v0 without ActionId remains HistoricalOnly; no guessed binding | No Unit-01 test | Unit-02 | Correctly out of Unit-01 scope |
| DP-12 | Context access applies the same member authorization policy | `dp12_context_access_uses_same_member_policy` | Unit-01 | Direct test present |
| DP-13 | Acceptance recheck / withdrawal history is append-only; effective decision is derived without overwriting history | `dp13_withdrawal_is_an_append_only_replacement`, `dp13_recheck_replaces_effective_decision_and_additional_does_not`, `acceptance_withdrawn_can_be_replaced_only_in_a_new_review_round`, `acceptance_kind_matrix_enforces_prior_decision_and_additional_semantics`, `acceptance_initial_cannot_be_recorded_twice_in_same_review_round`, `recheck_requires_a_review_round_completed_after_the_prior_decision`, `recheck_cannot_reuse_a_round_that_already_has_an_additional_record`, `replay_rejects_recheck_using_a_round_completed_before_the_prior_decision` (non-null reasonRef projection assertion) | Unit-01 | Covers withdrawal, distinct-round replacement, strict Event-sequence completion ordering, ADDITIONAL Round reuse rejection, Replay enforcement, same-round duplicate rejection, and ADDITIONAL non-replacement |
| DP-14 | Incomplete Round cannot produce normal Acceptance | `dp14_incomplete_round_cannot_accept` | Unit-01 | Direct test present |
| DP-15 | Acceptance contentHash matches the exact immutable Version | `dp15_acceptance_bound_to_content_hash`, `acceptance_must_match_round_bound_target`, `deliverable_review_round_requires_existing_exact_target`, `independent_review_ai_self_review_only_cannot_complete`, `independent_review_human_submitter_with_ai_reviewer_can_complete`, `independent_review_ai_submitter_with_other_ai_reviewer_can_complete`, `independent_review_human_only_reviewer_cannot_complete`, `independent_review_incomplete_is_recorded_and_cannot_accept`, `independent_review_replay_rejects_self_review_complete` | Unit-01 | Target/hash checks and internal submitter provenance covered; DELIVERABLE_REVIEW COMPLETE requires an Opinion from an AI member different from the submitter (user decision 2026-12-19); self-review and Human-only review do not count; INCOMPLETE history is retained and cannot accept; append and Replay apply the same rule |
| DP-16 | IntegrityFault stops normal reads/writes and exposes only limited authenticated diagnostic metadata | `restricted_diagnostic_is_unavailable_while_healthy`, `restricted_diagnostic_requires_authenticated_system_principal`, `integrity_fault_exposes_only_restricted_metadata`, `member_principals_cannot_raise_system_integrity_fault`, `system_principal_cannot_append_member_command_events` | Unit-01 | Metadata-only diagnostics and Command/Replay fault separation covered. No auto-clear is intentional under the current Fix |
| DP-17 | Unknown schema / downgrade / migration does not write or auto-repair older storage | No Unit-01 test | Unit-02 | Correctly out of Unit-01 scope; storage migration/downgrade gate remains open |

## Cross-cutting tests not assigned to one DP

| Test method | Purpose | Unit |
| --- | --- | --- |
| `acceptance_is_human_only` | Acceptance actor is a human member | Unit-01 |
| `inv6_trace_event_contract_has_no_body_fields` | Trace event payloads do not contain body/raw content fields | Unit-01 |
| `system_principal_cannot_append_member_command_events` | SYSTEM cannot append member commands | Unit-01 |
| `member_principals_cannot_raise_system_integrity_fault` | HUMAN/AI cannot forge integrity faults | Unit-01 |
| `deliverable_review_round_requires_existing_exact_target` | Round target must already exist | Unit-01 |
| `acceptance_must_match_round_bound_target` | Acceptance target must match its Round | Unit-01 |
| `round_opened_v1_is_discussion_only_for_append_and_replay`, `replay_accepts_round_opened_v2_and_rejects_other_event_v2` | Legacy schema v1 / v2 compatibility | Unit-01 |
| `command_second_terminal_event_rejects_without_restricting` | Double-terminal Command rejection is state-neutral | Unit-01 |
| `command_duplicate_event_is_idempotent_only_for_identical_retry` | Idempotent resend and conflicting EventId rejection | Unit-01 |
| `round_target_metadata_is_hidden_when_deliverable_read_is_denied` | Round target IDs are hidden when Deliverable read is denied | Unit-01 |
| `ai_can_open_and_close_discussion_but_not_deliverable_review_rounds` | AI/Human Round operation authorization | Unit-01 |
| `independent_review_ai_self_review_only_cannot_complete` | AI submitter self-review alone cannot COMPLETE; provenance stays internal | Unit-01 |
| `independent_review_human_submitter_with_ai_reviewer_can_complete` | Human submitter + independent AI reviewer can COMPLETE | Unit-01 |
| `independent_review_ai_submitter_with_other_ai_reviewer_can_complete` | AI submitter + different AI reviewer can COMPLETE; self-review does not count toward the requirement | Unit-01 |
| `independent_review_human_only_reviewer_cannot_complete` | Human-only review cannot COMPLETE | Unit-01 |
| `independent_review_incomplete_is_recorded_and_cannot_accept` | INCOMPLETE history is retained and cannot proceed to Acceptance | Unit-01 |
| `independent_review_replay_rejects_self_review_complete` | Replay rejects self-review COMPLETE with the same rule as append | Unit-01 |
| `acceptance_withdrawn_can_be_replaced_only_in_a_new_review_round` | WITHDRAWN to later ACCEPTED requires a distinct review Round | Unit-01 |
| `acceptance_kind_matrix_enforces_prior_decision_and_additional_semantics` | INITIAL / RECHECK / ADDITIONAL preconditions and append-only behavior | Unit-01 |
| `authenticated_actor_cannot_submit_opinion_for_another_member` | Authenticated actor/reviewer identity binding | Unit-01 |
| `dp02_distinct_deliverable_versions_coexist_immutably` | Distinct immutable v1/v2 versions coexist under one Deliverable | Unit-01 |
| `dp04_complete_round_requires_every_required_reviewer` | COMPLETE closure requires every declared reviewer | Unit-01 |
| `acceptance_initial_cannot_be_recorded_twice_in_same_review_round` | At most one decision-bearing record per review Round | Unit-01 |
| `recorded_event_constructor_rejects_non_positive_sequence` | RecordedEvent constructor rejects non-positive sequence before Replay | Unit-01 |
| `replay_accepts_round_opened_v2_and_rejects_other_event_v2` | Schema v2 is accepted only for RoundOpened | Unit-01 |
| `jvm_value_class_getters_preserve_identifier_values` | Public JVM getters preserve inline identifier values for Java interop | Unit-01 |
| `work_state_active_is_allowed_before_terminal_and_rejected_after_terminal` | ACTIVE is allowed only before terminal state | Unit-01 |
| `integrity_fault_cleared_remains_unavailable_and_does_not_consume_sequence` | Reserved recovery event remains unavailable in Unit-01 | Unit-01 |
| `a6_candidate_from_another_service_is_rejected_before_store_commit` | Candidate ownership is bound to its creating Application Service; foreign candidate rejected before Store commit | Unit-01 |
| `a6_already_applied_candidate_from_another_service_is_rejected_before_store_commit` | Already-applied/idempotent candidate from another Service is also rejected; origin Service retains no-op retry behavior | Unit-01 |
| `a6_standalone_core_candidate_is_rejected_before_store_commit` | Standalone WorkspaceCore candidate has no Service owner token and cannot be published through Application Service | Unit-01 |

## Known gaps / follow-up

1. Mutation evidence for the F-1 snapshot is now available via isolated Run #8 (98.6%; 205/208 killed; 3 survivors classified above; full report Artifact 16895081114). This is experiment-branch evidence against the exact product HEAD, not a product-toolchain change. The three survivors are accepted as equivalent/unreachable only under the documented public API and Event sequence invariants; at the time of this historical F-1 snapshot note, independent Kuro review was pending; the subsequent PR #1 re-review is recorded below.
2. Unit-02 remains responsible for persistent Replay integration, migration/upcast, durable Receipt/CAS, SYSTEM identity semantics and operational recovery.

## Evidence limitations

- This document maps source test names to DP requirements; source-level test count is not a claim that tests passed.
- F-1 test source at HEAD `8c849d0` contains 58 JUnit tests. Product PR Run #125 logs confirm 58 PASS, 0 FAILED, 0 SKIPPED. Isolated MutKt Run #8 clean-test JUnit artifact `16895555078` also confirms 58 tests. Mutation artifact `16895081114` contains HTML/JSON/SARIF/TXT; full report was inspected to classify all three survivors. The instrumented-class baseline failure caused whole-suite fallback; `NO_COVERAGE=0` is not a claim of complete line coverage.
- Unit-02 DP-11/DP-17 and Unit-04 Fake Adapter controls are intentionally not claimed as Unit-01 coverage.
- PR #1 branch HEAD `769e0bb1a2ba1d06fe2549bb0a403efede5efcc7` completed PR CI Run #135 successfully. Synthetic merge checkout `ba97c585b01cb65462c60d84d7f8e5e73f680121`; `WorkspaceApplicationServiceTest` 15 PASS + `WorkspaceCoreTest` 62 PASS = 77 PASS, 0 failures. Run #135 is PR merge-ref CI, not a standalone branch-head checkout. Run #134 (77/77 at merge checkout `40874732...`) and Run #133 (77/77 at merge checkout `649d242...`) are prior successful checkpoints.
- The three A-6 candidate-ownership tests are cross-cutting Service-boundary tests and are not mapped to a DP requirement. This matrix records their source names and intent; CI evidence is recorded separately.
- Mew independently reviewed the `16c52ede` test `a6_already_applied_candidate_from_another_service_is_rejected_before_store_commit`: no issue. Review was static only; no local test execution. It explicitly checked `alreadyApplied=true`, Service B `ForeignCandidate`, Store commit 0, Active unchanged, and origin Service A `AlreadyApplied(1)` positive control. CI is separately evidenced by Run #135 above.
- Kuro's independent re-review was received on 2026-12-19. Result: conditional OK; prior Blocker resolved; one Major M1 was identified (no Service restore/adopt path from `ReplayResult.Healthy`, and no reconciliation recovery API). User selected option (b): explicitly defer restoration/reconciliation recovery to Unit-02, as recorded in the user-decision section above. Kuro did not verify CI or Mutation. Mew's targeted static review remains limited to the named A-6 test. Final evidence-gate adjudication and explicit user Ready/merge authorization remain separate. F-1 mutation evidence above applies to historical product snapshot `8c849d0`, not the current A-6 HEAD.


## User decision — M1 restoration scope (2026-12-19)

- User selected Kuro's option (b): WorkspaceApplicationService.restore/adopt and RequiresReconciliation recovery are deferred to UNIT-02. This supersedes the earlier user-decision-pending wording.
- UNIT-PROD-01 intentionally remains without a Service restore/adopt factory or reconciliation-clear API. This is an explicit scope boundary, not an implemented capability.
- UNIT-02 acceptance criteria:
  1. Restore a Service from authoritative persisted history and a healthy Replay result; the next command uses the correct next sequence.
  2. After restoration, retrying the same already-applied command is an idempotent no-op and does not duplicate Store commit/publication.
  3. After commit-unknown or readback mismatch, the Service remains fail-closed in RequiresReconciliation; it recovers only after authoritative readback plus replay/semantic reconciliation proves the exact committed state. Unknown outcomes are never blindly retried.
- README, this matrix, and the remediation/acceptance contract carry the same boundary. No restore code or PR state change is included in this documentation decision.

## 2026-12-19 latest evidence correction and Kuro re-review

- Corrected the test count after recounting the primary Run #135 and Run #136 job logs: `WorkspaceApplicationServiceTest` 15 + `WorkspaceCoreTest` 62 = 77 PASS / 0 FAIL. Earlier references to 16 + 62 = 78 were a counting error and are superseded.
- Run #136 (ID `50445618944`) completed/success for branch HEAD `07b28e789235299623585243f931d0443a68acc2`; synthetic merge checkout `75037f126a5ad36428d96e502b41a3cdf895cf4a2`; 77 PASS / 0 FAIL. The CI success remains valid; only the reported test total was wrong.
- Kuro independently re-reviewed PR #1 after the redesign. Scope: code review applies to both `769e0bb` and `07b28e7` because the intervening diff is documentation-only (9 lines). Result is conditional OK, not Ready approval. Previous Blocker resolved. Major M1 remains: no Service restoration path from `ReplayResult.Healthy`, and no API to recover from `RequiresReconciliation`. Options: (a) add restore/adopt factory plus tests for next sequence, idempotent retry, and reconciliation recovery; or (b) explicitly defer restoration/reconciliation recovery to Unit-02 and record it in README, DP matrix, and acceptance criteria. User decision pending.
- Kuro Minor observations: expose nextSequence; decide submitter provenance/self-review and minimum required-reviewer policy; decide whether AI may complete Work; define replay membership source; record O(N²) replay-copy scaling as an MVP limit; clarify sealed Core read-only immutability/threading comment. User decisions remain open for reviewer minimum/self-review, AI Work completion, and human oversight visibility.
- Kuro did not execute code/tests or verify CI/Mutation. Do not attribute CI or Mutation verification to Kuro.
- Experiment PR #3 Run #9 (ID `50445795002`) completed/success on experiment HEAD `e7e94ad5a66c485241c4c99db9c388b6f8c52e73`, based on product branch HEAD `07b28e789235299623585243f931d0443a68acc2`. Clean test succeeded: 77 PASS / 0 FAIL.
- MutKt report: 278 mutants; 101 KILLED, 25 SURVIVED, 0 TIMEOUT, 14 NO_COVERAGE, 138 ERROR; tool-reported score 72.1%. The Replay metadata reflection test failed on the instrumentation-added `$mutktProbes` field, causing its test class to be excluded from mutant execution. Because of the 138 ERROR and 14 NO_COVERAGE results, 72.1% is not accepted as a valid Unit-01 mutation score. Mutation evidence remains incomplete. Product source/toolchain unchanged; experiment tooling is isolated in PR #3.
- PR #1 remains Open / Draft / unmerged. No Ready, merge, Unit completion, or design Fix was performed.


## PR CI Run #137 — 2026-12-19
- Run #137 (ID `50446856530`) completed/success for PR #1 branch HEAD `997a6b9bbd0327394cbc6578997626c59f58e2af`.
- Synthetic PR merge checkout is not needed for product-source identity; the run checked the PR merge ref. The job log confirms `gradle --no-daemon clean test` BUILD SUCCESSFUL, WorkspaceApplicationServiceTest 15 PASS + WorkspaceCoreTest 62 PASS = 77 PASS / 0 FAIL.
- This verifies the corrected documentation snapshot and unchanged product code. PR #1 remains Open / Draft / unmerged.

## Independent-review requirement — user decision 2026-12-19

- DELIVERABLE_REVIEW Round COMPLETE requires at least one Opinion from an AI member different from the Deliverable Version submitter. The submitter's own review does not count; Human-only review cannot COMPLETE; without an independent AI reviewer, COMPLETE is rejected.
- INCOMPLETE closure remains recordable (including when every required reviewer submitted but no independent AI review exists) and cannot proceed to Acceptance.
- DISCUSSION Rounds are unaffected. Acceptance remains Human-only. Append and Replay apply the identical rule through the same Reducer. No Event schema change.
- Existing fixtures that completed DELIVERABLE_REVIEW with a Human-only reviewer were updated to an independent AI reviewer; the former `deliverable_submitter_provenance_is_internal_and_does_not_block_self_review` test was replaced by the six `independent_review_*` tests above. WorkspaceCoreTest now has 67 tests (62 - 1 + 6).

## A-6 Store.commit exception handling — 2026-12-19

- HEAD `79d7ae68b4e9bee08eefc21a2855d07e9b43aab3`; PR CI Run #149 (ID `50478906078`) completed/success; 85 PASS / 0 FAIL.
- New tests: `a6_commit_exception_after_recording_is_unknown_and_blocks_same_and_other_commands`, `a6_commit_error_propagates_without_unknown_conversion`, `a6_exception_outside_commit_is_not_converted_to_unknown`.
- Only a normal Exception from `store.commit(candidate.record)` is converted to CommitUnknown / RequiresReconciliation with Active unchanged; JVM Error and exceptions outside commit propagate unconverted; explicit Failed remains retryable.

## A-6 Mutation evidence (MutKt Run #16) — 2026-12-19

- Isolated MutKt Run #16 (ID `50487236871`) against product HEAD `eb34069c3956bebad802e289d428d07c98d35d4d` via experiment merge commit `b8fb584f`; the A-6 Store.commit exception handling source is included in the mutation target.
- MutKt: 284 mutants, score 98.9%; `WorkspaceApplicationService` 24/24 mutants KILLED.
- Full report Artifact `17309631744`; clean-test Artifact `17309144625`.
- Experiment clean test: 86 PASS / 0 FAIL. This is experiment-branch evidence and is distinct from the historical product PR CI evidence (Run #149, 85 PASS / 0 FAIL, for HEAD `79d7ae68b4e9bee08eefc21a2855d07e9b43aab3`); the two counts must not be conflated.

## Reentrancy Major fix — 2026-12-20

- Product-code HEAD `e25d1b4e7a074ac0b8f528a14c4582ed0e043a34`; exact-HEAD PR CI Run ID `50575205615` completed/success (test count not asserted).
- Same-Service, same-RecordingStore reentrancy tests cover all four outer/inner combinations: `reentrant_sequence_outer_sequence_inner_is_rejected_before_store_commit`, `reentrant_sequence_outer_candidate_inner_is_rejected_before_store_commit`, `reentrant_candidate_outer_sequence_inner_is_rejected_before_store_commit`, and `reentrant_candidate_outer_candidate_inner_is_rejected_before_store_commit`. Each asserts the inner typed rejection, no additional Store commit, outer publication, and Store/Active consistency, with a positive control.
- Guard-release and boundary tests: `reentrant_attempt_then_commit_exception_releases_guard_into_reconciliation`, `reentrant_attempt_then_commit_unknown_releases_guard_into_reconciliation`, `reentrant_attempt_then_commit_failed_releases_guard_for_retry`, `domain_violation_releases_guard_for_next_command`, `concurrent_command_from_another_thread_is_serialized_not_rejected`, and `execute_on_another_service_during_commit_is_not_rejected`. Existing read-reentrancy coverage is retained.
- CommitUnknown, RequiresReconciliation, JVM Error, and readback-verification contracts were not changed by this fix. Independent re-review of this HEAD remains pending.

## JVM Error Major fix — 2026-12-20

- Independent review of HEAD `8d2d6e76d7ba973fc0b75db0d15a00e68f97a499` (2026-12-20 14:33 JST; reviewer name / original-text location not yet traceable) found one Major: if `Store.commit` records and then throws a JVM Error, no reconciliation hold was set, so the same Service could accept further Commands while Active stayed at the old generation.
- Fix: `executeLocked` sets the existing `reconciliationReason` hold ("store commit outcome is unconfirmed") immediately before `store.commit`, after origin / existing-hold / generation / already-applied checks. JVM Error is not caught or converted; it propagates as-is with Active unchanged and the hold retained, so later same/other Commands are rejected with `RequiresReconciliation` and no further Store commit occurs. No automatic retry; restore / reconciliation release remains deferred to UNIT-02.
- Hold release: only on `Failed` (contract: definitely not committed, retryable — hold released, retry preserved) and after Active replacement on Committed + readback + Semantic Match success (release after replacement, never before). Unknown, missing readback, and Semantic mismatch keep the hold with a specific reason.
- Tests: new `a6_commit_error_after_recording_propagates_and_requires_reconciliation` (same Error instance propagates, Active unchanged, `requiresReconciliation` true, same/other Commands rejected, no additional commit, one record retained); `a6_commit_error_propagates_without_unknown_conversion` renamed to `a6_commit_error_before_recording_also_requires_reconciliation` with hold-retained expectation (the Service cannot distinguish before/after recording), keeping the other-Service positive control. Failed-retry and success tests now assert the hold is released.
- Evidence note: this changes product code, so CI must rerun on the new HEAD; Mutation Run #17 (99.0%) targeted HEAD `8d2d6e76` and must not be cited as evidence for the fixed HEAD. Independent re-review of the fix diff, Mutation re-run decision, PR-body snapshot update, and user Acceptance remain pending. PR #1 stays Draft / Open / unmerged.
