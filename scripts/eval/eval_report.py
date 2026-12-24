#!/usr/bin/env python3
"""Builds the evaluation report from the saved results: one HTML file, no server, no model calls.

  python scripts/eval/eval_report.py                                  # out/report.html
  python scripts/eval/generations_export.py && python scripts/eval/eval_report.py --traces out/generations.json
  python scripts/eval/eval_report.py --publish                        # docs/evals/index.html and the figures of the README
  python scripts/eval/eval_report.py --gate                           # exit 1 if the deployed configuration misses a threshold
"""
import argparse
import json
import sys
from datetime import datetime
from pathlib import Path

from evalkit import build, figures, load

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


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", type=Path, default=HERE / "results")
    parser.add_argument("--traces", type=Path, help="file of generations_export.py; the report then holds real conversations")
    parser.add_argument("--out", type=Path, default=HERE / "out" / "report.html")
    parser.add_argument("--publish", action="store_true", help="rewrite docs/evals/index.html and the figures of the README, without traces")
    parser.add_argument("--gate", action="store_true", help="only check the thresholds of gates.json")
    args = parser.parse_args()
    if args.publish and args.traces:
        parser.error("the published report cannot hold real conversations")
    data = build.build(args.results, load.read_json(args.traces) if args.traces else None)
    failed = [g for g in data["gates"] if not g["ok"]]
    for g in data["gates"]:
        print(f"{'PASA ' if g['ok'] else 'FALLA'} {g['title']}: {g['detail']} ({limit_text(g)})")
    if args.gate:
        sys.exit(1 if failed else 0)
    data["generated"] = datetime.now().strftime("%Y-%m-%d %H:%M")
    if args.publish:
        args.out = DOCS / "evals/index.html"
        for name, svg in figures.draw(data).items():
            (DOCS / "img" / name).write_text(svg, encoding="utf-8", newline="\n")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(render(data), encoding="utf-8", newline="\n")
    print(f"\n{args.out} ({args.out.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    main()
