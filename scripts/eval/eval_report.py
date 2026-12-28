#!/usr/bin/env python3
"""Builds the evaluation report from the saved results: one HTML file, no server, no model calls.

  python scripts/eval/eval_report.py                                  # out/report.html
  python scripts/eval/generations_export.py && python scripts/eval/eval_report.py --traces out/generations.json
  python scripts/eval/eval_report.py --publish                        # docs/evals/index.html and the figures of the README
  python scripts/eval/eval_report.py --gate                           # exit 1 if the deployed configuration misses a threshold; a prompt changed since its measurement only warns
"""
import argparse
import json
import os
import sys
from datetime import datetime
from pathlib import Path

from evalkit import articles, build, figures, load, overview

HERE = Path(__file__).resolve().parent
DOCS = HERE.parents[1] / "docs"


def render(data):
    """`</` is escaped so no result text can close the script tag that carries the data."""
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace("</", "<\\/").replace("<!--", "<\\u0021--")
    kit = HERE / "evalkit"
    page = (kit / "template.html").read_text(encoding="utf-8").replace("/*CSS*/", (kit / "report.css").read_text(encoding="utf-8"), 1)
    page = page.replace("/*JS*/", "".join((kit / f"{name}.js").read_text(encoding="utf-8") for name in ("suites", "overview", "rag", "app")), 1)
    return page.replace("/*DATA*/null", payload, 1)


def limit_text(gate):
    return f"mínimo {gate['min']}" if "min" in gate else f"máximo {gate['max']}"


STATES = {"pass": "PASA ", "pending": "PENDIENTE DE VOLVER A MEDIR", "fail": "FALLA"}


def job_summary(gates):
    """What the run page of GitHub Actions shows, so that a green job cannot hide what is waiting for a measurement."""
    marks = {"fail": "❌ Falla", "pending": "⚠️ Pendiente de volver a medir", "pass": "✅ Pasa"}
    count = {state: sum(g["state"] == state for g in gates) for state in marks}
    lines = ["## Umbrales de las evaluaciones", "", f"{count['pass']} pasan, {count['pending']} pendientes de volver a medir, {count['fail']} fallan.", ""]
    if count["pending"]:
        lines += ["> [!WARNING]", "> Hay prompts que han cambiado desde su última medición. Sus cifras guardadas no son las de la configuración actual: ni pasan ni fallan.", ""]
    lines += ["| Estado | Umbral | Detalle |", "|---|---|---|"]
    lines += [f"| {marks[state]} | {g['title']} | {g['detail']} ({limit_text(g)}) |" for state in marks for g in gates if g["state"] == state]
    return "\n".join(lines) + "\n"


def report_gates(gates, environment=os.environ):
    """Exit code of the gate: only a failure stops the build."""
    if environment.get("GITHUB_ACTIONS") == "true":
        # One annotation per state: GitHub drops the ones after the tenth of a step.
        for state, level in (("fail", "error"), ("pending", "warning")):
            titles = [g["title"] for g in gates if g["state"] == state]
            if titles:
                print(f"::{level} title={STATES[state].capitalize()}::{'; '.join(titles)}")
    if environment.get("GITHUB_STEP_SUMMARY"):
        with open(environment["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(job_summary(gates))
    return int(any(g["state"] == "fail" for g in gates))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", type=Path, default=HERE / "results")
    parser.add_argument("--traces", type=Path, help="file of generations_export.py; the report then holds real conversations")
    parser.add_argument("--out", type=Path, default=HERE / "out" / "report.html")
    parser.add_argument("--publish", action="store_true", help="rewrite docs/evals and the figures of the README, without traces")
    parser.add_argument("--gate", action="store_true", help="only check the thresholds of gates.json")
    args = parser.parse_args()
    if args.publish and args.traces:
        parser.error("the published report cannot hold real conversations")
    data = build.build(args.results, load.read_json(args.traces) if args.traces else None)
    for g in data["gates"]:
        print(f"{STATES[g['state']]} {g['title']}: {g['detail']} ({limit_text(g)})")
    if args.gate:
        sys.exit(report_gates(data["gates"]))
    data["generated"] = datetime.now().strftime("%Y-%m-%d %H:%M")
    gaps = overview.unfilled(data["story"])
    if gaps:
        sys.exit(f"figures missing from the texts of the report: {', '.join(gaps)}")
    if args.publish:
        args.out = DOCS / "evals/index.html"
        articles.publish()
        for name, svg in figures.draw(data).items():
            (DOCS / "img" / name).write_text(svg, encoding="utf-8", newline="\n")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(render(data), encoding="utf-8", newline="\n")
    print(f"\n{args.out} ({args.out.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    main()
