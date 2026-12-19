-- UNIT-PROD-02A schema proposal v1.
-- SQLite syntax only. This is a reviewed DDL artifact, NOT a claim that the
-- Android Runtime/Native SQLite provider has been validated.
PRAGMA foreign_keys = ON;

CREATE TABLE schema_migrations (
    version INTEGER PRIMARY KEY CHECK (version >= 1),
    migration_id TEXT NOT NULL UNIQUE,
    checksum_sha256 TEXT NOT NULL CHECK (length(checksum_sha256) = 64 AND checksum_sha256 NOT GLOB '*[^0-9a-f]*'),
    applied_at_utc TEXT NOT NULL
);

CREATE TABLE workspace_meta (
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    workspace_id TEXT NOT NULL UNIQUE,
    schema_version INTEGER NOT NULL CHECK (schema_version >= 1),
    created_at_utc TEXT NOT NULL
);

CREATE TABLE process_run_index (
    process_run_id TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL,
    started_at_utc TEXT NOT NULL,
    ended_at_utc TEXT,
    status TEXT NOT NULL CHECK (status IN ('ACTIVE', 'CLOSED', 'INTERRUPTED')),
    FOREIGN KEY (workspace_id) REFERENCES workspace_meta(workspace_id),
    CHECK (ended_at_utc IS NULL OR ended_at_utc >= started_at_utc),
    CHECK ((status = 'ACTIVE' AND ended_at_utc IS NULL) OR
           (status IN ('CLOSED', 'INTERRUPTED') AND ended_at_utc IS NOT NULL))
);

-- One current writer per Workspace DB. Epoch only increases; a process restart
-- must acquire a new epoch. The provider must serialize acquisition and command
-- commits in SQLite transactions and reject stale epochs.
CREATE UNIQUE INDEX ux_process_run_one_active_per_workspace
    ON process_run_index(workspace_id) WHERE status = 'ACTIVE';

CREATE TABLE writer_state (
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    writer_epoch INTEGER NOT NULL CHECK (writer_epoch >= 1),
    process_run_id TEXT NOT NULL,
    acquired_at_utc TEXT NOT NULL,
    FOREIGN KEY (process_run_id) REFERENCES process_run_index(process_run_id)
);

CREATE TABLE event_catalog (
    event_type TEXT NOT NULL,
    schema_version INTEGER NOT NULL CHECK (schema_version >= 1),
    PRIMARY KEY (event_type, schema_version)
);

-- Closed allowlist from the current DomainEvent catalog. Unknown type/version
-- must fail closed; RoundOpened v1 remains Discussion-only at domain validation.
INSERT INTO event_catalog(event_type, schema_version) VALUES
    ('WorkCreated', 1),
    ('WorkCompleted', 1),
    ('StopRequested', 1),
    ('StopConfirmed', 1),
    ('WorkStateChanged', 1),
    ('RoundOpened', 1),
    ('RoundOpened', 2),
    ('OpinionSubmitted', 1),
    ('RoundClosed', 1),
    ('DeliverableVersionSubmitted', 1),
    ('AcceptanceRecorded', 1),
    ('IntegrityFaultRaised', 1),
    ('IntegrityFaultCleared', 1);

CREATE TABLE events (
    sequence INTEGER PRIMARY KEY CHECK (sequence > 0),
    event_id TEXT NOT NULL UNIQUE,
    event_type TEXT NOT NULL,
    schema_version INTEGER NOT NULL CHECK (schema_version >= 1),
    source_kind TEXT NOT NULL CHECK (source_kind IN ('HUMAN', 'AI', 'SYSTEM')),
    source_id TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    payload_sha256 TEXT NOT NULL CHECK (length(payload_sha256) = 64 AND payload_sha256 NOT GLOB '*[^0-9a-f]*'),
    created_at_utc TEXT NOT NULL,
    FOREIGN KEY (event_type, schema_version) REFERENCES event_catalog(event_type, schema_version)
);

CREATE TABLE command_receipts (
    command_id TEXT PRIMARY KEY,
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64 AND request_hash NOT GLOB '*[^0-9a-f]*'),
    event_batch_sha256 TEXT NOT NULL CHECK (length(event_batch_sha256) = 64 AND event_batch_sha256 NOT GLOB '*[^0-9a-f]*'),
    canonicalization_version INTEGER NOT NULL CHECK (canonicalization_version >= 1),
    first_sequence INTEGER NOT NULL CHECK (first_sequence > 0),
    last_sequence INTEGER NOT NULL CHECK (last_sequence >= first_sequence),
    result_code TEXT NOT NULL,
    result_ref TEXT,
    writer_epoch INTEGER NOT NULL CHECK (writer_epoch >= 1),
    process_run_id TEXT NOT NULL,
    committed_at_utc TEXT NOT NULL,
    FOREIGN KEY (first_sequence) REFERENCES events(sequence) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (last_sequence) REFERENCES events(sequence) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (process_run_id) REFERENCES process_run_index(process_run_id)
);

CREATE TABLE action_identity (
    action_id TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL,
    created_by_command_id TEXT NOT NULL,
    created_sequence INTEGER NOT NULL,
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64 AND request_hash NOT GLOB '*[^0-9a-f]*'),
    FOREIGN KEY (workspace_id) REFERENCES workspace_meta(workspace_id),
    FOREIGN KEY (created_by_command_id) REFERENCES command_receipts(command_id),
    FOREIGN KEY (created_sequence) REFERENCES events(sequence)
);

CREATE TABLE approval_grants (
    approval_id TEXT PRIMARY KEY,
    workspace_id TEXT NOT NULL,
    process_run_id TEXT NOT NULL,
    action_id TEXT NOT NULL,
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64 AND request_hash NOT GLOB '*[^0-9a-f]*'),
    target_version_id TEXT NOT NULL,
    policy_version TEXT NOT NULL,
    principal_id TEXT NOT NULL,
    nonce_id TEXT NOT NULL UNIQUE,
    issued_monotonic_nanos INTEGER NOT NULL CHECK (issued_monotonic_nanos >= 0),
    expires_monotonic_nanos INTEGER NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('PENDING', 'CONSUMED', 'INVALIDATED')),
    FOREIGN KEY (workspace_id) REFERENCES workspace_meta(workspace_id),
    FOREIGN KEY (process_run_id) REFERENCES process_run_index(process_run_id),
    FOREIGN KEY (action_id) REFERENCES action_identity(action_id),
    CHECK (expires_monotonic_nanos > issued_monotonic_nanos),
    CHECK (expires_monotonic_nanos - issued_monotonic_nanos <= 300000000000)
);

CREATE TABLE approval_consumptions (
    approval_id TEXT PRIMARY KEY,
    nonce_id TEXT NOT NULL UNIQUE,
    command_id TEXT NOT NULL UNIQUE,
    action_id TEXT NOT NULL,
    request_hash TEXT NOT NULL CHECK (length(request_hash) = 64 AND request_hash NOT GLOB '*[^0-9a-f]*'),
    target_version_id TEXT NOT NULL,
    process_run_id TEXT NOT NULL,
    consumed_monotonic_nanos INTEGER NOT NULL CHECK (consumed_monotonic_nanos >= 0),
    FOREIGN KEY (approval_id) REFERENCES approval_grants(approval_id),
    FOREIGN KEY (command_id) REFERENCES command_receipts(command_id),
    FOREIGN KEY (action_id) REFERENCES action_identity(action_id),
    FOREIGN KEY (process_run_id) REFERENCES process_run_index(process_run_id)
);

CREATE INDEX ix_events_event_type ON events(event_type, schema_version);
CREATE INDEX ix_approvals_process_run_status ON approval_grants(process_run_id, status);
CREATE INDEX ix_action_identity_workspace ON action_identity(workspace_id, action_id);

-- Append-only invariants. These triggers are syntactically SQLite-compatible,
-- but exact Runtime/provider behavior remains gated on the separately approved
-- Android SQLite/provider Spike.
CREATE TRIGGER events_sequence_must_append
BEFORE INSERT ON events
WHEN NEW.sequence <> COALESCE((SELECT MAX(sequence) + 1 FROM events), 1) BEGIN
    SELECT RAISE(ABORT, 'Event sequence must append contiguously');
END;

CREATE TRIGGER events_no_update
BEFORE UPDATE ON events BEGIN
    SELECT RAISE(ABORT, 'events are append-only');
END;

CREATE TRIGGER events_no_delete
BEFORE DELETE ON events BEGIN
    SELECT RAISE(ABORT, 'events are append-only');
END;

CREATE TRIGGER receipts_no_update
BEFORE UPDATE ON command_receipts BEGIN
    SELECT RAISE(ABORT, 'command receipts are immutable');
END;

CREATE TRIGGER receipts_no_delete
BEFORE DELETE ON command_receipts BEGIN
    SELECT RAISE(ABORT, 'command receipts are immutable');
END;

CREATE TRIGGER workspace_meta_no_update
BEFORE UPDATE OF workspace_id ON workspace_meta BEGIN
    SELECT RAISE(ABORT, 'Workspace identity is immutable');
END;

CREATE TRIGGER workspace_meta_no_delete
BEFORE DELETE ON workspace_meta BEGIN
    SELECT RAISE(ABORT, 'Workspace identity is immutable');
END;

CREATE TRIGGER action_identity_creation_binding
BEFORE INSERT ON action_identity
WHEN NOT EXISTS (
    SELECT 1 FROM command_receipts
    WHERE command_id = NEW.created_by_command_id
      AND NEW.created_sequence BETWEEN first_sequence AND last_sequence
      AND request_hash = NEW.request_hash
) BEGIN
    SELECT RAISE(ABORT, 'Action identity must bind to its creating command Receipt and Event range');
END;

CREATE TRIGGER action_identity_no_update
BEFORE UPDATE ON action_identity BEGIN
    SELECT RAISE(ABORT, 'Action identity is immutable');
END;

CREATE TRIGGER action_identity_no_delete
BEFORE DELETE ON action_identity BEGIN
    SELECT RAISE(ABORT, 'Action identity is immutable');
END;

CREATE TRIGGER approval_grant_bindings_immutable
BEFORE UPDATE OF approval_id, workspace_id, process_run_id, action_id, request_hash,
    target_version_id, policy_version, principal_id, nonce_id,
    issued_monotonic_nanos, expires_monotonic_nanos
ON approval_grants BEGIN
    SELECT RAISE(ABORT, 'Approval bindings are immutable');
END;

CREATE TRIGGER approval_grants_no_delete
BEFORE DELETE ON approval_grants BEGIN
    SELECT RAISE(ABORT, 'Approval grants are retained as audit facts');
END;

CREATE TRIGGER approval_grant_insert_pending_only
BEFORE INSERT ON approval_grants
WHEN NEW.status <> 'PENDING' BEGIN
    SELECT RAISE(ABORT, 'new Approval grants must start PENDING');
END;

CREATE TRIGGER approval_grant_status_transition
BEFORE UPDATE OF status ON approval_grants
WHEN OLD.status <> 'PENDING'
   OR NEW.status NOT IN ('CONSUMED', 'INVALIDATED') BEGIN
    SELECT RAISE(ABORT, 'Approval status may transition once from PENDING to a terminal state');
END;

-- Closing/interruption of a ProcessRun invalidates all of its still-pending grants.
-- The status trigger above ensures this is a one-way transition.
CREATE TRIGGER process_run_invalidate_pending_approvals
AFTER UPDATE OF status ON process_run_index
WHEN OLD.status = 'ACTIVE' AND NEW.status IN ('CLOSED', 'INTERRUPTED') BEGIN
    UPDATE approval_grants
       SET status = 'INVALIDATED'
     WHERE process_run_id = OLD.process_run_id
       AND status = 'PENDING';
END;

CREATE TRIGGER approval_consumptions_no_update
BEFORE UPDATE ON approval_consumptions BEGIN
    SELECT RAISE(ABORT, 'Approval consumptions are immutable');
END;

CREATE TRIGGER approval_consumptions_no_delete
BEFORE DELETE ON approval_consumptions BEGIN
    SELECT RAISE(ABORT, 'Approval consumptions are immutable');
END;

CREATE TRIGGER schema_migrations_version_must_append
BEFORE INSERT ON schema_migrations
WHEN NEW.version <> COALESCE((SELECT MAX(version) + 1 FROM schema_migrations), 1) BEGIN
    SELECT RAISE(ABORT, 'Schema migration versions must append contiguously');
END;

CREATE TRIGGER schema_migrations_updates_workspace_version
AFTER INSERT ON schema_migrations BEGIN
    UPDATE workspace_meta
       SET schema_version = NEW.version
     WHERE singleton_id = 1;
END;

CREATE TRIGGER workspace_schema_version_matches_ledger
BEFORE UPDATE OF schema_version ON workspace_meta
WHEN NEW.schema_version <> COALESCE(
    (SELECT MAX(version) FROM schema_migrations),
    OLD.schema_version
) BEGIN
    SELECT RAISE(ABORT, 'Workspace schema version must match the migration ledger');
END;

CREATE TRIGGER schema_migrations_no_update
BEFORE UPDATE ON schema_migrations BEGIN
    SELECT RAISE(ABORT, 'migration history is immutable');
END;

CREATE TRIGGER schema_migrations_no_delete
BEFORE DELETE ON schema_migrations BEGIN
    SELECT RAISE(ABORT, 'migration history is immutable');
END;

CREATE TRIGGER event_catalog_no_update
BEFORE UPDATE ON event_catalog BEGIN
    SELECT RAISE(ABORT, 'event catalog entries are immutable');
END;

CREATE TRIGGER event_catalog_no_delete
BEFORE DELETE ON event_catalog BEGIN
    SELECT RAISE(ABORT, 'event catalog entries are immutable');
END;

CREATE TRIGGER writer_state_insert_requires_active_run
BEFORE INSERT ON writer_state
WHEN NOT EXISTS (
    SELECT 1 FROM process_run_index
    WHERE process_run_id = NEW.process_run_id AND status = 'ACTIVE'
) BEGIN
    SELECT RAISE(ABORT, 'writer must belong to an active ProcessRun');
END;

CREATE TRIGGER writer_state_update_fences_old_epoch
BEFORE UPDATE ON writer_state
WHEN NEW.writer_epoch <= OLD.writer_epoch
   OR NOT EXISTS (
       SELECT 1 FROM process_run_index
       WHERE process_run_id = NEW.process_run_id AND status = 'ACTIVE'
   ) BEGIN
    SELECT RAISE(ABORT, 'WriterEpoch must increase and bind to an active ProcessRun');
END;

CREATE TRIGGER writer_state_no_delete
BEFORE DELETE ON writer_state BEGIN
    SELECT RAISE(ABORT, 'WriterEpoch ledger cannot be deleted');
END;

CREATE TRIGGER command_receipt_range_must_append
BEFORE INSERT ON command_receipts
WHEN NEW.first_sequence <> COALESCE((SELECT MAX(last_sequence) + 1 FROM command_receipts), 1)
   OR (SELECT COUNT(*) FROM events
       WHERE sequence BETWEEN NEW.first_sequence AND NEW.last_sequence)
      <> NEW.last_sequence - NEW.first_sequence + 1 BEGIN
    SELECT RAISE(ABORT, 'Receipt range must append contiguously and cover existing Events');
END;

CREATE TRIGGER command_receipt_requires_current_writer
BEFORE INSERT ON command_receipts
WHEN NOT EXISTS (
    SELECT 1 FROM writer_state
    WHERE singleton_id = 1
      AND writer_epoch = NEW.writer_epoch
      AND process_run_id = NEW.process_run_id
) OR NOT EXISTS (
    SELECT 1 FROM process_run_index
    WHERE process_run_id = NEW.process_run_id
      AND status = 'ACTIVE'
) BEGIN
    SELECT RAISE(ABORT, 'stale WriterEpoch or ProcessRun');
END;

CREATE TRIGGER process_run_transition_once
BEFORE UPDATE ON process_run_index
WHEN OLD.status <> 'ACTIVE'
   OR NEW.process_run_id <> OLD.process_run_id
   OR NEW.workspace_id <> OLD.workspace_id
   OR NEW.started_at_utc <> OLD.started_at_utc
   OR NEW.status NOT IN ('CLOSED', 'INTERRUPTED')
   OR NEW.ended_at_utc IS NULL BEGIN
    SELECT RAISE(ABORT, 'ProcessRun may transition once from ACTIVE to terminal');
END;

CREATE TRIGGER process_run_no_delete
BEFORE DELETE ON process_run_index BEGIN
    SELECT RAISE(ABORT, 'ProcessRun history is immutable');
END;

CREATE TRIGGER approval_consumption_requires_consumed_grant
BEFORE INSERT ON approval_consumptions
WHEN NOT EXISTS (
    SELECT 1 FROM approval_grants
    WHERE approval_id = NEW.approval_id
      AND nonce_id = NEW.nonce_id
      AND action_id = NEW.action_id
      AND request_hash = NEW.request_hash
      AND target_version_id = NEW.target_version_id
      AND process_run_id = NEW.process_run_id
      AND status = 'CONSUMED'
      AND NEW.consumed_monotonic_nanos >= issued_monotonic_nanos
      AND NEW.consumed_monotonic_nanos < expires_monotonic_nanos
      AND EXISTS (
          SELECT 1 FROM command_receipts
          WHERE command_id = NEW.command_id
            AND request_hash = NEW.request_hash
            AND process_run_id = NEW.process_run_id
      )
) BEGIN
    SELECT RAISE(ABORT, 'Approval grant must match and be consumed');
END;

CREATE TRIGGER approval_grant_workspace_binding
BEFORE INSERT ON approval_grants
WHEN NOT EXISTS (
    SELECT 1 FROM action_identity
    WHERE action_id = NEW.action_id AND workspace_id = NEW.workspace_id
) OR NOT EXISTS (
    SELECT 1 FROM process_run_index
    WHERE process_run_id = NEW.process_run_id
      AND workspace_id = NEW.workspace_id
      AND status = 'ACTIVE'
) BEGIN
    SELECT RAISE(ABORT, 'Approval must bind to the same Workspace, Action and ProcessRun');
END;
