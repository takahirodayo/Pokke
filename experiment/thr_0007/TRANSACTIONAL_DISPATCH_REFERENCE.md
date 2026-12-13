# THR-0007 transactional dispatch reference model

This directory contains two complementary Python experiment layers for Kuro's
static-review findings. Neither is the production Pokke .NET/Android/Room runtime.

## Coordinator integration in this branch

The existing THR-0007 Coordinator experiment now:
- Buffers events from nested decorated Coordinator methods and commits the root
  command's event batch with one SQLite transaction.
- Reconciles a lost COMMIT acknowledgement by checking all persisted EventIds and
  payloads. A partial or unreadable reconciliation raises CommitUnknown and halts
  the Coordinator for reconstruction.
- Runs tool dispatch without an outer in-memory rollback boundary.
- Persists ActionRequested, ApprovalGranted, ApprovalConsumed, DispatchStarted,
  ToolCallDispatched, DispatchResult / DispatchUnknown, and ToolCallOutcome.
- Binds Approval to tool, args hash, instruction hash, approver, and expiry tick.
- Commits ApprovalConsumed + DispatchStarted + ToolCallDispatched together before
  calling Executor outside the database transaction.
- Treats unclassified Executor exceptions as Unknown and does not auto-retry.
- Rebuilds PolicyGate approval state from ApprovalGranted / ApprovalConsumed events.

## Standalone command-receipt reference model

transactional_store.py provides an additional reference model for:
- One SQLite transaction for event batch, domain-row mutation, and command receipt.
- Deterministic EventId values derived from CommandId and ordinal.
- Receipt reconciliation after a simulated lost commit acknowledgement.
- Compare-and-append using an expected latest EventSequence.
- Durable Approval consumption and single-use enforcement across store reopen.
- Executor invocation only after DispatchStarted commits.
- Unknown derivation when outcome persistence is absent.

This module is deliberately separate from Coordinator's EventStore. Its CommandId /
Receipt / CAS model is a candidate for a later integration review, not a claim that
the current Coordinator has already adopted those exact database contracts.

## Deliberate limits

- Python sqlite3 only; no claim about the Pokke .NET, Android, or Room runtime.
- No multi-process external-side-effect fencing. The experiment assumes a
  single-process, single-dispatch-owner MVP.
- CAS protects database append order, not a stale process already past the
  external-executor boundary.
- Lost commit acknowledgement is simulated by a post-COMMIT hook; real power-loss,
  filesystem, WAL, and Android storage behavior still require runtime-specific tests.
- Approval expiry in the standalone model uses UTC ISO strings; the Coordinator
  PolicyGate experiment uses deterministic ticks. Clock trust/skew and unifying the
  expiry contract remain open.
- No merge to main, no product-level SpecFix, and no Android/Room runtime validation.

## Verification

The branch CI workflow runs the existing Coordinator harness and full unittest
discovery under Python 3.12. At commit 987100086a4aa546411faeab37c013231845cc98,
GitHub Actions run 49131838692 succeeded: 275 tests passed.
