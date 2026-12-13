# THR-0007 transactional dispatch reference model

Executable reference model for Kuro's static-review findings. It is intentionally
separate from the existing Coordinator experiment.

It exercises:
- One SQLite transaction for an event batch, domain-row mutation, and command receipt.
- Deterministic EventId values derived from CommandId and ordinal.
- Receipt reconciliation after a simulated lost commit acknowledgement.
- Compare-and-append using an expected latest EventSequence.
- Durable ActionRequested and ApprovalGranted records.
- Atomic ApprovalConsumed + DispatchStarted, with target/args/instruction binding.
- Approval expiry and single-consumption enforcement across store reopen.
- Executor invocation only after the DispatchStarted transaction closes.
- Unclassified executor exceptions and missing outcome persistence deriving to Unknown.
- No automatic redispatch after Unknown or coordinator halt.

Limits:
- Python sqlite3 reference only; not the Pokke .NET/Android/Room runtime.
- Does not establish multi-process external-side-effect fencing. MVP assumption is
  single-process, single-dispatch-owner.
- CAS protects DB append order, not a stale process already past the executor boundary.
- Lost commit acknowledgement is simulated by a post-COMMIT hook; real power-loss,
  filesystem, WAL, and Android storage behavior still require runtime-specific tests.
- Approval expiry uses UTC ISO strings; clock trust and skew policy remain open.
- Does not replace or silently alter the earlier Coordinator implementation;
  integration is a separate reviewed change.

Run: python -m unittest discover -s experiment/thr_0007 -p test_transactional_store.py -v

CI scope: the branch workflow runs the full experiment unittest discovery under Python 3.12.
