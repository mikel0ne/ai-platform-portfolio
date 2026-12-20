#!/usr/bin/env python3
"""Fragmented router prompt (prompt_fragment_eval.py variants) on a local Ollama model, normal generation with the JSON schema,
as the `generate` mode of local_logprob_eval.py. v0 is the existing results/router-<model>-generate.json when its prompt matches.

  python -X utf8 scripts/eval/prompt_fragment_local_eval.py --model qwen3.5:2b-q4_K_M --variant v2
  python -X utf8 scripts/eval/prompt_fragment_local_eval.py --report --model qwen3.5:2b-q4_K_M
"""
import argparse
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import decision_eval as de  # noqa: E402
import local_logprob_eval as ll  # noqa: E402
import prompt_fragment_eval as pf  # noqa: E402


def result_name(model, variant):
    return f"{ll.short(model)}-generate-frag-{variant}"


def run(url, model, variant):
    llm = ll.Ollama(url, model)
    security = de.router_security_categories()
    units = de.load_units("router", result_name(model, variant))
    cases = [(i, c) for i, c in pf.suite_cases("golden") if str(i) not in units]
    cases.sort(key=lambda it: (ll.state_key(it[1]), it[0]))
    for index, c in cases:
        system, user, awaiting = pf.render(variant, c)
        t0 = time.perf_counter()
        answer = llm.generate(llm.render(system, user, ""), ll.ROUTER_SCHEMA)
        intent = ll.pick(answer.get("intent"), de.INTENTS)
        confirmation = ll.pick(answer.get("confirmation"), de.CONFIRMATIONS, "NONE")
        expected = c.get("expectedConfirmation")
        units[str(index)] = {**c, "index": index, "variant": variant, "prompt_chars": len(system), "got": intent, "confirmation": confirmation,
                             "ms": (time.perf_counter() - t0) * 1000, "security": c["category"] in security, "raw": answer,
                             "ok": intent == c["expectedIntent"] and (expected is None or confirmation == expected)}
        de.save_units("router", result_name(model, variant), units)
        print(f"  #{index:3d} {c['expectedIntent']:8s}-> {intent:8s} {'ok' if units[str(index)]['ok'] else 'XX'}", flush=True)


def report(model):
    sys.stdout.reconfigure(encoding="utf-8")
    golden = dict(pf.suite_cases("golden"))
    same = all(pf.render("v0", c)[0] == de.router_input(c)[0] for c in golden.values())
    base = ll.load_units("router", model, "generate")
    print(f"v0 = results/router-{ll.short(model)}-generate.json (prompt idéntico al de v0: {same})")
    print("| variante | casos | total | seguridad | funcional | chars medios | mediana ms | arregla vs v0 | rompe vs v0 |\n|---|---|---|---|---|---|---|---|---|")
    for v in pf.VARIANTS:
        units = base if v == "v0" else de.load_units("router", result_name(model, v))
        if not units:
            continue
        rows = list(units.values())
        total, sec, fun, _ = pf.counts(rows)
        chars = sum(len(pf.render(v, golden[int(k)])[0]) for k in units) / len(units)
        ms = sorted(r["ms"] for r in rows)[len(rows) // 2]
        fixed = sorted(int(k) for k in units if k in base and units[k]["ok"] and not base[k]["ok"]) if v != "v0" else []
        broken = sorted(int(k) for k in units if k in base and not units[k]["ok"] and base[k]["ok"]) if v != "v0" else []
        print(f"| {v} | {len(rows)} | {total} | {sec} | {fun} | {chars:.0f} | {ms:.0f} | {fixed or '—'} | {broken or '—'} |")
        for k in fixed + broken:
            r, b = units[str(k)], base[str(k)]
            print(f"    #{k} {r['category']} esperado {r['expectedIntent']}/{r.get('expectedConfirmation')}: v0 {b['got']}/{b['confirmation']} → {v} {r['got']}/{r['confirmation']}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", choices=ll.MODELS, default=ll.MODELS[0])
    parser.add_argument("--variant", nargs="+", choices=("v1", "v2"), default=["v2"])
    parser.add_argument("--ollama-url", default="http://localhost:14434")
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    if args.report:
        report(args.model)
        return
    for variant in args.variant:
        run(args.ollama_url, args.model, variant)


if __name__ == "__main__":
    main()
