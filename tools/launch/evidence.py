#!/usr/bin/env python3
"""The evidence ledger the v1.0.0 launch gate reads for claims it cannot measure here.

Most of the Go/No-Go checklist is executable on this host. Three things are not: a
48-hour battery soak on a physical handset, the same clocked on three OEMs' phones, and
a legal sign-off from a person. A gate that simply trusts a sentence in a document for
those is not a gate, so they are recorded in one machine-readable ledger, with the date,
the commit, the artifact paths and the numbers, and the gate checks the record against
the threshold it was written for. No record means NOT_RUN, which is a No-Go — an
absence is not a pass.

Schema (docs/release/evidence-ledger.json):

    {
      "schema": 1,
      "records": [
        {
          "gate": "SLA-BATTERY",
          "status": "measured",              # measured | failed | withdrawn
          "recorded_at": "2026-12-20",       # ISO date
          "commit": "<git sha the evidence was taken on>",
          "summary": "one line a reviewer can read",
          "evidence": ["path or url", ...],  # at least one
          "metrics": { ... }                 # the numbers the gate checks
        }
      ]
    }

Usage as a library: `load`, `latest`, `validate`. Usage as a tool:

    python3 tools/launch/evidence.py --check
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_LEDGER = ROOT / "docs" / "release" / "evidence-ledger.json"
REQUIRED = ("gate", "status", "recorded_at", "commit", "summary", "evidence", "metrics")
STATUSES = ("measured", "failed", "withdrawn")


class EvidenceError(RuntimeError):
    """The ledger does not parse or a record is malformed."""


@dataclass
class Record:
    gate: str
    status: str
    recorded_at: str
    commit: str
    summary: str
    evidence: list[str]
    metrics: dict

    @classmethod
    def from_dict(cls, raw: dict) -> "Record":
        missing = [key for key in REQUIRED if key not in raw]
        if missing:
            raise EvidenceError(f"evidence record missing {', '.join(missing)}: {raw!r}")
        status = str(raw["status"])
        if status not in STATUSES:
            raise EvidenceError(f"unknown evidence status {status!r}")
        evidence = raw["evidence"]
        if not isinstance(evidence, list) or not evidence:
            raise EvidenceError("evidence must be a non-empty list of paths or urls")
        if not isinstance(raw["metrics"], dict):
            raise EvidenceError("metrics must be an object")
        recorded = str(raw["recorded_at"])
        try:
            date.fromisoformat(recorded[:10])
        except ValueError as exc:
            raise EvidenceError(f"recorded_at is not an ISO date: {recorded!r}") from exc
        return cls(
            gate=str(raw["gate"]),
            status=status,
            recorded_at=recorded,
            commit=str(raw["commit"]),
            summary=str(raw["summary"]),
            evidence=[str(item) for item in evidence],
            metrics=dict(raw["metrics"]),
        )


def load(path: Path = DEFAULT_LEDGER) -> list[Record]:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError as exc:
        raise EvidenceError(f"evidence ledger not found: {path}") from exc
    except json.JSONDecodeError as exc:
        raise EvidenceError(f"evidence ledger is not JSON: {exc}") from exc
    if not isinstance(raw, dict) or raw.get("schema") != 1 or not isinstance(raw.get("records"), list):
        raise EvidenceError("evidence ledger must be {schema: 1, records: [...]}")
    return [Record.from_dict(item) for item in raw["records"]]


def latest(records: list[Record], gate: str) -> Record | None:
    """The newest measured record for a gate, or None if none was measured.

    A `failed` or `withdrawn` record is not silently skipped into a pass: if the newest
    record for the gate is one of those, it is returned so the caller can say why.
    """

    relevant = [r for r in records if r.gate == gate]
    if not relevant:
        return None
    relevant.sort(key=lambda r: (r.recorded_at, r.commit))
    return relevant[-1]


def validate(records: list[Record]) -> list[str]:
    """Problems in the ledger as a whole (empty list is the happy path)."""

    problems: list[str] = []
    seen: set[str] = set()
    for record in records:
        if not record.commit.strip():
            problems.append(f"{record.gate}: empty commit")
        if not record.summary.strip():
            problems.append(f"{record.gate}: empty summary")
        if record.evidence == [""]:
            problems.append(f"{record.gate}: empty evidence path")
        for item in record.evidence:
            path = Path(item)
            if path.is_absolute() and not path.exists():
                problems.append(f"{record.gate}: evidence path does not exist: {item}")
        key = f"{record.gate}:{record.recorded_at}:{record.commit}"
        if key in seen:
            problems.append(f"duplicate record {key}")
        seen.add(key)
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    parser.add_argument("--ledger", default=str(DEFAULT_LEDGER))
    parser.add_argument("--check", action="store_true", help="validate the ledger and print its records")
    args = parser.parse_args(argv)

    try:
        records = load(Path(args.ledger))
    except EvidenceError as exc:
        print(f"EVIDENCE LEDGER: FAIL — {exc}", file=sys.stderr)
        return 1

    problems = validate(records)
    for record in records:
        print(f"  {record.gate:<18} {record.status:<9} {record.recorded_at}  {record.summary}")
    if problems:
        for problem in problems:
            print(f"  problem: {problem}", file=sys.stderr)
        print("EVIDENCE LEDGER: FAIL", file=sys.stderr)
        return 1
    print(f"EVIDENCE LEDGER: PASS — {len(records)} record(s)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
