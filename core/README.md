# UNIT-PROD-01 Core

This module contains the Android-independent Kotlin/JVM domain contract.

## Build

Requires JDK 17 and Gradle 8.10.2.

```sh
gradle --no-daemon clean test
```

## Current boundary

- Member reads enter through `WorkspaceCore.viewFor(PrincipalToken)`.
- The injected `PrincipalVerifier` resolves a `PrincipalToken` to a trusted `PrincipalIdentity`. Every event write is authenticated; opinion submissions must match the submitting member, and Acceptance must match the authenticated human actor. The host adapter is responsible for token issuance and verification. The host authentication adapter is responsible for issuing and verifying tokens.
- Initial reviewer opinions remain private until every required reviewer submits and the round closes as COMPLETE.
- Acceptance is human-only, requires a COMPLETE round, binds DeliverableId + VersionId + SHA-256, and rejects an actorId that differs from the authenticated principal.
- WorkCompleted is a Work lifecycle fact, not an Acceptance decision. Acceptance remains separately recorded against an immutable Deliverable Version.
- StopRequested records intent only. StopConfirmed and WorkStateChanged are separate observations; either order is accepted, missing evidence remains INCOMPLETE, and contradictions are exposed rather than inferred.
- Domain events contain evidence references and metadata, never body text or attachments.
- The EventStore assigns EventSequence; Core receives it separately in append(sequence, principal, event). EventId/schemaVersion/event type belong to the domain event. DDL v2 storage envelope fields (OccurredAt, RecordedAt, SourceKind, SourceId, CorrelationId, CausationEventId, MessageId, ActionId) are mapped by the EventStore Unit and are not invented in this Unit.
- Sequence gaps, duplicate EventIds, and unknown schema versions fail closed.
- Restricted diagnostics expose only a typed fault code and counters.

## Explicitly out of scope

Android UI, Room/SQLite persistence, physical ArtifactStore, model runtime, autonomous AI execution, external dispatch, and multi-device synchronization.

DP-11 legacy Approval interpretation and DP-17 storage migration/downgrade behavior belong to the Unit-02 Trace Store boundary; Fake Adapter forbidden-command controls belong to Unit-04. They are not claimed as Unit-01 evidence.

This is a Unit-01 domain slice, not evidence that all THR-0007 P0 requirements have passed.
