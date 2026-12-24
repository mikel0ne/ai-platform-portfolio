#!/usr/bin/env python3
"""Builds the page where a person reads whole traces and writes down what is wrong, before anybody names the categories.

Error analysis starts here: read about a hundred varied traces, say pass or fail, and note the first thing that went wrong in
your own words. The page offers no categories, because a list decides beforehand what can be found. They come afterwards, from
grouping the notes. It mixes both applications, every path a turn can take, and turns that broke a code check with others that did not.

  python scripts/eval/generations_export.py --env-file <main checkout>/infra/.env.local
  python scripts/eval/trace_review.py            # out/trace-review.html

The page holds real conversations: it stays in out/, which git ignores.
"""
import argparse
import hashlib
import json
import re
import sys
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from evalkit import checks, load  # noqa: E402

PAGE = HERE / "evalkit/trace_review.html"
ROLES = {"router": "Router", "verifier": "Verificador", "ticket": "Redactor de incidencias", "grade": "Evaluador de fragmentos", "multiquery": "Reformulador",
         "rewrite": "Reescritura de la búsqueda", "answer": "Respuesta", "responder": "Responder", None: "Otra llamada"}


def traces_of(generations):
    """The calls of each turn in order, without the runs of the evaluations."""
    grouped = defaultdict(list)
    for g in generations:
        if g["environment"] != "sdk-experiment":
            grouped[g["traceId"]].append(g)
    traces = []
    for trace_id, calls in grouped.items():
        steps, broken = [], False
        for g in sorted(calls, key=lambda g: g["time"]):
            output = checks.from_generation(g["input"] or "", g["output"])
            broken = broken or bool(output) and any(checks.evaluate(output).values())
            steps.append({"role": ROLES.get(output.subject if output else None, ROLES[None]), "model": g["model"], "input": g["input"] or "", "asked": customer_text(g["input"] or ""), "output": g["output"] or f"(sin respuesta) {g['status']}"})
        traces.append({"id": trace_id, "app": calls[0]["app"], "time": calls[0]["time"][:16].replace("T", " "), "steps": steps, "stratum": (calls[0]["app"], tuple(s["role"] for s in steps), broken)})
    return traces


def customer_text(prompt):
    """What changes from turn to turn: the last user message, without the instructions that go before it."""
    said = prompt.rpartition("UserMessage {")[2] or prompt
    return said.partition('text = "')[2].rpartition('"')[0] or said


def question_of(trace):
    """What the person wrote, word for word: the prompts carry it after a label."""
    for step in trace["steps"]:
        said = re.search(r"(?:MENSAJE (?:ACTUAL )?DEL USUARIO|Pregunta):\s*(.+?)(?=\s*(?:\n\s*\n|\nYou must answer|\nRespuesta:|\Z))", step["asked"], re.S)
        if said:
            return said[1].strip()
    return trace["steps"][0]["asked"].strip()


def pick(traces, size):
    """One of each kind in turns, so the common path does not fill the sample."""
    strata = defaultdict(list)
    for t in sorted(traces, key=lambda t: hashlib.sha256(t["id"].encode()).hexdigest()):
        strata[t["stratum"]].append(t)
    chosen, seen = [], set()
    while len(chosen) < size and any(strata.values()):
        for bucket in strata.values():
            while bucket:
                t = bucket.pop()
                text = t["steps"][-1]["input"][-400:] + t["steps"][-1]["output"]
                if text not in seen:
                    seen.add(text)
                    chosen.append({k: v for k, v in t.items() if k != "stratum"})
                    break
    return sorted(chosen[:size], key=lambda t: hashlib.sha256(t["id"].encode()).hexdigest())


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--traces", type=Path, default=HERE / "out/generations.json")
    parser.add_argument("--size", type=int, default=100)
    parser.add_argument("--out", type=Path, default=HERE / "out/trace-review.html")
    args = parser.parse_args()
    if not args.traces.is_file():
        sys.exit("No hay trazas exportadas: antes, generations_export.py")
    items = pick(traces_of(load.read_json(args.traces)), args.size)
    payload = json.dumps(items, ensure_ascii=False).replace("</", "<\\/").replace("<!--", "<\\u0021--")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(PAGE.read_text(encoding="utf-8").replace("/*ITEMS*/null", payload, 1), encoding="utf-8")
    print(f"{args.out}: {len(items)} trazas")


if __name__ == "__main__":
    main()
