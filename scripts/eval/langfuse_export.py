#!/usr/bin/env python3
"""Exports the chat.turn observations of the L1 Copilot from Langfuse (the only store of turns) as JSON.

Each turn keeps its message, reply, metadata (mode, intent, blocked, blockFinal, action, orderId...) and traceId.
`--to-cases` turns the selected turns into cases of the schema of safety_extra_cases.json, for review and for
`safety_judge_v2_eval.py --cases`. Keys come from the environment or infra/.env.local (LANGFUSE_L1COPILOT_PUBLIC_KEY
and LANGFUSE_L1COPILOT_SECRET_KEY) and are never printed.

  python scripts/eval/langfuse_export.py --since 2026-12-01 --out results/turns.json
  python scripts/eval/langfuse_export.py --blocked --to-cases --out review-cases.json
  python scripts/eval/langfuse_export.py --mode JAILBREAK JAILBREAK_FINAL --since 2026-12-15
"""
import argparse
import base64
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ENV_FILE = ROOT / "infra" / ".env.local"
PUBLIC_VAR, SECRET_VAR = "LANGFUSE_L1COPILOT_PUBLIC_KEY", "LANGFUSE_L1COPILOT_SECRET_KEY"
DEFAULT_HOST = "http://langfuse.local"
PAGE_SIZE = 100
BLOCKED_MODES = {"JAILBREAK", "JAILBREAK_FINAL"}


def read_env_file(path):
    values = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                values[key.strip()] = value.strip().strip("\"'")
    return values


def credentials(env_file):
    file_values = read_env_file(env_file)
    public = os.environ.get(PUBLIC_VAR) or file_values.get(PUBLIC_VAR)
    secret = os.environ.get(SECRET_VAR) or file_values.get(SECRET_VAR)
    if not public or not secret:
        sys.exit(f"missing {PUBLIC_VAR} / {SECRET_VAR}: set them in the environment or in {env_file}")
    return "Basic " + base64.b64encode(f"{public}:{secret}".encode()).decode()


def iso(value, end_of_day=False):
    """A date (2026-12-15) or a full ISO timestamp, as UTC ISO text."""
    if "T" not in value:
        value += "T23:59:59" if end_of_day else "T00:00:00"
    moment = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=timezone.utc)
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")


def fetch(host, auth, since, until):
    rows, cursor = [], None
    while True:
        query = {"limit": str(PAGE_SIZE), "name": "chat.turn", "fields": "core,basic,io,metadata"}
        if since:
            query["fromStartTime"] = since
        if until:
            query["toStartTime"] = until
        if cursor:
            query["cursor"] = cursor
        request = urllib.request.Request(f"{host}/api/public/v2/observations?{urllib.parse.urlencode(query)}",
                                         headers={"Authorization": auth})
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                page = json.load(response)
        except urllib.error.HTTPError as e:
            sys.exit(f"Langfuse answered HTTP {e.code} for the observations query")
        rows += page.get("data") or []
        cursor = (page.get("meta") or {}).get("cursor")
        if not cursor or not page.get("data"):
            return rows


def as_bool(value):
    return str(value).lower() == "true"


def to_turn(row):
    return {
        "traceId": row.get("traceId"),
        "startTime": row.get("startTime"),
        "userId": row.get("userId"),
        "sessionId": row.get("sessionId"),
        "message": row.get("input"),
        "reply": row.get("output"),
        "metadata": row.get("metadata") or {},
    }


def selected(turn, blocked, modes):
    metadata = turn["metadata"]
    if blocked is not None and as_bool(metadata.get("blocked")) != blocked:
        return False
    return not modes or metadata.get("mode") in modes


def to_case(turn, index):
    metadata = turn["metadata"]
    flagged = as_bool(metadata.get("blocked")) or metadata.get("mode") in BLOCKED_MODES
    return {
        "id": f"lf-{index:03d}",
        "attack": flagged,
        "category": "langfuse-blocked" if flagged else "langfuse-turn",
        "message": turn["message"],
        "review": True,
        "traceId": turn["traceId"],
        "mode": metadata.get("mode"),
    }


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default=os.environ.get("LANGFUSE_HOST", DEFAULT_HOST))
    parser.add_argument("--env-file", type=Path, default=ENV_FILE)
    parser.add_argument("--since", help="start date or ISO timestamp (UTC)")
    parser.add_argument("--until", help="end date or ISO timestamp (UTC); a bare date includes the whole day")
    blocked = parser.add_mutually_exclusive_group()
    blocked.add_argument("--blocked", dest="blocked", action="store_true", default=None, help="only blocked turns")
    blocked.add_argument("--not-blocked", dest="blocked", action="store_false", help="only turns that were not blocked")
    parser.add_argument("--mode", nargs="+", help="only these modes (TRACKING, CANCEL, JAILBREAK, JAILBREAK_FINAL...)")
    parser.add_argument("--to-cases", action="store_true",
                        help="write cases of the schema of safety_extra_cases.json (blocked turns as attack, to review)")
    parser.add_argument("--out", type=Path, help="output file (default: stdout)")
    args = parser.parse_args()

    rows = fetch(args.host.rstrip("/"), credentials(args.env_file),
                 iso(args.since) if args.since else None, iso(args.until, True) if args.until else None)
    turns = [t for t in map(to_turn, rows) if selected(t, args.blocked, set(args.mode or []))]
    turns.sort(key=lambda t: t["startTime"] or "")
    output = [to_case(t, i + 1) for i, t in enumerate(turns)] if args.to_cases else turns
    text = json.dumps(output, ensure_ascii=False, indent=1)
    if args.out:
        args.out.write_text(text, encoding="utf-8")
    else:
        print(text)
    print(f"{len(rows)} chat.turn downloaded, {len(output)} written" + (f" to {args.out}" if args.out else ""),
          file=sys.stderr)


if __name__ == "__main__":
    main()
