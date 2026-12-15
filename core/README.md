# UNIT-PROD-01 Core

This module contains the Android-independent Kotlin/JVM domain contract.

## Build

Requires JDK 17 and Gradle 8.10.2.

```sh
gradle --no-daemon clean test
```

## Current boundary

- Member reads enter through `WorkspaceCore.viewFor(PrincipalToken)`.
- The injected `MemberPrincipalVerifier` must resolve an authenticated principal. The host authentication adapter is responsible for issuing and verifying tokens.
- Initial reviewer opinions remain private until every required reviewer submits and the round closes as COMPLETE.
- Acceptance is human-only, requires a COMPLETE round, and binds DeliverableId + VersionId + SHA-256.
- Domain events contain evidence references and metadata, never body text or attachments.
- The EventStore assigns EventSequence; Core receives it separately in append(sequence, event). EventId/schemaVersion/event type belong to the domain event. DDL v2 storage envelope fields (OccurredAt, RecordedAt, SourceKind, SourceId, CorrelationId, CausationEventId, MessageId, ActionId) are mapped by the EventStore Unit and are not invented in this Unit.
- Sequence gaps, duplicate EventIds, and unknown schema versions fail closed.
- Restricted diagnostics expose only a typed fault code and counters.

## Explicitly out of scope

Android UI, Room/SQLite persistence, physical ArtifactStore, model runtime, autonomous AI execution, external dispatch, and multi-device synchronization.

This is an initial Unit-01 slice, not evidence that all THR-0007 P0 requirements have passed.
