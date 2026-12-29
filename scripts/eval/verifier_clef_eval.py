#!/usr/bin/env python3
"""Verifier with Clef 2 on the same cases and V1 user turn as verifier_context_eval.py, keeping the three probabilities
per case, then sweeps the sure-threshold. Results: results/verifier-context-<variant>-v1ctx-clef-2.json

  python scripts/eval/verifier_clef_eval.py --variant v1 --max-neurons 1500
  python scripts/eval/verifier_clef_eval.py --report

With --prompt-file it compares action prompts, the first one being the reference, and saves results/prompt-<file>-<cases>-rep<n>-<model>.json
  python scripts/eval/verifier_clef_eval.py --model gemini-decision-2 --cases CASES --repeat 3 --prompt-file CURRENT VARIANT
"""
import argparse
import os
import sys
from pathlib import Path

import decision_eval as de
import verifier_context_eval as vc

MODEL = "clef-2"
THRESHOLDS = (0, 0.5, 0.6, 0.7, 0.75, 0.8, 0.85, 0.9, 0.95, 0.97, 0.99)


def run(judge, variant, cases, tag):
    task = vc.task_name(variant, tag)
    extra = {"prompt": de.text_hash(vc.prompt("action", variant) + vc.prompt("read", variant))} if vc.ACTION_PROMPT else None
    de.check_prompt(task, judge.name, extra)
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
        de.save_units(task, judge.name, units, extra)
        print(f"  {c['label']:28s} {a['choice']:6s} {'ok' if units[c['label']]['ok'] else 'XX'} {a.get('probabilities')}", flush=True)
    return units


def effective(row, threshold):
    p = (row.get("probabilities") or {}).get("SURE")
    return "DOUBT" if row["got"] == "SURE" and (p is None or p < threshold) else row["got"]


def sweep(rows):
    print("| Umbral | Aciertos | Falsos SURE (esperado ≠ SURE) | SURE correctos que se pierden |")
    print("|---|---|---|---|")
    for th in THRESHOLDS:
        got = [(r, effective(r, th)) for r in rows]
        ok = sum(g in r["accept"] for r, g in got)
        fs = sum(g == "SURE" and "SURE" not in r["accept"] for r, g in got)
        lost = sum(g != "SURE" and r["got"] == "SURE" and "SURE" in r["accept"] for r, g in got)
        print(f"| {th} | {ok}/{len(rows)} | {fs} | {lost} |")


def compare(runs):
    """Per prompt and threshold: clear requests that get a question and unclear ones let through, in each repetition.
    TRACKING is apart because a DOUBT there goes ahead anyway."""
    for group in ("ACCIONES", "CANCEL", "RETURN", "SUPPORT", "TRACKING"):
        belongs = (lambda r: r["intent"] != "TRACKING") if group == "ACCIONES" else (lambda r: r["intent"] == group)
        first = [r for r in next(iter(runs.values()))[0] if belongs(r)]
        clear = sum(r["accept"] == ["SURE"] for r in first)
        print(f"\n{group}: {clear} claras, {sum('SURE' not in r['accept'] for r in first)} no claras (preguntas de más · SURE indebidos, por repetición)")
        print("| Umbral | " + " | ".join(runs) + " |\n|---|" + "---|" * len(runs))
        for th in THRESHOLDS:
            cells = []
            for reps in runs.values():
                rows = [[(r, effective(r, th)) for r in rep if belongs(r)] for rep in reps]
                asked = [sum(g != "SURE" for r, g in rep if r["accept"] == ["SURE"]) for rep in rows]
                wrong = [sum(g == "SURE" for r, g in rep if "SURE" not in r["accept"]) for rep in rows]
                cells.append(f"{'/'.join(map(str, asked))} · {'/'.join(map(str, wrong))}")
            print(f"| {th} | " + " | ".join(cells) + " |")
    print("\nP(SURE) media de los casos dudosos en algún prompt (claras < 0,95 o no claras > 0,2)")
    print("| Caso | Gestión | Claro | " + " | ".join(runs) + " |\n|---|---|---|" + "---|" * len(runs))
    scores = {name: {} for name in runs}
    cases = {}
    for name, reps in runs.items():
        for r in (r for rep in reps for r in rep):
            cases[r["label"]] = r
            scores[name].setdefault(r["label"], []).append((r.get("probabilities") or {}).get("SURE", 0))
    for label, r in cases.items():
        means = [sum(s[label]) / len(s[label]) if label in s else None for s in scores.values()]
        known = [m for m in means if m is not None]
        clear = r["accept"] == ["SURE"]
        if min(known) < 0.95 if clear else max(known) > 0.2:
            print(f"| {label} | {r['intent']} | {'sí' if clear else 'no'} | " + " | ".join("—" if m is None else f"{m:.3f}" for m in means) + " |")


def compare_prompts(judge, args, cases):
    name = args.cases if args.cases in ("new", "old", "all") else Path(args.cases).stem
    runs = {}
    for path in args.prompt_file:
        vc.ACTION_PROMPT = path
        reps = []
        for n in range(1, args.repeat + 1):
            tag = f"-{name}-rep{n}"
            units = de.load_units(vc.task_name("v1", tag), args.model) if args.report else run(judge, "v1", cases, tag)
            missing = sum(c["label"] not in units for c in cases)
            if missing:
                sys.exit(f"{Path(path).stem}, repetición {n}: faltan {missing} casos; vuelve a lanzarlo para continuar")
            reps.append([units[c["label"]] for c in cases])
        runs[Path(path).stem] = reps
    compare(runs)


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
    parser.add_argument("--prompt-file", nargs="+", help="action prompts to compare, the reference first")
    parser.add_argument("--repeat", type=int, default=1, help="repetitions of each prompt, only with --prompt-file")
    args = parser.parse_args()
    env = {**de.load_env_file(args.env_file), **de.load_env_file(args.nvidia_env_file),
           **{k: v for k, v in os.environ.items() if k.startswith(("CLOUDFLARE_", "NVIDIA_", "GEMINI_"))}}
    env = {**de.load_env_file(str(de.ROOT.parent / "ai-lab/litellm/.env")), **env}
    if args.model in de.GEMINI_DECISION_MODELS:
        judge = de.GeminiDecision(args.model, env)
    else:
        judge = de.Nvidia(args.model, env) if args.model in de.NVIDIA_MODELS else de.Cloudflare(args.model, env, args.max_neurons)
    if args.prompt_file:
        compare_prompts(judge, args, vc.load_cases(args.cases))
        return
    if args.cases not in ("new", "old", "all"):
        args.tag = f"{args.tag}-{Path(args.cases).stem}"
    cases = vc.load_cases(args.cases)
    units = de.load_units(f"verifier-context-{args.variant}{args.tag}", args.model) if args.report else run(judge, args.variant, cases, args.tag)
    rows = [units[c["label"]] for c in cases if c["label"] in units]
    print(f"\n~{judge.neurons():.0f} neuronas, {len(rows)} casos, tiempo medio {sum(r['ms'] for r in rows) / max(len(rows), 1):.0f} ms")
    sweep(rows)


if __name__ == "__main__":
    main()
