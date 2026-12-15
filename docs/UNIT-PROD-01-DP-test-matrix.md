# UNIT-PROD-01 DP / Test / Unit Crosswalk

Status: evidence map for the current product branch snapshot; not a claim that every DP is accepted or that Unit-01 is complete.

- Product branch: `unit-prod-01-domain-contract`
- Reviewed HEAD: `a98ef092e303bc417ba46a556fc082d391c1b20f`
- Test source: `core/src/test/kotlin/jp/pokke/core/WorkspaceCoreTest.kt`
- Current source contains 39 JUnit `@Test` methods.
- CI Run #80 reported 39/39 PASS on PR merge ref `31d7344e02282d5a26908a24ed20531530f24e67`; this is integration CI, not branch push CI. JUnit XML artifact and skipped-count evidence were not independently verified here.

## DP mapping

| DP | Contract / intended evidence | Current test methods | Unit | Assessment |
| --- | --- | --- | --- | --- |
| DP-01 | Work completion is not Acceptance | `dp01_work_completed_is_not_acceptance` | Unit-01 | Direct test present |
| DP-02 | Deliverable versions are immutable; v1 and v2 remain distinct | `deliverable_version_is_immutable` | Unit-01 | Partial: immutability covered; explicit v1/v2 coexistence assertion should be added |
| DP-03 | Acceptance does not inherit to a later Version | `dp03_acceptance_is_not_inherited_by_next_deliverable_version` | Unit-01 | Direct test present |
| DP-04 | Missing required reviewers are not treated as submitted; incomplete Round cannot be accepted | `dp14_incomplete_round_cannot_accept`, `dp05_incomplete_closed_round_never_discloses_other_opinions` | Unit-01 | Partial: add direct closure/reviewer-ledger assertion for the exact DP-04 oracle |
| DP-05 | Initial opinions remain private until all required opinions and COMPLETE closure; unauthorized resource existence is hidden | `dp05_private_until_all_submit`, `dp05_visible_after_complete_closure`, `dp05_incomplete_closed_round_never_discloses_other_opinions`, `dp05_unverified_principal_cannot_select_another_member_view`, `dp05_access_policy_hides_unshared_resource_existence`, `dp05_non_reviewer_cannot_observe_round_existence_before_complete_even_if_policy_allows`, `authenticated_actor_cannot_submit_opinion_for_another_member` | Unit-01 | Partial: RoundView deliverable target metadata currently bypasses Deliverable read policy; see Kuro review |
| DP-06 | StopRequested alone does not change WorkState | `dp06_stop_requested_does_not_change_work_state` | Unit-01 | Direct test present |
| DP-07 | Stop confirmation and state observations remain separate; missing/contradictory evidence is not inferred | `dp07_stop_confirmation_and_interruption_observation_are_order_independent`, `dp07_missing_stop_confirmation_or_state_observation_stays_incomplete`, `dp07_work_completion_does_not_imply_stop_confirmation` | Unit-01 | Direct tests present |
| DP-08 | Same trusted event history deterministically rebuilds the same projection | `dp08_same_event_sequence_rebuilds_identical_projection`, `dp08_replay_rebuilds_projection_without_command_ingress` | Unit-01 | Direct tests present; add structured failure-result coverage |
| DP-09 | Persisted history sequence/order, duplicate EventId, and terminal-transition corruption is detected | `dp09_second_terminal_work_event_fails_closed`, `dp09_reverse_sequence_fails_closed`, `command_sequence_rejection_is_atomic_and_does_not_restrict`, `duplicate_event_id_fails_closed`, `replay_rejects_sequence_gap_and_wrong_source_role` | Unit-01 | BLOCKER: current command append shares the integrity-fault path with Replay; command rejection must not poison live Core. Separate Command rejection tests from corrupted-history Replay tests |
| DP-10 | Invalid payload, unknown schema, and undefined domain transitions fail closed | `dp10_invalid_evidence_payload_is_rejected_at_construction`, `dp10_undefined_round_transition_is_rejected`, `unknown_schema_fails_closed`, `round_opened_v1_is_discussion_only_for_append_and_replay` | Unit-01 | Partial: schema/payload/transition cases covered; Replay should return structured restricted diagnostics rather than throw away diagnostic context |
| DP-11 | Legacy ApprovalGranted v0 without ActionId remains HistoricalOnly; no guessed binding | No Unit-01 test | Unit-02 | Correctly out of Unit-01 scope |
| DP-12 | Context access applies the same member authorization policy | `dp12_context_access_uses_same_member_policy` | Unit-01 | Direct test present |
| DP-13 | Acceptance recheck / withdrawal history is append-only; effective decision is derived without overwriting history | `dp13_withdrawal_is_an_append_only_replacement`, `dp13_recheck_replaces_effective_decision_and_additional_does_not` | Unit-01 | Partial: repeated recheck and WITHDRAWN-to-later-decision semantics need an explicit transition matrix / user decision |
| DP-14 | Incomplete Round cannot produce normal Acceptance | `dp14_incomplete_round_cannot_accept` | Unit-01 | Direct test present |
| DP-15 | Acceptance contentHash matches the exact immutable Version | `dp15_acceptance_bound_to_content_hash`, `acceptance_must_match_round_bound_target`, `deliverable_review_round_requires_existing_exact_target` | Unit-01 | Direct target/hash tests present; record submitter provenance in Core projection if self-review policy is to be evaluated |
| DP-16 | IntegrityFault stops normal reads/writes and exposes only limited authenticated diagnostic metadata | `restricted_diagnostic_is_unavailable_while_healthy`, `restricted_diagnostic_requires_authenticated_system_principal`, `integrity_fault_exposes_only_restricted_metadata`, `member_principals_cannot_raise_system_integrity_fault`, `system_principal_cannot_append_member_command_events` | Unit-01 | Partial: diagnostic field allowlist is tested; Command rejection vs persisted-history fault distinction remains blocked. No auto-clear is intentional under the current Fix |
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
| `round_opened_v1_is_discussion_only_for_append_and_replay` | Legacy schema v1 compatibility | Unit-01 |
| `authenticated_actor_cannot_submit_opinion_for_another_member` | Authenticated actor/reviewer identity binding | Unit-01 |

## Known gaps / follow-up

1. Split DP-09 into two distinct oracles:
   - Command ingress: invalid command returns a typed rejection, leaves all Core state unchanged, consumes no sequence, and does not set IntegrityStatus.RESTRICTED.
   - Trusted-history Replay: the same invalid event in persisted history returns a restricted diagnostic result and exposes no normal projection.
2. Add an explicit DP-02 test that submits v1 and v2 and proves both immutable versions coexist.
3. Add a direct DP-04 test proving an omitted reviewer cannot be synthesized and COMPLETE closure is rejected until every required reviewer submits.
4. Add a structured ReplayResult test for corruption diagnostics; do not treat exception-only assertions as sufficient.
5. Add RoundView policy tests ensuring an unreadable Deliverable target cannot be inferred through Round target IDs or other metadata.
6. Decide and document the RoundOpened/RoundClosed actor matrix. Existing Fix makes Acceptance human-only but does not explicitly make Round control human-only; do not silently narrow AI authority.
7. Add Acceptance transition matrix cases for INITIAL / RECHECK_REPLACEMENT / ADDITIONAL × prior effective decision × next decision. Existing Fix permits append-only recheck replacement and ADDITIONAL does not replace the effective decision; exact repeated-recheck and WITHDRAWN reversal semantics need explicit decision.
8. Capture submitter provenance from the authenticated event source in the Core aggregate. Whether submitter self-review is prohibited is a separate policy decision; do not infer a ban without approval.
9. Keep IntegrityFaultCleared unavailable as an automatic domain event: the current Fix explicitly prohibits automatic repair/clear. Operational recovery procedure belongs to Unit-02 and must be documented there.
10. Mutation gate: map each safety invariant to at least one mutation/negative control, classify all surviving mutants with rationale, and preserve the full report artifact. The isolated MutKt experiment is not product-branch evidence.

## Evidence limitations

- This document maps source test names to DP requirements; it does not assert every test was executed on the product branch HEAD independently of PR merge CI.
- CI Run #80 is a successful PR integration run, 39/39 PASS. Exact JUnit XML, skipped count, and same-SHA push-run evidence remain unverified.
- Unit-02 DP-11/DP-17 and Unit-04 Fake Adapter controls are intentionally not claimed as Unit-01 coverage.
- Unit-01 remains incomplete and PR #1 must remain Draft until the Blocker and acceptance gaps are resolved.
