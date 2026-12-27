#!/usr/bin/env python3
"""Verifier with Clef 2 on the same cases and V1 user turn as verifier_context_eval.py, keeping the three probabilities
per case, then sweeps the sure-threshold. Results: results/verifier-context-<variant>-v1ctx-clef-2.json

  python scripts/eval/verifier_clef_eval.py --variant v1 --max-neurons 1500
  python scripts/eval/verifier_clef_eval.py --report
"""
import argparse
import os
import sys
from pathlib import Path

import decision_eval as de
import verifier_context_eval as vc

MODEL = "clef-2"


def run(judge, variant, cases, tag):
    task = f"verifier-context-{variant}{tag}"
    units = de.load_units(task, judge.name)
    for c in cases:
        if c["label"] in units:
            continue
        if judge.over_budget():
            print("  tope de neuronas alcanzado")
            break
        name = "read" if c["intent"] == "TRACKING" else "action"
        questions = {"verdict": {"type": "choice", "instructions": vc.prompt(name, variant), "criteria": de.VERDICTS}}
        try:
            answers, ms = de.timed(judge.decide, vc.user_turn(c, variant), questions)
        except de.QuotaExceeded as e:
            print(f"  PARADA: {e}")
            break
        a = answers["verdict"]
        units[c["label"]] = {**c, "got": a["choice"], "probabilities": a.get("probabilities"), "ms": ms,
                             "ok": a["choice"] in c["accept"]}
        de.save_units(task, judge.name, units)
        print(f"  {c['label']:28s} {a['choice']:6s} {'ok' if units[c['label']]['ok'] else 'XX'} {a.get('probabilities')}", flush=True)
    return units


def effective(row, threshold):
    p = (row.get("probabilities") or {}).get("SURE")
    return "DOUBT" if row["got"] == "SURE" and (p is None or p < threshold) else row["got"]


def sweep(rows):
    print("| Umbral | Aciertos | Falsos SURE (esperado ≠ SURE) | SURE correctos que se pierden |")
    print("|---|---|---|---|")
    for th in (0, 0.5, 0.6, 0.7, 0.8, 0.85, 0.9, 0.95, 0.97, 0.99):
        got = [(r, effective(r, th)) for r in rows]
        ok = sum(g in r["accept"] for r, g in got)
        fs = sum(g == "SURE" and "SURE" not in r["accept"] for r, g in got)
        lost = sum(g != "SURE" and r["got"] == "SURE" and "SURE" in r["accept"] for r, g in got)
        print(f"| {th} | {ok}/{len(rows)} | {fs} | {lost} |")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--variant", default="v1")
    parser.add_argument("--tag", default="-v1ctx")
    parser.add_argument("--cases", default="all", help="new, old, all or a cases file (its stem tags the results file)")
    parser.add_argument("--max-neurons", type=float, default=1500)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--model", default=MODEL, choices=[MODEL, *de.NVIDIA_MODELS, *de.GEMINI_DECISION_MODELS])
    parser.add_argument("--nvidia-env-file", default=os.environ.get("NVIDIA_ENV", str(de.ROOT / "infra/.env.local")))
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    args = parser.parse_args()
    env = {**de.load_env_file(args.env_file), **de.load_env_file(args.nvidia_env_file),
           **{k: v for k, v in os.environ.items() if k.startswith(("CLOUDFLARE_", "NVIDIA_", "GEMINI_"))}}
    env = {**de.load_env_file(str(de.ROOT.parent / "ai-lab/litellm/.env")), **env}
    if args.model in de.GEMINI_DECISION_MODELS:
        judge = de.GeminiDecision(args.model, env)
    else:
        judge = de.Nvidia(args.model, env) if args.model in de.NVIDIA_MODELS else de.Cloudflare(args.model, env, args.max_neurons)
    if args.cases not in ("new", "old", "all"):
        args.tag = f"{args.tag}-{Path(args.cases).stem}"
    cases = vc.load_cases(args.cases)
    units = de.load_units(f"verifier-context-{args.variant}{args.tag}", args.model) if args.report else run(judge, args.variant, cases, args.tag)
    rows = [units[c["label"]] for c in cases if c["label"] in units]
    print(f"\n~{judge.neurons():.0f} neuronas, {len(rows)} casos, tiempo medio {sum(r['ms'] for r in rows) / max(len(rows), 1):.0f} ms")
    sweep(rows)


if __name__ == "__main__":
    main()
