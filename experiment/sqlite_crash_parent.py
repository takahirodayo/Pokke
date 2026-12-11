"""Persist dispatch intent in SQLite, launch child, then crash before result."""
from __future__ import annotations

import json
import pathlib
import sqlite3
import subprocess
import sys
import os

root = pathlib.Path(__file__).resolve().parent
database = pathlib.Path(sys.argv[1])
marker = pathlib.Path(sys.argv[2])

connection = sqlite3.connect(database)
connection.execute("PRAGMA recursive_triggers=ON")
if connection.execute("PRAGMA recursive_triggers").fetchone()[0] != 1:
    raise RuntimeError("recursive_triggers could not be enabled")

connection.executescript("""
CREATE TABLE events (
    event_sequence INTEGER PRIMARY KEY,
    event_id TEXT NOT NULL UNIQUE CHECK (length(trim(event_id, char(9,10,11,12,13,32))) > 0),
    event_type TEXT NOT NULL CHECK (length(trim(event_type, char(9,10,11,12,13,32))) > 0),
    schema_version INTEGER NOT NULL CHECK (schema_version >= 1),
    occurred_at TEXT NOT NULL,
    recorded_at TEXT NOT NULL,
    source_kind TEXT NOT NULL CHECK (source_kind IN ('human','agent','system')),
    source_id TEXT NOT NULL CHECK (length(trim(source_id, char(9,10,11,12,13,32))) > 0),
    correlation_id TEXT NOT NULL CHECK (length(trim(correlation_id, char(9,10,11,12,13,32))) > 0),
    causation_event_id TEXT CHECK (causation_event_id IS NULL OR length(trim(causation_event_id, char(9,10,11,12,13,32))) > 0),
    message_id TEXT CHECK (message_id IS NULL OR length(trim(message_id, char(9,10,11,12,13,32))) > 0),
    action_id TEXT CHECK (action_id IS NULL OR length(trim(action_id, char(9,10,11,12,13,32))) > 0),
    payload TEXT NOT NULL CHECK (json_valid(payload) AND json_type(payload) = 'object')
);
CREATE INDEX idx_events_action ON events(action_id) WHERE action_id IS NOT NULL;
CREATE TRIGGER events_no_update BEFORE UPDATE ON events
BEGIN SELECT RAISE(ABORT, 'append only'); END;
CREATE TRIGGER events_no_delete BEFORE DELETE ON events
BEGIN SELECT RAISE(ABORT, 'append only'); END;
""")
connection.execute(
    """INSERT INTO events (
       event_id,event_type,schema_version,occurred_at,recorded_at,
       source_kind,source_id,correlation_id,action_id,payload
    ) VALUES (?,?,?,?,?,?,?,?,?,?)""",
    (
        "evt-dispatch-1", "ActionDispatchRequested", 1,
        "2026-12-11T15:00:00Z", "2026-12-11T15:00:00Z",
        "system", "coordinator", "correlation-1", "action-1",
        json.dumps({"process_run_id": "process-run-1"}),
    ),
)
connection.commit()
connection.close()

subprocess.Popen(
    [sys.executable, str(root / "sqlite_crash_child.py"), str(marker)],
    stdin=subprocess.DEVNULL,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
# Crash after child dispatch and durable intent, before ActionDispatchResult.
os._exit(91)
