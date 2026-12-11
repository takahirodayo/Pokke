"""Coordinator process that intentionally crashes after dispatching a child."""
from __future__ import annotations

import json
import pathlib
import subprocess
import sys

root = pathlib.Path(__file__).resolve().parent
event_log = pathlib.Path(sys.argv[1])
marker = pathlib.Path(sys.argv[2])
action_id = "action-crash-window-001"
process_run_id = "process-run-crash-window-001"

# Persist intent before dispatch, as required by the design.
event_log.write_text(json.dumps([{
    "event_type": "ActionDispatchRequested",
    "action_id": action_id,
    "process_run_id": process_run_id,
}], indent=2), encoding="utf-8")

subprocess.Popen(
    [sys.executable, str(root / "dispatch_crash_child.py"), str(marker)],
    stdin=subprocess.DEVNULL,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
# Simulate coordinator crash after external dispatch but before recording result.
# Exit code 91 is a deliberate crash marker, not a runtime result.
import os
os._exit(91)
