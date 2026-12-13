"""Shared handling of the temporal walker's structured CLI replies."""

import json
import subprocess
import sys
from pathlib import Path

BLOCKED = 4


class Refusal(RuntimeError):
    """An explicit refusal stops the run, including automatic retries."""


def structured_output(proc: subprocess.CompletedProcess, log: Path) -> dict:
    """Keep the raw reply and accept data only from a successful call."""
    try:
        envelope = json.loads(proc.stdout)
    except json.JSONDecodeError:
        envelope = None
    refused = isinstance(envelope, dict) and envelope.get("stop_reason") == "refusal"
    try:
        log.write_text(proc.stdout)
    except OSError as e:
        if refused:
            raise Refusal(f"CLI refusal. Could not save {log}: {e}") from e
        raise

    if refused:
        raise Refusal(f"CLI refusal recorded in {log}")
    if proc.returncode:
        raise RuntimeError(f"claude exit={proc.returncode} stderr={(proc.stderr or '')[:500]}")
    if not isinstance(envelope, dict):
        raise RuntimeError("Expected a JSON object from the CLI")
    subtype = envelope.get("subtype", "success")
    if envelope.get("is_error") or subtype != "success":
        raise RuntimeError(f"claude error ({subtype}): {str(envelope.get('result', ''))[:500]}")
    result = envelope.get("structured_output")
    if not isinstance(result, dict):
        raise RuntimeError("Missing structured output")
    return result


def stop_if_blocked(state: Path, refusal: Refusal | None = None) -> None:
    """Keep refusal details beside the checkpoint so a resume cannot replay the call."""
    marker = state.with_suffix(".blocked")
    if refusal is not None:
        print(f"BLOCKED: {refusal}", file=sys.stderr)
        try:
            marker.write_text(f"{refusal}\n")
        except OSError as e:
            print(f"Could not save {marker}: {e}. Do not resume this run.", file=sys.stderr)
    elif not marker.exists():
        return
    else:
        print(f"BLOCKED: see {marker} for the previous refusal.", file=sys.stderr)
    sys.exit(BLOCKED)
