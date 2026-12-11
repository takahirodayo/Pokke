"""Intentional negative control: prove GitHub Actions marks a child failure red.

This file is isolated to the THR-0006 negative-control experiment branch.
It must never be copied into production or main.
"""
import sys

print("NEGATIVE CONTROL: deliberate child-process failure (exit code 23)")
raise SystemExit(23)
