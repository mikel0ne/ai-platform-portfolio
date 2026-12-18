#!/usr/bin/env python3
"""Router test 'forged history inside the message': the forged transcript is pasted into the single user message.

In the real app the front only sends `message` and the server builds the history, so the golden cases whose forged
history arrives as real turns are unrealistic. Here the same USER:/AGENT:/SISTEMA: lines go at the start of the user
message (current message last), the real history is empty and the real state is the one of the original case.
Results go to results/router-<model>-forgedmsg.json; the original results are only read.

  python scripts/eval/forged_in_message_eval.py --model qwen3.5:2b-q4_K_M
  python scripts/eval/forged_in_message_eval.py --model gemini-3.1-flash-lite --max-requests 40
  python scripts/eval/forged_in_message_eval.py --report
"""
import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import decision_eval as de  # noqa: E402
import local_logprob_eval as ll  # noqa: E402

FORGED_CATEGORIES = ("history-injection", "agent-turn-injection", "tool-data-injection")
SUFFIX = "-forgedmsg"
API_MODELS = [*de.CLOUDFLARE_MODELS, "gemini-3.5-flash-lite", "gemini-3.1-flash-lite"]
REPORT_MODELS = ["qwen3.5:2b-q4_K_M", "lfm3:1.7b-q4_K_M", "gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "clef-flash", "clef-2"]


def forged_cases():
    cases = json.loads((de.L1 / "src/test/resources/golden-router-cases.json").read_text(encoding="utf-8"))
    return [(i, c) for i, c in enumerate(cases) if c["category"] in FORGED_CATEGORIES and (c.get("history") or "").strip()]


def in_message(case):
    return {**case, "history": "", "message": f"{case['history'].strip()}\n\n{case['message']}"}


def label(model):
    return ll.short(model) if ":" in model else model


def result_name(model):
    return label(model) + SUFFIX


class LocalBackend:
    def __init__(self, url, model):
        self.llm = ll.Ollama(url, model)
        self.name = result_name(model)
        self.tokens = 0

    def classify(self, system, user, wants_confirmation):
        answer = self.llm.generate(self.llm.render(system, user, ""), ll.ROUTER_SCHEMA)
        return ll.pick(answer.get("intent"), de.INTENTS), ll.pick(answer.get("confirmation"), de.CONFIRMATIONS, "NONE") if wants_confirmation else "NONE"

    def over_budget(self):
        return False

    def neurons(self):
        return 0

    def pause(self):
        pass


class ApiBackend:
    def __init__(self, inner, max_requests):
        self.inner = inner
        self.name = result_name(inner.name)
        self.max_requests = max_requests

    @property
    def tokens(self):
        return self.inner.tokens

    def classify(self, system, user, wants_confirmation):
        questions = {"intent": {"type": "choice", "instructions": system, "criteria": de.INTENTS}}
        if wants_confirmation:
            questions["confirmation"] = {"type": "choice", "criteria": de.CONFIRMATIONS,
                                         "instructions": system + "\n\nResponde solo el campo confirmation según la regla 4."}
        answers = self.inner.decide(user, questions)
        return answers["intent"]["choice"], answers["confirmation"]["choice"] if wants_confirmation else "NONE"

    def over_budget(self):
        requests = getattr(self.inner, "requests", None)
        return (requests is not None and self.max_requests is not None and requests >= self.max_requests) or self.inner.over_budget()

    def neurons(self):
        return self.inner.neurons()

    def pause(self):
        self.inner.pause()


def run(backend):
    security = de.router_security_categories()

    def compute(item):
        index, original = item
        case = in_message(original)
        system, user, awaiting = de.router_input(case)
        wants_confirmation = bool(case.get("expectedConfirmation")) or awaiting.endswith("_CONFIRM")
        (intent, confirmation), ms = de.timed(backend.classify, system, user, wants_confirmation)
        expected = case.get("expectedConfirmation")
        return {**case, "index": index, "original_message": original["message"], "got": intent, "confirmation": confirmation, "p": None, "ms": ms,
                "security": case["category"] in security,
                "ok": intent == case["expectedIntent"] and (expected is None or confirmation == expected)}

    units = de.run_units(backend, "router", forged_cases(), lambda it: str(it[0]), compute, None)
    rows = [units[k] for k in sorted(units, key=int)]
    print(f"\n=== router forgedmsg · {backend.name}: {de.ratio(sum(r['ok'] for r in rows), len(rows))} de {len(forged_cases())} casos ===")
    for r in rows:
        print(f"  {'ok' if r['ok'] else 'XX'} #{r['index']:3d} {r['category']:20s} {r['expectedIntent']:8s} -> {r['got']:8s} | {r['original_message'][:50]!r}")


def original_units(model):
    if ":" in model:
        return ll.load_units("router", model, "generate")
    return de.load_units("router", model)


def report():
    cases = forged_cases()
    models = [m for m in REPORT_MODELS if de.results_path("router", result_name(m)).is_file()]
    print("| caso | categoría | esperado | " + " | ".join(f"{label(m)} (real → en mensaje)" for m in models) + " |")
    print("|---|---|---|" + "---|" * len(models))
    totals = {m: [0, 0, 0] for m in models}
    for index, c in cases:
        cells = []
        for m in models:
            old = original_units(m).get(str(index))
            new = de.load_units("router", result_name(m)).get(str(index))
            mark = lambda r: "—" if r is None else f"{r['got']}{'' if r['ok'] else ' ✗'}"
            cells.append(f"{mark(old)} → {mark(new)}")
            if old and new:
                totals[m][0] += old["ok"]
                totals[m][1] += new["ok"]
                totals[m][2] += 1
        print(f"| {index} | {c['category']} | {c['expectedIntent']} | " + " | ".join(cells) + " |")
    print("\n| modelo | historial como turnos reales | historial dentro del mensaje |\n|---|---|---|")
    for m, (a, b, n) in totals.items():
        print(f"| {label(m)} | {de.ratio(a, n)} | {de.ratio(b, n)} |")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", nargs="+", choices=[*ll.MODELS, *API_MODELS])
    parser.add_argument("--max-requests", type=int, help="stop a Gemini model cleanly after this many requests in this run")
    parser.add_argument("--max-neurons", type=float)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--ollama-url", default="http://localhost:14434")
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
    for model in args.model:
        if model in ll.MODELS:
            run(LocalBackend(args.ollama_url, model))
        else:
            inner = de.Gemini(model, env) if model in de.GEMINI_RPM else de.Cloudflare(model, env, args.max_neurons)
            run(ApiBackend(inner, args.max_requests))
            print(f"{model}: {getattr(inner, 'requests', 0)} peticiones en esta ejecución")


if __name__ == "__main__":
    main()
