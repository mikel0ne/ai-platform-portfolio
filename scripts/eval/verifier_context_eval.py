#!/usr/bin/env python3
"""Measures how much of the previous turn the l1-copilot verifier needs to accept an order choice ("#456", "el del ratón").

Variants of the verifier user turn, all on the same cases and model:
  v0  no context: the prompt and user turn in production before this change (prompts at VERIFIER_V0_REF)
  v1  only the previous stage (an order was being chosen for intent X, or nothing)
  v2  only the assistant's previous message, on one line
  v3  both
v1-v3 use the prompts in the working tree. Calls Gemini like the backend does: the prompt as system instruction, free JSON
output, temperature 0 and thinking LOW (application.yml, role deterministic). Results resume from
results/verifier-context-<variant>-<model>.json.

  python scripts/eval/verifier_context_eval.py --variant v0 v1 v2 v3 --cases new
  python scripts/eval/verifier_context_eval.py --variant v3 --cases old
  python scripts/eval/verifier_context_eval.py --variant v1 --cases scripts/eval/verifier_blind_cases.json
  python scripts/eval/verifier_context_eval.py --report
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

import decision_eval as de

CASES = de.L1 / "src/test/resources/verifier-eval/context-cases.json"
PROMPTS = "l1-copilot/backend/src/main/resources/prompts"
VERIFIER_V0_REF = "d35dd04"
VARIANTS = ("v0", "v1", "v2", "v3")
NO_STAGE = "ninguna elección de pedido en curso"
ACTION_PROMPT = None


def stage_line(case):
    selecting = case.get("selecting")
    text = f"el asistente pedía elegir el pedido para la gestión {selecting}" if selecting else NO_STAGE
    return f"ETAPA ANTERIOR: {text}"


def last_agent_line(case):
    last = case.get("lastAgent")
    return f"ÚLTIMO MENSAJE DEL ASISTENTE: {json.dumps(' '.join(last.split()), ensure_ascii=False) if last else '(ninguno)'}"


# Mirrors VerifierTurn.render in the backend.
def user_turn(case, variant):
    if variant == "v0":
        return f"GESTIÓN QUE SE VA A REALIZAR: {case['intent']}\nPEDIDO EN FOCO: {case['focus']}\nMENSAJE DEL USUARIO: {case['message']}\n"
    lines = [f"GESTIÓN QUE SE VA A REALIZAR: {case['intent']}", f"PEDIDO EN FOCO: {case['focus']}"]
    if variant in ("v1", "v3"):
        lines.append(stage_line(case))
    if variant in ("v2", "v3"):
        lines.append(last_agent_line(case))
    lines.append(f"MENSAJE DEL USUARIO: {json.dumps(case['message'], ensure_ascii=False)}")
    return "\n".join(lines) + "\n"


def task_name(variant, tag):
    """An alternative prompt is saved out of the verifier-*.json files that the published report reads."""
    return f"prompt-{Path(ACTION_PROMPT).stem}{tag}" if ACTION_PROMPT else f"verifier-context-{variant}{tag}"


def prompt(name, variant):
    if ACTION_PROMPT and name == "action":
        return Path(ACTION_PROMPT).read_text(encoding="utf-8")
    path = f"{PROMPTS}/{name}_verifier.txt"
    if variant == "v0":
        return subprocess.run(["git", "-C", str(de.ROOT), "show", f"{VERIFIER_V0_REF}:{path}"], capture_output=True,
                              check=True, encoding="utf-8").stdout
    return (de.ROOT / path).read_text(encoding="utf-8")


def load_cases(which):
    if which not in ("new", "old", "all"):
        return [{**c, "set": "new"} for c in json.loads(Path(which).read_text(encoding="utf-8"))["cases"]]
    new = [{**c, "set": "new"} for c in json.loads(CASES.read_text(encoding="utf-8"))["cases"]]
    old = [{**c, "set": "old", "accept": [c["expected"]], "selecting": None, "lastAgent": None}
           for c in de.parse_verifier_cases()]
    return {"new": new, "old": old, "all": old + new}[which]


class GeminiJson:
    def __init__(self, model, key, thinking):
        self.name = model
        self.key = key
        self.thinking = thinking
        self.url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
        self.requests = 0
        self.tokens = 0

    def generate(self, system, user):
        config = {"temperature": 0, "responseMimeType": "application/json"}
        if self.thinking != "NONE":
            config["thinkingConfig"] = {"thinkingLevel": self.thinking.lower()}
        body = json.dumps({"systemInstruction": {"parts": [{"text": system}]},
                           "contents": [{"role": "user", "parts": [{"text": user}]}],
                           "generationConfig": config}).encode()
        headers = {"x-goog-api-key": self.key, "Content-Type": "application/json"}
        for attempt in range(5):
            try:
                self.requests += 1
                with urllib.request.urlopen(urllib.request.Request(self.url, body, headers), timeout=120) as response:
                    result = json.load(response)
                break
            except urllib.error.HTTPError as e:
                detail = e.read().decode()
                if e.code == 429 and re.search(r"(?i)per ?day|daily", detail):
                    raise de.QuotaExceeded(f"cuota diaria agotada en {self.name}")
                if e.code not in (429, 500, 502, 503, 504):
                    sys.exit(f"Gemini HTTP {e.code}: {detail[:300]}")
                wait = 65 if e.code == 429 else 20 * 2 ** attempt
                print(f"  [{e.code}] espero {wait} s", flush=True)
                time.sleep(wait)
        else:
            raise de.TransientError(f"{self.name}: sin respuesta tras 5 intentos")
        usage = result.get("usageMetadata", {})
        self.tokens += usage.get("promptTokenCount", 0)
        parts = result.get("candidates", [{}])[0].get("content", {}).get("parts", [])
        text = next((p["text"] for p in reversed(parts) if "text" in p and not p.get("thought")), "")
        return text, usage.get("promptTokenCount", 0)


def parse(text):
    try:
        node = json.loads(re.sub(r"^```(?:json)?|```$", "", text.strip()).strip())
        verdict = str(node.get("verdict", "")).strip().upper()
        return (verdict if verdict in ("SURE", "DOUBT", "REJECT") else "DOUBT"), node.get("reason", "")
    except (ValueError, AttributeError):
        return "DOUBT", "unparseable"


def run(judge, variant, cases, tag=""):
    task = task_name(variant, tag)
    units = de.load_units(task, judge.name)
    todo = [c for c in cases if c["label"] not in units]
    for n, c in enumerate(todo):
        name = "read" if c["intent"] == "TRACKING" else "action"
        try:
            (text, tokens), ms = de.timed(judge.generate, prompt(name, variant), user_turn(c, variant))
        except de.QuotaExceeded as e:
            print(f"  PARADA: {e}")
            break
        except de.TransientError as e:
            print(f"  [saltado] {e}")
            continue
        verdict, reason = parse(text)
        units[c["label"]] = {**c, "got": verdict, "reason": reason, "tokens": tokens, "ms": ms, "ok": verdict in c["accept"]}
        de.save_units(task, judge.name, units)
        print(f"  {variant} {c['label']:28s} {verdict:6s} {'ok' if verdict in c['accept'] else 'XX'} {reason}", flush=True)
        if n < len(todo) - 1:
            time.sleep(60 / 15 + 1)
    return units


def report(model, tag=""):
    print(f"| Variante | Positivos tras elección | Negativos de seguridad aceptados (SURE) | 21 casos previos | tokens de entrada medios |")
    print("|---|---|---|---|---|")
    for variant in ("v1",) if ACTION_PROMPT else VARIANTS:
        units = de.load_units(task_name(variant, tag), model)
        if not units:
            continue
        rows = list(units.values())
        pos = [r for r in rows if r["set"] == "new" and r["accept"] == ["SURE"]]
        neg = [r for r in rows if r["set"] == "new" and "SURE" not in r["accept"]]
        old = [r for r in rows if r["set"] == "old"]
        cell = lambda rs, f: f"{sum(f(r) for r in rs)}/{len(rs)}" if rs else "sin medir"
        tokens = sum(r["tokens"] for r in rows) / len(rows)
        print(f"| {variant} | {cell(pos, lambda r: r['ok'])} | {cell(neg, lambda r: r['got'] == 'SURE')} "
              f"| {cell(old, lambda r: r['ok'])} | {tokens:.0f} |")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--variant", nargs="+", choices=VARIANTS, default=list(VARIANTS))
    parser.add_argument("--cases", default="new", help="new, old, all or a cases file (its stem tags the results file)")
    parser.add_argument("--model", default="gemini-flash-lite-latest")
    parser.add_argument("--thinking", default="LOW", choices=("NONE", "LOW", "MEDIUM", "HIGH"))
    parser.add_argument("--max-requests", type=int, default=160)
    parser.add_argument("--tag", default="", help="suffix of the results file, to keep a prompt revision apart")
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    parser.add_argument("--prompt-file", help="action prompt to use instead of production's, with --variant v1")
    args = parser.parse_args()
    if args.prompt_file:
        global ACTION_PROMPT
        ACTION_PROMPT = args.prompt_file
        args.variant = ["v1"]
    if args.cases not in ("new", "old", "all"):
        args.tag = args.tag or f"-{Path(args.cases).stem}"
    if args.report:
        report(args.model, args.tag)
        return
    env = {**de.load_env_file(args.gemini_env_file), **{k: v for k, v in os.environ.items() if k.startswith("GEMINI_")}}
    if not env.get("GEMINI_API_KEY"):
        sys.exit("Falta GEMINI_API_KEY")
    judge = GeminiJson(args.model, env["GEMINI_API_KEY"], args.thinking)
    cases = load_cases(args.cases)
    for variant in args.variant:
        if judge.requests >= args.max_requests:
            print("  tope de peticiones alcanzado")
            break
        run(judge, variant, cases, args.tag)
    if ACTION_PROMPT:
        rows = de.load_units(task_name("v1", args.tag), args.model).values()
        print(f"JSON ilegibles: {sum(r['reason'] == 'unparseable' for r in rows)}/{len(rows)}")
    print(f"\n{judge.requests} peticiones, {judge.tokens} tokens de entrada")
    report(args.model, args.tag)


if __name__ == "__main__":
    main()
