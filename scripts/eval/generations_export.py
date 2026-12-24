#!/usr/bin/env python3
"""Exports the model calls of both apps from the local Langfuse, for the code checks of eval_report.py --traces.

The file holds real conversations: it goes to out/, which git ignores. Keys come from the environment or
infra/.env.local (LANGFUSE_{L1COPILOT,AUTOOPS}_{PUBLIC,SECRET}_KEY) and are never printed.

  python scripts/eval/generations_export.py --env-file <main checkout>/infra/.env.local
"""
import argparse
import json
import os
import urllib.parse
import urllib.request
from pathlib import Path

import langfuse_export as lf

OUT = Path(__file__).resolve().parent / "out" / "generations.json"
APPS = {"L1 Copilot": "L1COPILOT", "AutoOps": "AUTOOPS"}


def slim(observation, app):
    metadata = observation.get("metadata") or {}
    return {"app": app, "time": observation["startTime"], "environment": observation.get("environment") or "default",
            "release": metadata.get("resourceAttributes.service.version"), "model": metadata.get("attributes.langfuse.observation.model.name") or "modelo sin nombre",
            "traceId": observation["traceId"], "status": (observation.get("statusMessage") or "")[:300],
            "input": observation.get("input"), "output": observation.get("output")}


def fetch_generations(host, auth, since=None):
    query = {"limit": lf.PAGE_SIZE, "type": "GENERATION", "fields": "core,basic,io,metadata"}
    if since:
        query["fromStartTime"] = lf.iso(since)
    while True:
        request = urllib.request.Request(f"{host}/api/public/v2/observations?{urllib.parse.urlencode(query)}", headers={"Authorization": auth})
        with urllib.request.urlopen(request, timeout=60) as response:
            page = json.load(response)
        yield from page["data"]
        query["cursor"] = (page.get("meta") or {}).get("cursor")
        if not query["cursor"] or not page["data"]:
            return


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env-file", type=Path, default=lf.ENV_FILE)
    parser.add_argument("--host", default=os.environ.get("LANGFUSE_HOST", lf.DEFAULT_HOST))
    parser.add_argument("--since", help="date or ISO timestamp")
    parser.add_argument("--out", type=Path, default=OUT)
    args = parser.parse_args()
    generations = []
    for app, prefix in APPS.items():
        lf.PUBLIC_VAR, lf.SECRET_VAR = f"LANGFUSE_{prefix}_PUBLIC_KEY", f"LANGFUSE_{prefix}_SECRET_KEY"
        found = [slim(o, app) for o in fetch_generations(args.host, lf.credentials(args.env_file), args.since)]
        print(f"{app}: {len(found)} llamadas")
        generations += found
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(generations, ensure_ascii=False), encoding="utf-8")
    print(args.out)


if __name__ == "__main__":
    main()
