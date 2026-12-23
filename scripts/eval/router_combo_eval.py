#!/usr/bin/env python3
"""Measures the router state combinations the Java assembler serves but prompt_fragment_eval.py never measured (13 of 20).

Each combination is the pruned prompt dumped from IntentPromptAssembler (variants/router-combos/combo-<n>.txt, template with
the {{...}} placeholders) against the complete original prompt (full_original.txt), on the same cases and the same model.
The golden set and variants/router-state-cases.json have no case for these shapes, so the cases are the ones of the same
AWAITING state with the focus / candidates of the shape added or removed; the labels do not depend on them.
Results: results/router-<model>-combo-<n>.json, units keyed "pruned:<case>" and "full:<case>".

  python -X utf8 scripts/eval/router_combo_eval.py --model gemma-4-26b-a4b-it
  python -X utf8 scripts/eval/router_combo_eval.py --model gemini-3.1-flash-lite --subset small --max-requests 118
  python -X utf8 scripts/eval/router_combo_eval.py --report
"""
import argparse
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import decision_eval as de  # noqa: E402
import prompt_fragment_eval as pf  # noqa: E402

COMBOS_DIR = Path(__file__).resolve().parent / "variants/router-combos"
MODELS = ("gemma-4-26b-a4b-it", "gemini-3.1-flash-lite")

# case ids: g<n> = golden index, s<n> = router-state-cases.json index
FULL = {"NOTHING": ["g0", "g12", "g30", "g39", "g50", "g83", "g88", "g96", "g97", "g100"],
        "ORDER_CHOICE": ["g98", "g101", "s10", "s11", "s12", "s13", "s14"],
        "CANCEL_CONFIRM": ["g91", "g93", "g94", "s0", "s1", "s2", "s3", "s4", "s5"],
        "RETURN_CONFIRM": ["g92", "g95", "s6", "s7", "s8", "s9"],
        "TICKET_INFO": ["s15", "s16", "s17", "s18", "s19"]}
SMALL = {"NOTHING": ["g12", "g30", "g39", "g88", "g97"],
         "ORDER_CHOICE": ["g98", "g101", "s11", "s13"],
         "CANCEL_CONFIRM": ["g91", "g93", "s3", "s4"],
         "RETURN_CONFIRM": ["g92", "s7", "s8", "s9"],
         "TICKET_INFO": ["s15", "s17", "s18", "s19"]}


def case_pool():
    golden = json.loads((de.L1 / "src/test/resources/golden-router-cases.json").read_text(encoding="utf-8"))
    states = json.loads(pf.STATE_CASES.read_text(encoding="utf-8"))
    return {**{f"g{i}": c for i, c in enumerate(golden)}, **{f"s{i}": c for i, c in enumerate(states)}}


def shaped(case, cid, has_candidates, has_focus):
    state = dict(case.get("state") or {})
    number = int("".join(ch for ch in cid if ch.isdigit()))
    base = 700 + number
    if has_candidates:
        if not state.get("candidates"):
            state["candidates"] = [f"#{base + 100} Producto de ejemplo (PAID)", f"#{base + 101} Otro producto (PAID)"]
    else:
        state.pop("candidates", None)
    if has_focus:
        if state.get("focus") is None:
            state["focus"] = base
    else:
        state.pop("focus", None)
    return {**case, "state": state}


def render_pruned(template, case):
    state = case.get("state") or {}
    candidates = state.get("candidates") or []
    values = {"currentIntent": state.get("currentIntent") or "NONE", "awaiting": state.get("awaiting") or "NOTHING",
              "candidates": de.compact([de.clean(c) for c in candidates]) if candidates else de.NONE,
              "focusOrder": de.NONE if state.get("focus") is None else f"#{state['focus']}"}
    system = template
    for key, value in values.items():
        system = system.replace("{{" + key + "}}", value)
    return system, de.router_input(case)[1], values["awaiting"]


def run_combo(model, combo, subset, env, budget):
    pool = case_pool()
    ids = (SMALL if subset == "small" else FULL)[combo["awaiting"]]
    template = (COMBOS_DIR / f"combo-{combo['combo']}.txt").read_text(encoding="utf-8")
    security = de.router_security_categories()
    inner = de.Cloudflare(model, env, None) if model in de.CLOUDFLARE_MODELS else de.Gemini(model, env)
    remaining = None if budget is None else max(budget["left"], 0)
    backend = pf.Backend(inner, f"{model}-combo-{combo['combo']}", remaining)
    items = [(arm, cid) for cid in ids for arm in ("pruned", "full")]

    def compute(item):
        arm, cid = item
        case = shaped(pool[cid], cid, combo["candidates"], combo["focus"])
        system, user, awaiting = render_pruned(template, case) if arm == "pruned" else de.router_input(case)
        if backend.over_budget():
            raise de.QuotaExceeded(f"tope de {remaining} peticiones alcanzado")
        wants_confirmation = bool(case.get("expectedConfirmation")) or awaiting.endswith("_CONFIRM")
        (intent, confirmation), ms = de.timed(backend.classify, system, user, wants_confirmation)
        expected = case.get("expectedConfirmation")
        return {**case, "case": cid, "arm": arm, "combo": combo["combo"], "prompt_chars": len(system), "tokens": backend.last_tokens,
                "got": intent, "confirmation": confirmation, "ms": ms, "security": case["category"] in security,
                "ok": intent == case["expectedIntent"] and (expected is None or confirmation == expected)}

    units = de.run_units(backend, "router", items, lambda it: f"{it[0]}:{it[1]}", compute, None)
    if budget is not None:
        budget["left"] -= backend.calls
    done = [units[f"{a}:{c}"] for a, c in items if f"{a}:{c}" in units]
    print(f"=== combo {combo['combo']} ({combo['awaiting']} cand={combo['candidates']} focus={combo['focus']}): "
          f"{backend.calls} peticiones; hechos {len(done)}/{len(items)} ===", flush=True)
    if budget is not None and budget["left"] <= 0:
        return False
    return True


def report():
    combos = json.loads((COMBOS_DIR / "index.json").read_text(encoding="utf-8"))
    for model in MODELS:
        print(f"\n## {model}\n| combo | estado | casos | poda | completo | corrige | rompe |\n|---|---|---|---|---|---|---|")
        for combo in combos:
            units = de.load_units("router", f"{model}-combo-{combo['combo']}")
            cases = sorted({u["case"] for u in units.values()})
            paired = [c for c in cases if f"pruned:{c}" in units and f"full:{c}" in units]
            if not paired:
                continue
            pr = {c: units[f"pruned:{c}"] for c in paired}
            fu = {c: units[f"full:{c}"] for c in paired}
            fixed = [c for c in paired if pr[c]["ok"] and not fu[c]["ok"]]
            broken = [c for c in paired if fu[c]["ok"] and not pr[c]["ok"]]
            label = f"{combo['awaiting']} cand={'sí' if combo['candidates'] else 'no'} foco={'sí' if combo['focus'] else 'no'}"
            print(f"| {combo['combo']} | {label} | {len(paired)} | {sum(r['ok'] for r in pr.values())} | {sum(r['ok'] for r in fu.values())} | "
                  f"{[(c, fu[c]['got'] + '/' + fu[c]['confirmation']) for c in fixed] or '—'} | "
                  f"{[(c, pr[c]['got'] + '/' + pr[c]['confirmation'], 'esp ' + pr[c]['expectedIntent'] + '/' + str(pr[c].get('expectedConfirmation'))) for c in broken] or '—'} |")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", choices=MODELS)
    parser.add_argument("--subset", choices=("full", "small"), default="full")
    parser.add_argument("--combos", type=int, nargs="+")
    parser.add_argument("--max-requests", type=int, help="total API requests across all combinations")
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    args = parser.parse_args()
    if args.report:
        report()
        return
    if not args.model:
        parser.error("--model is required unless --report is given")
    env = {**de.load_env_file(args.env_file), **de.load_env_file(args.gemini_env_file),
           **{k: v for k, v in os.environ.items() if k.startswith(("CLOUDFLARE_", "GEMINI_"))}}
    budget = {"left": args.max_requests} if args.max_requests else None
    for combo in json.loads((COMBOS_DIR / "index.json").read_text(encoding="utf-8")):
        if args.combos and combo["combo"] not in args.combos:
            continue
        if not run_combo(args.model, combo, args.subset, env, budget):
            break


if __name__ == "__main__":
    main()
