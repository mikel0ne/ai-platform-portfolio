#!/usr/bin/env python3
"""Sends the saved results to Langfuse as experiments, to query and chart them there. Calls no model.

Each measured configuration is an experiment over the dataset of its component, each case a trace, and each verdict a score:
`eval_correct` (100 or 0, so an average reads as a percentage), `eval_failure` (the kind of failure, or "ninguno") and, for
the answers of AutoOps, one `rag_*` score per stage. Ids derive from the run and the case: sending twice changes nothing.
Only writes with --send. Keys come from the environment or infra/.env.local and are never printed.

  python scripts/eval/langfuse_push.py                       # what would be sent
  python scripts/eval/langfuse_push.py --send                # the deployed configuration and the RAG versions
  python scripts/eval/langfuse_push.py --send --all --suite router safety
"""
import argparse
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

import langfuse_export
from evalkit import build, load, overview

HERE = Path(__file__).resolve().parent
NAMESPACE = uuid.uuid5(uuid.NAMESPACE_URL, "https://github.com/mikel0ne/ai-platform-portfolio/evals")
KEYS = {"l1-copilot": "L1COPILOT", "autoops": "AUTOOPS"}
APP_OF = {"autoops": "autoops", "autoops-coverage": "autoops", "rag": "autoops"}
TYPOLOGY = {"router": overview.router_typology, "forged": lambda c: "attack", "safety": overview.safety_typology, "verifier": overview.verifier_typology,
            "verifier-blind": overview.verifier_typology, "verifier-hard": overview.verifier_typology, "verifier-21": overview.verifier_typology}
BATCH = 50


def digest(*parts):
    return hashlib.sha256("|".join(parts).encode()).hexdigest()


def suite_records(suites, everything, only):
    for s in suites:
        if only and s["id"] not in only:
            continue
        for r in s["runs"]:
            if not everything and not r.get("app"):
                continue
            for c in s["cases"]:
                cell = r["rows"].get(c["id"])
                if cell:
                    typology = TYPOLOGY[s["id"]](c) if s["id"] in TYPOLOGY else c["group"]
                    yield {"app": APP_OF.get(s["id"], "l1-copilot"), "component": s["id"], "run": f"{r['model']}, {r['variant']}", "date": r["date"], "model": r["model"],
                           "case": c["id"], "category": c["category"], "tags": [typology, c["group"], "holdout" if c["heldout"] else "desarrollo"],
                           "input": c["message"], "expected": c["expected"], "output": str(cell["got"]), "ms": cell["ms"] or 0,
                           "fail": cell["fail"], "severe": cell["fail"] in load.CRITICAL, "stages": {}}


def rag_records(answers, only):
    if only and "rag" not in only:
        return
    labels = {a["id"]: a["label"] for a in answers["arms"]}
    for r in answers["runs"]:
        for row in r["rows"]:
            yield {"app": "autoops", "component": f"rag-{r['set']}", "run": f"{labels[r['arm']]}, {r['model']}", "date": r["date"], "model": r["model"], "case": row["query"],
                   "category": row["category"], "tags": [overview.rag_typology(row), "con respuesta" if row["answerable"] else "sin respuesta", r["arm"]], "input": row["query"],
                   "expected": row["source"] or "abstenerse", "output": row["answer"], "ms": row["ms"], "fail": row["fail"], "severe": row["fail"] in answers["critical"],
                   "stages": {f"rag_{k}": v for k, v in row["stages"].items() if v is not None}}


def scores_of(record, trace_id):
    comment = record["fail"] and f"{record['fail']}{' (grave)' if record['severe'] else ''}: se esperaba {record['expected']}"
    values = [("eval_correct", 0 if record["fail"] else 100, "NUMERIC", comment), ("eval_failure", record["fail"] or "ninguno", "CATEGORICAL", None),
              *((name, 100 if passed else 0, "NUMERIC", None) for name, passed in record["stages"].items())]
    return [{"id": str(uuid.uuid5(NAMESPACE, f"{trace_id}|{name}")), "traceId": trace_id, "name": name, "value": value, "dataType": kind,
             "environment": "sdk-experiment", **({"comment": comment} if comment else {})} for name, value, kind, comment in values]


def attribute(key, value):
    return {"key": key, "value": {"arrayValue": {"values": [{"stringValue": v} for v in value]}} if isinstance(value, list) else {"stringValue": str(value)}}


def span_of(record, position, dataset):
    """Root span of a case. Noon of the day it was measured, so a chart over time shows when, not when it was sent."""
    trace_id = digest("trace", record["component"], record["run"], record["date"] or "", record["case"])[:32]
    span_id = digest("span", trace_id)[:16]
    start = int(datetime.fromisoformat(f"{record['date'] or '2026-12-18'}T12:00:00+00:00").timestamp()) * 10**9 + position * 10**6
    run_name = f"{record['run']}, {record['date'] or 'sin fecha'}"
    name = f"eval.{record['component']}/{record['category']}"
    attributes = {
        "langfuse.trace.name": name, "langfuse.trace.tags": record["tags"], "langfuse.environment": "sdk-experiment", "langfuse.version": record["model"],
        "langfuse.observation.type": "chain", "langfuse.observation.input": record["input"], "langfuse.observation.output": record["output"],
        "langfuse.trace.metadata.failure": record["fail"] or "ninguno", "langfuse.trace.metadata.category": record["category"],
        "langfuse.experiment.id": digest_experiment(dataset, run_name), "langfuse.experiment.name": run_name, "langfuse.experiment.dataset.id": dataset["id"],
        "langfuse.experiment.item.id": item_id(record), "langfuse.experiment.item.expected_output": json.dumps(record["expected"], ensure_ascii=False),
        "langfuse.experiment.item.root_observation_id": span_id}
    return trace_id, {"traceId": trace_id, "spanId": span_id, "name": name, "kind": 1, "startTimeUnixNano": str(start), "endTimeUnixNano": str(start + int(record["ms"]) * 10**6),
                      "attributes": [attribute(k, v) for k, v in attributes.items()]}


def item_id(record):
    return digest("item", record["component"], record["case"])[:32]


def digest_experiment(dataset, run_name):
    """Same derivation as the official SDK and LangfuseExperiment.java."""
    text = json.dumps(["langfuse-experiment-v1", dataset["projectId"], dataset["id"], run_name], ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(text.encode()).hexdigest()[:16]


class Langfuse:
    def __init__(self, host, authorization):
        self.host, self.authorization = host, authorization

    def call(self, method, path, body=None, attempts=5):
        headers = {"Authorization": self.authorization, "Content-Type": "application/json", "x-langfuse-ingestion-version": "4"}
        for attempt in range(1, attempts + 1):
            request = urllib.request.Request(f"{self.host}/api/public{path}", None if body is None else json.dumps(body).encode(), headers, method=method)
            try:
                with urllib.request.urlopen(request, timeout=60) as response:
                    text = response.read()
                    return json.loads(text) if text.strip() else {}
            except urllib.error.HTTPError as error:
                if error.code == 404 and method == "GET":
                    return None
                if error.code not in (429, 500, 502, 503) or attempt == attempts:
                    sys.exit(f"Langfuse {method} {path}: {error.code} {error.read().decode(errors='replace')[:300]}")
            time.sleep(3 * attempt)

    def dataset(self, name):
        found = self.call("GET", f"/v2/datasets/{urllib.parse.quote(name, safe='')}")
        return found or self.call("POST", "/v2/datasets", {"name": name, "description": "Casos de scripts/eval, enviados por langfuse_push.py"})


def sent_spans(client, spans):
    """Ids already stored: Langfuse overwrites a repeated score, but keeps both copies of a repeated span."""
    first, last = (datetime.fromtimestamp(int(edge(s["startTimeUnixNano"] for s in spans)) // 10**9 + shift, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ") for edge, shift in ((min, -1), (max, 60)))
    path, cursor, found = f"/v2/observations?limit=100&environment=sdk-experiment&fromStartTime={first}&toStartTime={last}", None, set()
    while True:
        page = client.call("GET", path + (f"&cursor={urllib.parse.quote(cursor)}" if cursor else ""))
        found |= {o["id"] for o in page["data"]}
        cursor = page["meta"].get("cursor")
        if not cursor:
            return found


def send(client, records):
    datasets, items = {}, {}
    for record in records:
        name = f"eval-{record['component']}"
        datasets.setdefault(name, None)
        items[item_id(record)] = {"datasetName": name, "id": item_id(record), "input": record["input"], "expectedOutput": record["expected"], "metadata": {"category": record["category"]}}
    for name in datasets:
        datasets[name] = client.dataset(name)
    for item in items.values():
        client.call("POST", "/dataset-items", item)
    built = [(record, *span_of(record, position, datasets[f"eval-{record['component']}"])) for position, record in enumerate(records)]
    stored = sent_spans(client, [span for _, _, span in built])
    for start in range(0, len(records), BATCH):
        spans, events = [], []
        for record, trace_id, span in built[start:start + BATCH]:
            if span["spanId"] not in stored:
                spans.append(span)
            now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")
            events += [{"id": body["id"], "type": "score-create", "timestamp": now, "body": body} for body in scores_of(record, trace_id)]
        if spans:
            client.call("POST", "/otel/v1/traces", {"resourceSpans": [{"resource": {"attributes": [attribute("service.name", "eval-report")]}, "scopeSpans": [{"scope": {"name": "langfuse_push"}, "spans": spans}]}]})
        rejected = client.call("POST", "/ingestion", {"batch": events}).get("errors")
        if rejected:
            sys.exit(f"Langfuse rechaza {len(rejected)} puntuaciones: {str(rejected[0])[:300]}")
        print(f"  {min(start + BATCH, len(records))} de {len(records)}", flush=True)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--send", action="store_true", help="write to Langfuse; without it, only counts")
    parser.add_argument("--all", action="store_true", help="every measured configuration, not only the deployed one")
    parser.add_argument("--suite", nargs="+", help="only these components (router, safety, verifier, autoops, rag...)")
    parser.add_argument("--host", default=os.environ.get("LANGFUSE_HOST", langfuse_export.DEFAULT_HOST))
    parser.add_argument("--env-file", type=Path, default=langfuse_export.ENV_FILE)
    args = parser.parse_args()
    data = build.build(HERE / "results")
    records = [*suite_records(data["suites"], args.all, args.suite), *rag_records(data["rag"], args.suite)]
    for app in KEYS:
        mine = [r for r in records if r["app"] == app]
        runs = sorted({(r["component"], r["run"]) for r in mine})
        print(f"{app}: {len(mine)} casos de {len(runs)} mediciones")
        for component, run in runs:
            print(f"  {component}: {run}")
        if args.send and mine:
            langfuse_export.PUBLIC_VAR, langfuse_export.SECRET_VAR = (f"LANGFUSE_{KEYS[app]}_{kind}_KEY" for kind in ("PUBLIC", "SECRET"))
            send(Langfuse(args.host, langfuse_export.credentials(args.env_file)), mine)


if __name__ == "__main__":
    main()
