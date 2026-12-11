"""Child process that outlives the coordinator in the SQLite crash-window probe."""
from __future__ import annotations

import pathlib
import sys
import time

time.sleep(0.35)
pathlib.Path(sys.argv[1]).write_text("child completed", encoding="utf-8")
