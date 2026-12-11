"""SQLite-backed dispatch crash recovery and append-only probe (Linux CI)."""
from __future__ import annotations

import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parent


class SqliteDispatchCrashTests(unittest.TestCase):
    def test_reopen_after_coordinator_crash_preserves_intent_without_result(self):
        with tempfile.TemporaryDirectory(prefix="pokke-sqlite-crash-") as tmp:
            base = pathlib.Path(tmp)
            db = base / "trace.db"
            marker = base / "child-completed.txt"

            crashed = subprocess.run(
                [sys.executable, str(ROOT / "sqlite_crash_parent.py"), str(db), str(marker)],
                timeout=3, check=False,
            )
            self.assertEqual(crashed.returncode, 91)
            self.assertTrue(db.exists())

            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not marker.exists():
                time.sleep(0.02)
            self.assertTrue(marker.exists(), "child did not outlive coordinator")

            connection = sqlite3.connect(db)
            try:
                connection.execute("PRAGMA recursive_triggers=ON")
                self.assertEqual(connection.execute("PRAGMA recursive_triggers").fetchone()[0], 1)
                version = connection.execute("SELECT sqlite_version()").fetchone()[0]
                rows = connection.execute(
                    "SELECT event_sequence,event_id,event_type,action_id,payload FROM events ORDER BY event_sequence"
                ).fetchall()
                self.assertEqual(len(rows), 1)
                self.assertEqual(rows[0][0], 1)
                self.assertEqual(rows[0][1], "evt-dispatch-1")
                self.assertEqual(rows[0][2], "ActionDispatchRequested")
                self.assertEqual(rows[0][3], "action-1")
                self.assertNotIn("ActionDispatchResult", [r[2] for r in rows])

                # Same connection: append-only triggers and REPLACE protection.
                with self.assertRaises(sqlite3.DatabaseError):
                    connection.execute("UPDATE events SET event_type='Changed' WHERE event_id='evt-dispatch-1'")
                connection.rollback()
                with self.assertRaises(sqlite3.DatabaseError):
                    connection.execute("DELETE FROM events WHERE event_id='evt-dispatch-1'")
                connection.rollback()
                with self.assertRaises(sqlite3.DatabaseError):
                    connection.execute(
                        """INSERT OR REPLACE INTO events (
                           event_id,event_type,schema_version,occurred_at,recorded_at,
                           source_kind,source_id,correlation_id,action_id,payload
                        ) VALUES (?,?,?,?,?,?,?,?,?,?)""",
                        ("evt-dispatch-1","Replaced",1,"t","t","system","test","c","action-1",'{}'),
                    )
                connection.rollback()
                with self.assertRaises(sqlite3.IntegrityError):
                    connection.execute(
                        """INSERT INTO events (
                           event_id,event_type,schema_version,occurred_at,recorded_at,
                           source_kind,source_id,correlation_id,action_id,payload
                        ) VALUES (?,?,?,?,?,?,?,?,?,?)""",
                        ("evt-dispatch-1","Duplicate",1,"t","t","system","test","c","action-1",'{}'),
                    )
                connection.rollback()

                retained = connection.execute(
                    "SELECT event_type,action_id FROM events WHERE event_id='evt-dispatch-1'"
                ).fetchone()
                self.assertEqual(retained, ("ActionDispatchRequested", "action-1"))
                print(f"SQLite {version}: durable dispatch intent retained; result absent; append-only/REPLACE protections passed")
            finally:
                connection.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
