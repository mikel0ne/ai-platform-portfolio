#!/usr/bin/env python3
"""What each measurement cost, per model and role, from the calls Langfuse recorded. Calls no model and writes nothing to Langfuse.

Tokens are those the provider billed: the thinking ones, which Gemini adds only to the total, count as output. Prices are the
ones Langfuse knows, plus PRICES for the models it does not. Failed calls and cache hits are left out. The vectors of the search
and the reranker are not traced, so they are not here. Keys come from the environment or infra/.env.local and are never printed.

  python scripts/eval/measured_cost.py --since 2026-12-25
  python scripts/eval/measured_cost.py --since 2026-12-25 --environment k8s         # the deployed apps instead of the evaluations
"""
import argparse
import os
import sys
import urllib.parse
from collections import defaultdict
from pathlib import Path

import langfuse_export
from langfuse_push import KEYS, Langfuse

# Dollars per token, input and output. https://developers.cloudflare.com/workers-ai/platform/pricing/
PRICES = {"clef-2": (0.24e-6, 0.0)}
ENVIRONMENTS = ("sdk-experiment", "conversation-eval")


def generations(client, environment, since, until):
    query = {"limit": 100, "type": "GENERATION", "environment": environment, "fields": "core,basic,model,usage,metadata", "fromStartTime": since}
    if until:
        query["toStartTime"] = until
    rows, cursor = [], None
    while True:
        page = client.call("GET", "/v2/observations?" + urllib.parse.urlencode({**query, **({"cursor": cursor} if cursor else {})}))
        rows += page["data"]
        cursor = page["meta"].get("cursor")
        if not cursor or not page["data"]:
            return rows


def price(row):
    known = tuple(float(row[k]) if row.get(k) else None for k in ("inputPrice", "outputPrice"))
    return known if None not in known else PRICES.get(row["model"])


def summary(rows):
    """[{run, model, role, calls, input, output, cost}], cost None when nobody knows the price of the model."""
    groups = defaultdict(lambda: {"calls": 0, "input": 0, "output": 0, "cost": 0.0})
    for row in rows:
        usage, meta = row.get("usageDetails") or {}, row.get("metadata") or {}
        if row.get("level") == "ERROR" or meta.get("cache") == "HIT" or not usage.get("total"):
            continue
        g = groups[meta.get("attributes.langfuse.experiment.name") or row["environment"], row["model"], meta.get("role") or "?"]
        output, prices = usage["total"] - usage.get("input", 0), price(row)
        g["calls"] += 1
        g["input"] += usage.get("input", 0)
        g["output"] += output
        g["cost"] = None if prices is None or g["cost"] is None else g["cost"] + usage.get("input", 0) * prices[0] + output * prices[1]
    return [{"run": run, "model": model, "role": role, **g} for (run, model, role), g in sorted(groups.items())]


def table(rows):
    lines = ["| Medición | Modelo | Papel | Llamadas | Tokens por llamada (entrada / salida) | $ por 1000 llamadas | $ en total |", "|---|---|---|---|---|---|---|"]
    for r in rows:
        cost = ("sin precio", "sin precio") if r["cost"] is None else (f"{1000 * r['cost'] / r['calls']:.3f}", f"{r['cost']:.4f}")
        lines.append(f"| {r['run']} | {r['model']} | {r['role']} | {r['calls']} | {r['input'] / r['calls']:.0f} / {r['output'] / r['calls']:.0f} | {cost[0]} | {cost[1]} |")
    return "\n".join(lines)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--since", required=True, help="date or ISO timestamp (UTC)")
    parser.add_argument("--until", help="date or ISO timestamp (UTC); a bare date includes the whole day")
    parser.add_argument("--environment", nargs="+", default=ENVIRONMENTS)
    parser.add_argument("--host", default=os.environ.get("LANGFUSE_HOST", langfuse_export.DEFAULT_HOST))
    parser.add_argument("--env-file", type=Path, default=langfuse_export.ENV_FILE)
    args = parser.parse_args()
    since, until = langfuse_export.iso(args.since), args.until and langfuse_export.iso(args.until, True)
    for app, key in KEYS.items():
        langfuse_export.PUBLIC_VAR, langfuse_export.SECRET_VAR = (f"LANGFUSE_{key}_{kind}_KEY" for kind in ("PUBLIC", "SECRET"))
        client = Langfuse(args.host.rstrip("/"), langfuse_export.credentials(args.env_file))
        rows = summary([row for environment in args.environment for row in generations(client, environment, since, until)])
        print(f"\n{app}\n\n{table(rows) if rows else 'Sin llamadas a modelos en esas fechas.'}")


if __name__ == "__main__":
    main()
