# Runtime boundary (UNIT-RUNTIME-LITERTLM)

Android-independent JVM Runtime pipeline for a future LiteRT-LM adapter.
No Android module, LiteRT-LM SDK dependency, model, or device work is included;
those remain separate gates.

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
  is barred while unresolved, emergency Close requires an explicit human
  risk-acceptance reference, and Resolution never auto re-dispatches.
  Watermark is the largest EffectSequence with all Dispatch reports accepted
  up to it; it does not imply execution success or resolution.
- Structural IDs embed a Runtime Run ID generated at startup and renewed on
  restart; previous-run callbacks are rejected as StaleRun.
- Automatic Runtime tool calling is prohibited at the contract boundary.

## Not included / separately gated

- Android application/module, LiteRT-LM SDK dependency or concrete SDK calls.
- Model download, storage, license/distribution checks.
- Device tests, performance/RAM/thermal/battery measurements, deployment.
