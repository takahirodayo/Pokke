"""Deterministic child process used only by the THR-0006 experiment harness."""
from __future__ import annotations

import argparse
import json
import sys
import time


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("role")
    parser.add_argument("--fault", choices=("nonzero", "malformed", "duplicate", "slow"))
    args = parser.parse_args()
    payload = json.load(sys.stdin)

    if args.fault == "nonzero":
        print("intentional Fake Runtime failure", file=sys.stderr)
        return 7
    if args.fault == "malformed":
        print("{this-is-not-json")
        return 0
    if args.fault == "duplicate":
        response = {
            "role": args.role, "input": payload,
            "output": f"{args.role} response", "status": "ok",
        }
        print(json.dumps(response, ensure_ascii=False))
        print(json.dumps(response, ensure_ascii=False))
        return 0

    time.sleep(0.5 if args.fault == "slow" else 0.08)
    response = {
        "role": args.role,
        "input": payload,
        "output": f"{args.role} response",
        "status": "ok",
    }
    print(json.dumps(response, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
