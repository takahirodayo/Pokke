"""Deterministic Fake Runtime coordinator helpers for THR-0006 phase 2.

This is an isolated experiment harness, not production Pokke code.
No automatic retry is performed. A lost response after dispatch is reported
as DispatchUnknown and must be reconciled rather than retried.
"""
from __future__ import annotations

import json
import pathlib
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Any

ROOT = pathlib.Path(__file__).resolve().parent
RUNTIME = ROOT / "fake_runtime.py"


class RuntimeFailure(RuntimeError):
    def __init__(self, kind: str, message: str, *, launch_count: int = 1,
                 returncode: int | None = None, stdout: str = "", stderr: str = ""):
        super().__init__(message)
        self.kind = kind
        self.launch_count = launch_count
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


@dataclass(frozen=True)
class RuntimeResult:
    response: dict[str, Any]
    started_at: float
    finished_at: float
    returncode: int
    stderr: str


def execute_runtime(role: str, payload: dict[str, Any], *, timeout: float = 2.0,
                    fault: str | None = None,
                    simulate_response_loss: bool = False) -> RuntimeResult:
    """Launch exactly one child process, capture it, validate one JSON response."""
    command = [sys.executable, str(RUNTIME), role]
    if fault:
        command.extend(["--fault", fault])

    started = time.monotonic()
    process = subprocess.Popen(
        command,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        cwd=ROOT,
    )
    try:
        stdout, stderr = process.communicate(
            json.dumps(payload, ensure_ascii=False), timeout=timeout
        )
    except subprocess.TimeoutExpired as exc:
        process.kill()
        stdout, stderr = process.communicate()
        raise RuntimeFailure(
            "timeout", f"{role} exceeded {timeout:.3f}s timeout",
            launch_count=1, returncode=process.returncode,
            stdout=stdout or "", stderr=stderr or "",
        ) from exc

    if process.returncode != 0:
        raise RuntimeFailure(
            "nonzero_exit", f"{role} exited with {process.returncode}",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        )

    # Simulates the crash window where dispatch happened but the response was
    # lost before the Coordinator could persist/observe it.
    if simulate_response_loss:
        raise RuntimeFailure(
            "dispatch_unknown",
            f"{role} completed but its response was deliberately withheld",
            launch_count=1, returncode=process.returncode,
            stderr=stderr,
        )

    lines = [line for line in stdout.splitlines() if line.strip()]
    if len(lines) > 1:
        raise RuntimeFailure(
            "duplicate_response", f"{role} emitted {len(lines)} JSON lines",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        )
    if len(lines) != 1:
        raise RuntimeFailure(
            "invalid_json", f"{role} emitted no JSON response",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        )
    try:
        response = json.loads(lines[0])
    except json.JSONDecodeError as exc:
        raise RuntimeFailure(
            "invalid_json", f"{role} emitted malformed JSON",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        ) from exc

    if not isinstance(response, dict):
        raise RuntimeFailure(
            "invalid_schema", f"{role} response must be a JSON object",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        )
    if (
        response.get("role") != role
        or response.get("input") != payload
        or response.get("status") != "ok"
        or not isinstance(response.get("output"), str)
    ):
        raise RuntimeFailure(
            "invalid_schema", f"{role} response did not match the expected schema/input",
            launch_count=1, returncode=process.returncode,
            stdout=stdout, stderr=stderr,
        )

    return RuntimeResult(
        response=response,
        started_at=started,
        finished_at=time.monotonic(),
        returncode=process.returncode,
        stderr=stderr,
    )


def execute_parallel(requests: list[tuple[str, dict[str, Any]]]) -> list[RuntimeResult]:
    """Launch multiple independent Fake Runtimes concurrently."""
    with ThreadPoolExecutor(max_workers=len(requests)) as executor:
        futures = [
            executor.submit(execute_runtime, role, payload)
            for role, payload in requests
        ]
        return [future.result() for future in futures]
