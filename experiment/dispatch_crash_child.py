"""Detached child used to reproduce the dispatch/result persistence crash window."""
from __future__ import annotations

import pathlib
import sys
import time

marker = pathlib.Path(sys.argv[1])
time.sleep(0.35)
marker.write_text("child completed after coordinator process exited", encoding="utf-8")
