#!/usr/bin/env python3
"""Validate the checked-in UNIT-PROD-02A SQLite schema with Python's sqlite3.

This is a deterministic host-SQLite schema/constraint test. It is not evidence
for Android Runtime, Room, Native SQLite version, fsync, WAL or device durability.
"""
from __future__ import annotations

import sqlite3
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCHEMA = ROOT / "docs" / "unit-prod-02a-schema-v1.sql"
HASH_A = "a" * 64
HASH_B = "b" * 64
HASH_C = "c" * 64
HASH_INVALID = "g" * 64


def expect_integrity_error(label: str, action) -> None:
    try:
        action()
    except sqlite3.IntegrityError:
        return
    raise AssertionError(f"{label}: expected sqlite3.IntegrityError")


def main() -> None:
    connection = sqlite3.connect(":memory:")
    connection.execute("PRAGMA foreign_keys = ON")
    connection.executescript(SCHEMA.read_text(encoding="utf-8"))

    connection.execute(
        "INSERT INTO workspace_meta VALUES (1, ?, 1, ?)",
        ("workspace-1", "2026-12-15T00:00:00Z"),
    )
    connection.execute(
        "INSERT INTO process_run_index VALUES (?, ?, ?, NULL, 'ACTIVE')",
        ("run-1", "workspace-1", "2026-12-15T00:00:00Z"),
    )
    expect_integrity_error(
        "one active ProcessRun per Workspace",
        lambda: connection.execute(
            "INSERT INTO process_run_index VALUES (?, ?, ?, NULL, 'ACTIVE')",
            ("run-2", "workspace-1", "2026-12-15T00:01:00Z"),
        ),
    )
    connection.execute(
        "INSERT INTO writer_state VALUES (1, 1, ?, ?)",
        ("run-1", "2026-12-15T00:00:00Z"),
    )

    connection.execute(
        """INSERT INTO events
           VALUES (1, 'event-1', 'WorkCreated', 1, 'HUMAN', 'human-1',
                   '{}', ?, '2026-12-15T00:00:01Z')""",
        (HASH_A,),
    )
    expect_integrity_error(
        "Event catalog entries are immutable",
        lambda: connection.execute(
            "UPDATE event_catalog SET schema_version = 9 WHERE event_type = 'WorkCreated'"
        ),
    )
    expect_integrity_error(
        "WriterEpoch must strictly increase",
        lambda: connection.execute(
            "UPDATE writer_state SET writer_epoch = 1 WHERE singleton_id = 1"
        ),
    )

    connection.execute(
        """INSERT INTO command_receipts
           VALUES ('command-1', ?, ?, 1, 1, 1, 'COMMITTED', NULL, 1,
                   'run-1', '2026-12-15T00:00:02Z')""",
        (HASH_B, HASH_C),
    )
    # Hash columns must contain exactly 64 lowercase hexadecimal characters.
    connection.execute("SAVEPOINT bad_event_hash")
    expect_integrity_error(
        "Event payload hash must be lowercase SHA-256",
        lambda: connection.execute(
            """INSERT INTO events
               VALUES (2, 'event-bad-hash', 'WorkCreated', 1, 'HUMAN', 'human-1',
                       '{}', ?, '2026-12-15T00:00:03Z')""",
            (HASH_INVALID,),
        ),
    )
    connection.execute("ROLLBACK TO bad_event_hash")
    connection.execute("RELEASE bad_event_hash")

    # Isolate malformed Receipt hashes with a staged sequence-2 Event, then roll back.
    connection.execute("SAVEPOINT bad_receipt_hash")
    connection.execute(
        """INSERT INTO events
           VALUES (2, 'event-hash-probe', 'WorkCreated', 1, 'HUMAN', 'human-1',
                   '{}', ?, '2026-12-15T00:00:03Z')""",
        (HASH_C,),
    )
    expect_integrity_error(
        "Receipt event batch hash must be lowercase SHA-256",
        lambda: connection.execute(
            """INSERT INTO command_receipts
               VALUES ('command-bad-hash', ?, ?, 1, 2, 2, 'COMMITTED', NULL, 1,
                       'run-1', '2026-12-15T00:00:03Z')""",
            (HASH_B, HASH_INVALID),
        ),
    )
    expect_integrity_error(
        "Receipt request hash must be lowercase SHA-256",
        lambda: connection.execute(
            """INSERT INTO command_receipts
               VALUES ('command-bad-request-hash', ?, ?, 1, 2, 2, 'COMMITTED', NULL, 1,
                       'run-1', '2026-12-15T00:00:03Z')""",
            (HASH_INVALID, HASH_C),
        ),
    )
    connection.execute("ROLLBACK TO bad_receipt_hash")
    connection.execute("RELEASE bad_receipt_hash")

    # A valid second command proves the sequence and Receipt-range guards allow normal appends.
    connection.execute(
        """INSERT INTO events
           VALUES (2, 'event-2', 'WorkCreated', 1, 'HUMAN', 'human-1',
                   '{}', ?, '2026-12-15T00:00:03Z')""",
        (HASH_C,),
    )
    connection.execute(
        """INSERT INTO command_receipts
           VALUES ('command-2', ?, ?, 1, 2, 2, 'COMMITTED', NULL, 1,
                   'run-1', '2026-12-15T00:00:03Z')""",
        (HASH_B, HASH_C),
    )
    expect_integrity_error(
        "Event sequence cannot skip",
        lambda: connection.execute(
            """INSERT INTO events
               VALUES (4, 'event-gap', 'WorkCreated', 1, 'HUMAN', 'human-1',
                       '{}', ?, '2026-12-15T00:00:04Z')""",
            (HASH_C,),
        ),
    )
    expect_integrity_error(
        "Receipt ranges cannot overlap or be reused",
        lambda: connection.execute(
            """INSERT INTO command_receipts
               VALUES ('command-overlap', ?, ?, 1, 2, 2, 'COMMITTED', NULL, 1,
                       'run-1', '2026-12-15T00:00:04Z')""",
            (HASH_B, HASH_C),
        ),
    )
    expect_integrity_error(
        "Receipt must cover existing contiguous Events",
        lambda: connection.execute(
            """INSERT INTO command_receipts
               VALUES ('command-missing-event', ?, ?, 1, 3, 3, 'COMMITTED', NULL, 1,
                       'run-1', '2026-12-15T00:00:04Z')""",
            (HASH_B, HASH_C),
        ),
    )
    expect_integrity_error(
        "Event rows are immutable",
        lambda: connection.execute(
            "UPDATE events SET payload_json = 'changed' WHERE sequence = 1"
        ),
    )
    expect_integrity_error(
        "Command receipts are immutable",
        lambda: connection.execute(
            "UPDATE command_receipts SET result_code = 'CHANGED' WHERE command_id = 'command-1'"
        ),
    )

    # Schema version is controlled by the append-only migration ledger.
    expect_integrity_error(
        "Migration checksum must be lowercase SHA-256",
        lambda: connection.execute(
            "INSERT INTO schema_migrations VALUES (1, 'initial-invalid', ?, '2026-12-15T00:00:00Z')",
            (HASH_INVALID,),
        ),
    )
    connection.execute(
        "INSERT INTO schema_migrations VALUES (1, 'initial-v1', ?, '2026-12-15T00:00:00Z')",
        (HASH_A,),
    )
    expect_integrity_error(
        "Workspace schema version cannot advance without a migration ledger row",
        lambda: connection.execute(
            "UPDATE workspace_meta SET schema_version = 2 WHERE singleton_id = 1"
        ),
    )
    connection.execute(
        "INSERT INTO schema_migrations VALUES (2, 'followup-v2', ?, '2026-12-15T00:01:00Z')",
        (HASH_B,),
    )
    schema_version = connection.execute(
        "SELECT schema_version FROM workspace_meta WHERE singleton_id = 1"
    ).fetchone()[0]
    if schema_version != 2:
        raise AssertionError("Migration ledger insertion must advance Workspace schema_version")
    expect_integrity_error(
        "Schema migration versions cannot skip",
        lambda: connection.execute(
            "INSERT INTO schema_migrations VALUES (4, 'gap-v4', ?, '2026-12-15T00:02:00Z')",
            (HASH_C,),
        ),
    )
    expect_integrity_error(
        "Workspace schema version cannot roll back behind migration ledger",
        lambda: connection.execute(
            "UPDATE workspace_meta SET schema_version = 1 WHERE singleton_id = 1"
        ),
    )
    expect_integrity_error(
        "WorkspaceId is immutable",
        lambda: connection.execute(
            "UPDATE workspace_meta SET workspace_id = 'workspace-2' WHERE singleton_id = 1"
        ),
    )

    expect_integrity_error(
        "Unknown event type/version is rejected",
        lambda: connection.execute(
            """INSERT INTO events
               VALUES (3, 'event-3-unknown', 'UnknownEvent', 1, 'HUMAN', 'human-1',
                       '{}', ?, '2026-12-15T00:00:04Z')""",
            (HASH_C,),
        ),
    )

    connection.execute(
        """INSERT INTO action_identity
           VALUES ('action-1', 'workspace-1', 'command-1', 1, ?)""",
        (HASH_B,),
    )
    expect_integrity_error(
        "Action identity must reference an Event inside its creating Receipt range",
        lambda: connection.execute(
            """INSERT INTO action_identity
               VALUES ('action-out-of-range', 'workspace-1', 'command-1', 2, ?)""",
            (HASH_B,),
        ),
    )
    expect_integrity_error(
        "Action identity is immutable",
        lambda: connection.execute(
            "UPDATE action_identity SET action_id = 'action-2' WHERE action_id = 'action-1'"
        ),
    )

    connection.execute(
        """INSERT INTO approval_grants
           VALUES ('approval-1', 'workspace-1', 'run-1', 'action-1', ?,
                   'version-1', 'policy-v1', 'human-1', 'nonce-1',
                   1000, 300000001000, 'PENDING')""",
        (HASH_B,),
    )
    expect_integrity_error(
        "Approval TTL is capped at five minutes",
        lambda: connection.execute(
            """INSERT INTO approval_grants
               VALUES ('approval-too-long', 'workspace-1', 'run-1', 'action-1', ?,
                       'version-1', 'policy-v1', 'human-1', 'nonce-too-long',
                       1000, 300000001001, 'PENDING')""",
            (HASH_B,),
        ),
    )
    expect_integrity_error(
        "Approval binding is immutable",
        lambda: connection.execute(
            "UPDATE approval_grants SET request_hash = ? WHERE approval_id = 'approval-1'",
            (HASH_C,),
        ),
    )
    # New grants must begin pending; terminal states cannot be reopened or rewritten.
    expect_integrity_error(
        "Approval grants must start pending",
        lambda: connection.execute(
            """INSERT INTO approval_grants
               VALUES ('approval-invalid-insert', 'workspace-1', 'run-1', 'action-1', ?,
                       'version-1', 'policy-v1', 'human-1', 'nonce-invalid-insert',
                       1000, 2000, 'CONSUMED')""",
            (HASH_B,),
        ),
    )
    connection.execute(
        """INSERT INTO approval_grants
           VALUES ('approval-pending-restart', 'workspace-1', 'run-1', 'action-1', ?,
                   'version-1', 'policy-v1', 'human-1', 'nonce-pending-restart',
                   1000, 2000, 'PENDING')""",
        (HASH_B,),
    )

    # Status alone may transition once from PENDING to CONSUMED.
    connection.execute(
        "UPDATE approval_grants SET status = 'CONSUMED' WHERE approval_id = 'approval-1'"
    )
    expect_integrity_error(
        "Consumed Approval cannot be reopened",
        lambda: connection.execute(
            "UPDATE approval_grants SET status = 'PENDING' WHERE approval_id = 'approval-1'"
        ),
    )
    expect_integrity_error(
        "Consumed Approval cannot be invalidated or rewritten",
        lambda: connection.execute(
            "UPDATE approval_grants SET status = 'INVALIDATED' WHERE approval_id = 'approval-1'"
        ),
    )
    connection.execute(
        """INSERT INTO approval_consumptions
           VALUES ('approval-1', 'nonce-1', 'command-1', 'action-1', ?,
                   'version-1', 'run-1', 2000)""",
        (HASH_B,),
    )
    connection.execute(
        """INSERT INTO approval_grants
           VALUES ('approval-expired', 'workspace-1', 'run-1', 'action-1', ?,
                   'version-1', 'policy-v1', 'human-1', 'nonce-expired',
                   1000, 2000, 'PENDING')""",
        (HASH_B,),
    )
    connection.execute(
        "UPDATE approval_grants SET status = 'CONSUMED' WHERE approval_id = 'approval-expired'"
    )
    expect_integrity_error(
        "Approval cannot be consumed at its expiry boundary",
        lambda: connection.execute(
            """INSERT INTO approval_consumptions
               VALUES ('approval-expired', 'nonce-expired', 'command-2', 'action-1', ?,
                       'version-1', 'run-1', 2000)""",
            (HASH_B,),
        ),
    )
    expect_integrity_error(
        "Approval consumption is one-shot",
        lambda: connection.execute(
            """INSERT INTO approval_consumptions
               VALUES ('approval-1', 'nonce-1', 'command-1', 'action-1', ?,
                       'version-1', 'run-1', 2001)""",
            (HASH_B,),
        ),
    )

    # A writer epoch can advance only while bound to an active ProcessRun.
    connection.execute("UPDATE writer_state SET writer_epoch = 2 WHERE singleton_id = 1")
    connection.execute(
        "UPDATE process_run_index SET status = 'INTERRUPTED', ended_at_utc = ? WHERE process_run_id = 'run-1'",
        ("2026-12-15T00:05:00Z",),
    )
    expect_integrity_error(
        "Approval cannot be granted to a terminal ProcessRun",
        lambda: connection.execute(
            """INSERT INTO approval_grants
               VALUES ('approval-closed-run', 'workspace-1', 'run-1', 'action-1', ?,
                       'version-1', 'policy-v1', 'human-1', 'nonce-closed-run',
                       1000, 2000, 'PENDING')""",
            (HASH_B,),
        ),
    )
    connection.execute("SAVEPOINT closed_run_receipt")
    connection.execute(
        """INSERT INTO events
           VALUES (3, 'event-closed-run', 'WorkCreated', 1, 'HUMAN', 'human-1',
                   '{}', ?, '2026-12-15T00:05:01Z')""",
        (HASH_C,),
    )
    expect_integrity_error(
        "Command Receipt cannot be committed by a terminal ProcessRun",
        lambda: connection.execute(
            """INSERT INTO command_receipts
               VALUES ('command-closed-run', ?, ?, 1, 3, 3, 'COMMITTED', NULL, 2,
                       'run-1', '2026-12-15T00:05:01Z')""",
            (HASH_B, HASH_C),
        ),
    )
    connection.execute("ROLLBACK TO closed_run_receipt")
    connection.execute("RELEASE closed_run_receipt")
    approval_status = connection.execute(
        "SELECT status FROM approval_grants WHERE approval_id = 'approval-pending-restart'"
    ).fetchone()[0]
    if approval_status != "INVALIDATED":
        raise AssertionError("Pending Approval must be invalidated when its ProcessRun terminates")
    expect_integrity_error(
        "Invalidated Approval cannot be consumed or reopened",
        lambda: connection.execute(
            "UPDATE approval_grants SET status = 'CONSUMED' WHERE approval_id = 'approval-pending-restart'"
        ),
    )
    connection.execute(
        "INSERT INTO process_run_index VALUES ('run-2', 'workspace-1', '2026-12-15T00:06:00Z', NULL, 'ACTIVE')"
    )
    connection.execute(
        "UPDATE writer_state SET writer_epoch = 3, process_run_id = 'run-2' WHERE singleton_id = 1"
    )
    expect_integrity_error(
        "ProcessRun terminal state cannot be reopened",
        lambda: connection.execute(
            "UPDATE process_run_index SET status = 'ACTIVE', ended_at_utc = NULL WHERE process_run_id = 'run-1'"
        ),
    )
    expect_integrity_error(
        "WriterEpoch ledger cannot be deleted",
        lambda: connection.execute("DELETE FROM writer_state WHERE singleton_id = 1"),
    )

    expect_integrity_error(
        "Migration ledger is immutable",
        lambda: connection.execute(
            "UPDATE schema_migrations SET migration_id = 'changed' WHERE version = 1"
        ),
    )

    connection.commit()
    print("UNIT-PROD-02A schema validation: PASS")
    print(f"SQLite version: {sqlite3.sqlite_version}")
    print("Validated: Workspace identity, ProcessRun uniqueness, Event/Receipt immutability,")
    print("closed Event catalog, Action identity, Approval TTL/binding/one-shot, WriterEpoch fencing, ProcessRun lifecycle, migration ledger.")


if __name__ == "__main__":
    main()
