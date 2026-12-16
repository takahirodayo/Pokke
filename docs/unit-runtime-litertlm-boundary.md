# Runtime boundary (UNIT-RUNTIME-LITERTLM)

This Unit implements the Android-independent contract and deterministic lifecycle guard for a future LiteRT-LM adapter.

## Included in this slice

- Runtime-neutral Kotlin/JVM DTOs and asynchronous `RuntimePort`.
- One Engine / one active generation lifecycle policy.
- Explicit separation of cancellation request from terminal cancellation observation.
- A cancelled Conversation is invalidated; another generation is blocked until the adapter confirms a fresh Conversation.
- Missing/unknown terminal observations, conversation-reset failures, observer failures, and Runtime failures fail closed.
- Unique operation/generation IDs within a Runtime lifecycle; reused IDs are rejected.
- Event protocol requires exactly one Started before chunks/terminal and at most one terminal event; stale or out-of-order events are rejected. A generation-ID mismatch, reentrant delivery attempt, or observer callback failure poisons the gate and prevents all later delivery.
- Concurrent generation starts are synchronized; only one wins.
- Automatic Runtime tool calling is prohibited at the contract boundary.

## Not included / separately gated

- Android application/module, LiteRT-LM SDK dependency or concrete SDK calls.
- Model download, storage, license/distribution checks, or model hashes not independently verified.
- Device tests, performance/RAM/thermal/battery measurements, background execution, deployment or publication.
- Proof that closing Runtime API objects causes OS memory reclamation.

The lifecycle reducer is not a LiteRT-LM implementation and does not establish device compatibility. A platform adapter must own Engine/Conversation, execute initialization off the UI thread, close Conversation before Engine, and map actual SDK observations to these contracts.
