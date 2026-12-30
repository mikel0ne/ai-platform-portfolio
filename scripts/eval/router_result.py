#!/usr/bin/env python3
"""Turns the decision cache of RouterEvalTest into a result file with its date and the hash of the prompt it measured.

  python scripts/eval/router_result.py l1-copilot/backend/target/router-eval-cache-gemini-3.5-flash-lite-r2.json --model gemini-3.5-flash-lite

The golden set also signs the router entry of gates.json with the prompt it measured; the thresholds are never touched.
"""
import argparse
import datetime
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from evalkit import build, load  # noqa: E402


def sign(path, digest, date):
    text = path.read_text(encoding="utf-8")
    entry = re.compile(r'("suite": "router", "title": "[^"]*", "files": \[[^]]*\], "sha": ")[^"]*(", "measured": ")[^"]*"')
    path.write_text(entry.sub(rf'\g<1>{digest}\g<2>{date}"', text, count=1), encoding="utf-8", newline="\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("cache", type=Path)
    parser.add_argument("--model", required=True)
    parser.add_argument("--set", choices=("golden", *load.ROUTER_BLIND, "focus"), default="golden", help="the cases the cache comes from (ROUTER_EVAL_CASES)")
    args = parser.parse_args()
    total = len(load.read_json(load.de.L1 / "src/test/resources" / {**load.ROUTER_BLIND, "focus": "router-focus-cases.json"}.get(args.set, "golden-router-cases.json")))
    decisions = load.read_json(args.cache)
    if len(decisions) < total:
        sys.exit(f"faltan {total - len(decisions)} casos: repite RouterEvalTest, que sigue donde se quedo")
    files = next(g["files"] for g in load.read_json(HERE / "gates.json")["prompts"] if g["suite"] == "router")
    out = {"date": datetime.date.today().isoformat(), "model": args.model, "prompt": build.prompt_hash(files), "decisions": decisions}
    name = {"golden": "router-java-golden-r2", "focus": "focus-router"}.get(args.set, f"router-java-{args.set}")
    path = HERE / f"results/{name}-{args.model}.json"
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    if args.set == "golden":
        sign(HERE / "gates.json", out["prompt"], out["date"])
    print(f"{path.name}: prompt {out['prompt']}")


if __name__ == "__main__":
    main()
