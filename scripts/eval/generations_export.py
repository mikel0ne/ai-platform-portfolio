#!/usr/bin/env python3
"""Exports the model calls of both apps from the local Langfuse, for the code checks of eval_report.py --traces.

The file holds real conversations: it goes to out/, which git ignores. Keys come from the environment or
infra/.env.local (LANGFUSE_{L1COPILOT,AUTOOPS}_{PUBLIC,SECRET}_KEY) and are never printed.

  python scripts/eval/generations_export.py --env-file <main checkout>/infra/.env.local

It also writes results/latency-live.json: how long the calls of the cluster took, by model and role, with no text.
"""
import argparse
import json
import os
import urllib.parse
import urllib.request
from collections import defaultdict
from datetime import datetime
from pathlib import Path

import langfuse_export as lf
from evalkit import checks, stats

OUT = Path(__file__).resolve().parent / "out" / "generations.json"
APPS = {"L1 Copilot": "L1COPILOT", "AutoOps": "AUTOOPS"}


def elapsed(observation):
    if not observation.get("endTime"):
        return None
    start, end = (datetime.fromisoformat(observation[k].replace("Z", "+00:00")) for k in ("startTime", "endTime"))
    return round((end - start).total_seconds() * 1000)


def latencies(generations):
    """{"app|role|model": {n, p50, p95}} of the calls the cluster answered."""
    groups = defaultdict(list)
    for g in generations:
        output = checks.from_generation(g["input"] or "", g["output"]) if g["environment"] == "k8s" and g["output"] is not None else None
        if output and g["ms"]:
            groups[f"{g['app']}|{output.subject}|{g['model']}"].append(g["ms"])
    return {k: {"n": len(v), "p50": stats.percentile(v, .5), "p95": stats.percentile(v, .95)} for k, v in sorted(groups.items()) if len(v) >= 5}


def slim(observation, app):
    metadata = observation.get("metadata") or {}
    return {"app": app, "time": observation["startTime"], "environment": observation.get("environment") or "default",
            "release": metadata.get("resourceAttributes.service.version"), "model": metadata.get("attributes.langfuse.observation.model.name") or "modelo sin nombre",
            "traceId": observation["traceId"], "ms": elapsed(observation), "status": (observation.get("statusMessage") or "")[:300],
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
    calls = latencies(generations)
    if calls:
        period = [min(g["time"] for g in generations)[:10], max(g["time"] for g in generations)[:10]]
        (OUT.parents[1] / "results/latency-live.json").write_text(json.dumps({"period": period, "calls": calls}, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(args.out)


if __name__ == "__main__":
    main()
