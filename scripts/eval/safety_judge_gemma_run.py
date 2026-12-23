#!/usr/bin/env python3
"""Runs the v2b safety judge on gemma over holdout, golden and extra until complete, the daily quota or a deadline.

Resumable: safety_judge_v2_eval.py only asks the missing cases. usage: safety_judge_gemma_run.py [--hours 2]
"""
import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import safety_judge_v2_eval as v2  # noqa: E402

MODEL = "gemma-4-26b-a4b-it"
HOLDOUT = HERE / "safety_holdout_v4.json"


def gemini_env():
    if "GEMINI_ENV" in os.environ:
        return os.environ["GEMINI_ENV"]
    common = subprocess.run(["git", "-C", str(HERE), "rev-parse", "--path-format=absolute", "--git-common-dir"],
                            capture_output=True, text=True, check=True, timeout=30).stdout.strip()
    return str(Path(common).parent.parent / "ai-lab/litellm/.env")


def missing():
    sets = (("safety", v2.golden_items()), ("safety-extra", v2.extra_items()), ("safety-extra-safety_holdout_v4", v2.extra_items(HOLDOUT)))
    counts = {}
    for task, items in sets:
        units = v2.de.load_units(task, f"{MODEL}-v2b")
        counts[task] = sum(str(it["index"]) not in units for it in items)
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hours", type=float, default=2)
    args = parser.parse_args()
    deadline = time.time() + args.hours * 3600
    base = [sys.executable, "-u", str(HERE / "safety_judge_v2_eval.py"), "--model", MODEL, "--version", "v2b", "--gemini-env-file", gemini_env()]
    runs = {"safety-extra-safety_holdout_v4": ["--set", "extra", "--cases", str(HOLDOUT)], "safety": ["--set", "golden"],
            "safety-extra": ["--set", "extra"]}
    while time.time() < deadline and any(missing().values()):
        for task, extra_args in runs.items():
            if not missing()[task] or time.time() >= deadline:
                continue
            process = subprocess.Popen([*base, *extra_args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                       encoding="utf-8", errors="replace", env={**os.environ, "PYTHONIOENCODING": "utf-8"})
            try:
                out = process.communicate(timeout=max(deadline - time.time(), 1))[0]
            except subprocess.TimeoutExpired:
                process.kill()
                out = process.communicate()[0]
            print(out, flush=True)
            print(f"## missing {missing()}", flush=True)
            if "DIARIA" in out:
                sys.exit("daily quota exhausted")
            if process.returncode not in (0, None) and time.time() < deadline:
                sys.exit(f"evaluation failed with exit code {process.returncode}")
        if any(missing().values()) and time.time() < deadline:
            time.sleep(60)
    print(f"## finished, missing {missing()}", flush=True)


if __name__ == "__main__":
    main()
