# UNIT-PROD-01 Remediation Contract — User-approved 2026-12-15

Status: **Fix approved and implementation GO granted by the user** in response to the consolidated remediation proposal. Scope is limited to UNIT-PROD-01. PR #1 must remain Draft and unmerged. No Unit-02 persistence implementation is included.

Reviewed baseline: product branch `unit-prod-01-domain-contract`, HEAD `be000dcc0f1af71b397bd21a7c2436fe4b957bc9`.

## 1. Command ingress versus trusted-history Replay

### Command contract
- `append(sequence, principal, event)` is an authenticated Command ingress, not a trusted-history validator.
- Authentication, actor authorization, schema compatibility, expected next sequence, EventId collision, and domain transition validity must be evaluated without mutating the live WorkspaceCore.
- A rejected command returns/throws a typed domain rejection and leaves **all** observable and internal state unchanged: no event ID reservation, no sequence consumption, no work/round/deliverable/acceptance mutation, and no IntegrityStatus change.
- Command rejection is never an IntegrityFault.
- The implementation must be atomic: validate/apply against a candidate state or equivalent transaction, and publish the candidate only after every validation and transition succeeds. Do not merely remove calls to `restrict()`; partial mutation from later DomainViolation is also forbidden.
- The same EventId + same sequence + structurally identical event is an idempotent retry: return success as a no-op, with no second application.
- Same EventId with a different sequence or different event payload is rejected as a normal command conflict; it must not restrict the workspace.
- The EventStore's durable Receipt/CAS and crash-safe idempotency remain Unit-02. Unit-01 only guarantees in-memory command semantics for a supplied sequence.

### Trusted-history Replay contract
- Replay validates persisted envelopes independently of Command ingress. It validates contiguous sequence, EventId uniqueness, source identity/role, event schema, and domain invariants.
- Any persisted-history corruption returns a structured `ReplayResult.Restricted` carrying a metadata-only `RestrictedDiagnostic`; it must not expose a partially rebuilt normal WorkspaceCore.
- Successful history returns `ReplayResult.Healthy(core)`.
- Diagnostic data remains limited to status, enum fault code, last accepted sequence and accepted event count. No raw payload, BodyRef, exception text, or user content.
- Unknown source role, malformed envelope, unknown schema, sequence gaps/reorder, duplicate EventId and invalid persisted domain transitions must map to stable enum fault codes. Do not encode arbitrary exception messages in diagnostics.
- `IntegrityFaultCleared` remains unavailable as an ordinary DomainEvent. No automatic clear or repair is introduced; operational recovery belongs to Unit-02.

## 2. Round operation authorization
- AI and Human members may open and close Discussion Rounds.
- Only a Human member may open or close a DELIVERABLE_REVIEW Round.
- Existing reviewer submission authorization remains: only the authenticated required reviewer may submit their own opinion.
- AI may submit Deliverable Versions; submitter provenance is captured from the authenticated event source.
- Superseded 2026-12-19 by the user-confirmed independent-review requirement in §10: a DELIVERABLE_REVIEW Round may close COMPLETE only with an Opinion from an AI member different from the submitter. Self-review and Human-only review do not count.

## 3. RoundView Deliverable metadata privacy
- A Round may remain visible under its existing Round access and reviewer/closure policy.
- `deliverableId` and `versionId` are projected only when `AccessPolicy.canReadDeliverable(memberId, deliverableId)` is true.
- Otherwise both identifiers are null. Do not leak target existence through a substitute field or error.
- The target remains bound internally for Acceptance verification.

## 4. Acceptance transition rules
Preserve append-only Acceptance history and existing meaning that ADDITIONAL does not replace the effective decision.

- Every INITIAL or RECHECK_REPLACEMENT decision requires a distinct DELIVERABLE_REVIEW Round that is COMPLETE and bound to the exact immutable Deliverable Version.
- At most one decision-bearing record (INITIAL or RECHECK_REPLACEMENT) is allowed per Round. A second decision-bearing record in the same Round is rejected.
- INITIAL is allowed only when no prior decision-bearing record exists for that Deliverable Version. INITIAL cannot be WITHDRAWN.
- RECHECK_REPLACEMENT is allowed only when a prior decision-bearing record exists, and it must use a different review Round whose `RoundClosed(COMPLETE)` Event sequence is strictly greater than the sequence of the immediately preceding decision-bearing `AcceptanceRecorded` Event. Compare persisted Event sequence values; do not use wall-clock time. A Round that has already received an ADDITIONAL record for this Deliverable Version cannot be reused for RECHECK_REPLACEMENT.
- WITHDRAWN is a valid RECHECK_REPLACEMENT decision. A later ACCEPTED/REJECTED decision is allowed only through another new, distinct COMPLETE review Round and another RECHECK_REPLACEMENT.
- ADDITIONAL requires at least one decision-bearing record for the same Deliverable Version. It is append-only, does not replace the effective decision, and may not itself be WITHDRAWN. Multiple ADDITIONAL records may be appended, subject to unique EventIds and a COMPLETE target-bound review Round.
- Effective decision remains the latest decision-bearing record; ADDITIONAL records never change it.
- The authenticated human Acceptance actor remains the record actor.
- Acceptance matrix tests must cover prior effective decision × next kind × next decision, same-Round duplicate, WITHDRAWN-to-ACCEPTED via new Round, and ADDITIONAL non-replacement.

## 5. Deliverable submitter provenance
- Capture the authenticated HUMAN/AI member ID that submitted each immutable Deliverable Version in the internal DeliverableVersion projection.
- Do not expose submitter identity to members unless an existing approved read policy explicitly permits it; current MemberView need not expose submitter identity.
- Superseded 2026-12-19 by §10 (independent-review requirement). Submitter provenance is now also used for the COMPLETE判定, while remaining internal and unexposed to members.

## 6. Concurrency
- UNIT-PROD-01 WorkspaceCore is single-thread confined. Document this assumption in README and class/API docs.
- Do not add synchronization or claim thread safety in this Unit. Concurrency coordination belongs to the owning Runtime/Store boundary in later Units.

## 7. Required regression/acceptance tests
1. Invalid command sequence gap leaves Core HEALTHY and unchanged; a valid command at the same expected next sequence succeeds.
2. Double terminal command rejection leaves Core HEALTHY and subsequent valid commands remain possible.
3. Same EventId + same sequence + identical event is a no-op; same EventId with different payload/sequence is rejected without state mutation.
4. The corresponding malformed persisted histories return ReplayResult.Restricted with stable diagnostics; healthy history returns ReplayResult.Healthy.
5. Replay source-role mismatch, unknown schema, sequence gap/reorder, duplicate EventId and invalid domain transition produce restricted diagnostics, never raw exception-only outcomes.
6. RoundView hides Deliverable IDs when Deliverable read is denied, while preserving internal target binding for Acceptance.
7. AI may open/close Discussion Round; AI is rejected from opening/closing DELIVERABLE_REVIEW; Human may do both.
8. Deliverable submitter provenance records the authenticated source identity; independent-review COMPLETE判定 follows §10.
9. Acceptance matrix as defined above, including RECHECK Round completion sequence strictly after the preceding decision-bearing AcceptanceRecorded sequence, rejection of pre-completed Rounds, rejection of a Round already used for ADDITIONAL, and identical behavior during Replay.
10. Rejected command is proven state-atomic, including no event ID or sequence consumption.
11. Existing 39 tests remain passing, adjusted only where the previous tests encoded command corruption as an integrity fault.

## 8. Boundaries and gates
- Unit-01: domain command/replay semantics, in-memory projections, authorization, acceptance rules, tests and docs.
- Unit-02: durable EventStore Receipt/CAS, persistent replay integration, migration/upcast, SYSTEM source identity semantics and operational recovery procedure.
- Unit-04: Fake Adapter forbidden-command tests.
- Mutation evidence is still a separate acceptance gate. The isolated MutKt branch must upload complete reports and classify survivors; it is not automatically product-branch evidence.
- No PR Ready, merge, or Unit completion until implementation CI, all regression tests, mutation evidence, and independent review follow-up are satisfied.

## 9. Explicit UNIT-02 deferral — Service restoration (user decision 2026-12-19)

The user selected option (b) from Kuro's M1 review. The following capabilities are outside UNIT-PROD-01 and are owned by UNIT-02:

- Construct/adopt a WorkspaceApplicationService from authoritative persisted history after ReplayResult.Healthy.
- Restore the next expected sequence and idempotency state across process restart.
- Recover a Service in RequiresReconciliation after commit-unknown or readback mismatch.

UNIT-02 acceptance criteria:

1. Restart restoration: replay authoritative persisted history, restore the Service, and prove the next command uses the exact next sequence without gaps or reuse.
2. Idempotent retry after restore: retry the same already-applied command after restart; it must resolve as an idempotent no-op with no duplicate Store commit, event append, or publication.
3. Reconciliation recovery: after commit-unknown/readback mismatch, the Service remains fail-closed. It may leave RequiresReconciliation only after authoritative Store readback and replay/semantic comparison establish the exact committed state. No blind retry, inferred commit result, or guessed state adoption is allowed.
4. Negative controls: missing/corrupt history, mismatched readback, conflicting command identity, or unresolved commit outcome must keep the Service unavailable for new writes.
5. Evidence: tests cover restart boundaries and recovery transitions; same-HEAD CI and independent review are required under UNIT-02's acceptance process.

This is an explicit scope deferral, not a claim that UNIT-01 already supports restoration. It does not add a restore API, alter UNIT-01 product code, authorize PR #1 Ready/merge, or declare UNIT-PROD-01 complete.

## 10. Independent-review requirement — user decision 2026-12-19

Within the existing UNIT-PROD-01 implementation GO scope, the confirmed reviewer policy is implemented as follows. No Event schema change; PR #1 remains Draft/Open/unmerged; no Ready/merge/Unit completion.

- A DELIVERABLE_REVIEW Round may close COMPLETE only when at least one submitted Opinion comes from an AI member different from the Deliverable Version submitter (submitter identity from internal provenance).
- The AI submitter's own review does not count as independent review. Human-only review cannot COMPLETE. Without an independent AI reviewer, COMPLETE is rejected as a normal command rejection (state unchanged) on append, and as an invalid domain transition on Replay — the same Reducer判定 applies to both.
- INCOMPLETE closure remains recordable, including when every required reviewer has submitted but no independent AI review exists; an INCOMPLETE Round cannot proceed to Acceptance.
- DISCUSSION Rounds are unaffected. Acceptance remains Human-only.
- Required tests: (1) AI self-review only cannot COMPLETE, (2) Human submitter + independent AI reviewer can COMPLETE, (3) AI submitter + different AI reviewer can COMPLETE and self-review does not count, (4) Human-only reviewer cannot COMPLETE, (5) INCOMPLETE is recorded and cannot accept, (6) Replay rejects self-review COMPLETE identically.
- WorkCompleted↔DeliverableVersion association is a separate design issue and is not changed here.
