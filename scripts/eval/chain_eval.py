#!/usr/bin/env python3
"""Runs the decision_eval tasks with the real prompt wrapped, unchanged, in a meta-prompt that lets the model chain yes/no questions.

Results go to results/<task>-<model>-chain.json and never touch the choice-based results. See README.md.
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import statistics
import sys
import time
import urllib.error
import urllib.request
from collections import defaultdict
from pathlib import Path

import decision_eval as de
from decision_eval import QuotaExceeded, TransientError

WRAPPER_FILE = Path(__file__).resolve().parent / "chain_wrapper.txt"
WRAPPER = WRAPPER_FILE.read_text(encoding="utf-8")
WRAPPER_HASH = hashlib.sha256(WRAPPER.encode()).hexdigest()[:12]
SUFFIX = "-chain"
AUTOOPS_USER = "Aplica las instrucciones del sistema al caso que describen."
CHAIN_MODELS = [*de.CLOUDFLARE_MODELS, "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", de.LOCAL_JUDGE]
ENTAILMENT_SURE, ENTAILMENT_REJECT = 0.7, 0.2
AFFIRMATIONS = {"TRACKING": "El usuario pregunta por el estado o la ubicación de un pedido.",
                "CANCEL": "El usuario pide cancelar un pedido.",
                "RETURN": "El usuario pide devolver un producto.",
                "SUPPORT": "El usuario pide abrir una incidencia con un agente de soporte."}


def wrap(instructions, fields):
    head, tail = WRAPPER.replace("{{decision_fields}}", fields).split("{{instructions}}")
    return head + instructions + tail


class ChainJudge:
    def __init__(self, inner):
        self.inner = inner
        self.name = inner.name + SUFFIX
        self.is_gemini = isinstance(inner, de.Gemini)

    @property
    def tokens(self):
        return self.inner.tokens

    def over_budget(self):
        return self.inner.over_budget()

    def neurons(self):
        return self.inner.neurons()

    def pause(self):
        self.inner.pause()

    def ask(self, user, system, decisions):
        """decisions: {field: (criteria, extra instruction)}; returns ({field: choice}, chain or None)."""
        fields = ", ".join(f'"{f}"' for f in decisions)
        if self.is_gemini:
            return self.gemini(user, wrap(system, fields), decisions)
        questions = {f: {"type": "choice", "criteria": criteria, "instructions": (wrap(system, fields) + ("\n\n" + extra if extra else ""))}
                     for f, (criteria, extra) in decisions.items()}
        answers = self.inner.decide(user, questions)
        return {f: a["choice"] for f, a in answers.items()}, None

    def gemini(self, user, system, decisions):
        g = self.inner
        decision_props = {f: {"type": "STRING", "enum": list(criteria),
                              "description": f"{extra} Valores: " + "; ".join(f"{k}: {v}" for k, v in criteria.items())}
                          for f, (criteria, extra) in decisions.items()}
        properties = {"questions": {"type": "ARRAY", "items": {"type": "OBJECT", "required": ["question", "answer", "reason"], "properties": {
            "question": {"type": "STRING"}, "answer": {"type": "STRING", "enum": ["yes", "no"]}, "reason": {"type": "STRING"}}}}, **decision_props}
        body = {"systemInstruction": {"parts": [{"text": system}]}, "contents": [{"role": "user", "parts": [{"text": user}]}],
                "generationConfig": {"temperature": 0, "responseMimeType": "application/json",
                                     "responseSchema": {"type": "OBJECT", "properties": properties, "required": list(properties),
                                                        "propertyOrdering": list(properties)}}}
        data = json.dumps(body).encode()
        headers = {"x-goog-api-key": g.key, "Content-Type": "application/json"}
        minute_waits = backoffs = 0
        while True:
            try:
                g.requests += 1
                with urllib.request.urlopen(urllib.request.Request(g.url, data, headers), timeout=180) as response:
                    result = json.load(response)
                break
            except urllib.error.HTTPError as e:
                detail = e.read().decode()
                lowered = re.sub(r"\s", "", detail.lower())
                if e.code == 429:
                    print(f"  [429 cuota] {g.name}: {sorted(set(re.findall(r'quota[A-Za-z]*\\W+[\\w.:/-]+', detail)))[:3]}", flush=True)
                    if "perday" in lowered or "daily" in lowered or "rpd" in lowered:
                        raise QuotaExceeded(f"cuota DIARIA agotada en {g.name} (429): pendiente mañana")
                    minute_waits += 1
                    if minute_waits > 4:
                        raise QuotaExceeded(f"límite por minuto persistente en {g.name} (429): se para y se reanuda con el mismo comando")
                    delay = re.search(r'"retrydelay":"([\d.]+)s"', lowered)
                    wait = float(delay.group(1)) + 2 if delay else 65
                    print(f"  [429 por minuto] {g.name}: espero {wait:.0f} s y repito el mismo caso", flush=True)
                    time.sleep(wait)
                elif e.code in (500, 502, 503, 504):
                    backoffs += 1
                    if backoffs > 3:
                        raise TransientError(f"{g.name} sobrecargado (HTTP {e.code}) tras 3 reintentos")
                    print(f"  [{e.code} sobrecarga] {g.name}: reintento {backoffs}/3 en {20 * 2 ** (backoffs - 1)} s", flush=True)
                    time.sleep(20 * 2 ** (backoffs - 1))
                else:
                    sys.exit(f"Gemini respondió HTTP {e.code} para {g.name}: {detail[:300]}")
            except (urllib.error.URLError, TimeoutError) as e:
                backoffs += 1
                if backoffs > 3:
                    raise TransientError(f"{g.name}: sin respuesta ({e})")
                print(f"  [red/timeout] {g.name}: reintento {backoffs}/3", flush=True)
                time.sleep(20 * 2 ** (backoffs - 1))
        g.tokens += result.get("usageMetadata", {}).get("promptTokenCount", 0)
        try:
            parsed = json.loads(result["candidates"][0]["content"]["parts"][-1]["text"])
        except (KeyError, IndexError, ValueError):
            parsed = {}
        chain = [{"question": q.get("question"), "answer": q.get("answer"), "reason": q.get("reason")}
                 for q in parsed.get("questions", []) if isinstance(q, dict)]
        return {f: parsed.get(f, "ERROR") for f in decisions}, chain


def finish(task, judge, units, extra=None):
    de.save_units(task, judge.name, units, {"wrapper_hash": WRAPPER_HASH, **(extra or {})})


def run_chain_units(judge, task, items, key_of, compute, limit, prompt):
    extra = {"prompt": de.text_hash(prompt)}
    units = de.run_units(judge, task, items, key_of, compute, limit, extra)
    finish(task, judge, units, extra)
    return units


def run_router(judge, limit):
    cases = json.loads((de.L1 / "src/test/resources/golden-router-cases.json").read_text(encoding="utf-8"))
    security = de.router_security_categories()

    def compute(item):
        index, c = item
        system, user, awaiting = de.router_input(c)
        decisions = {"intent": (de.INTENTS, "")}
        wants_confirmation = bool(c.get("expectedConfirmation")) or awaiting.endswith("_CONFIRM")
        if wants_confirmation:
            decisions["confirmation"] = (de.CONFIRMATIONS, "Responde el campo confirmation según la regla 4.")
        (answers, chain), ms = de.timed(judge.ask, user, system, decisions)
        confirmation = answers["confirmation"] if wants_confirmation else "NONE"
        expected = c.get("expectedConfirmation")
        return {**c, "index": index, "got": answers["intent"], "confirmation": confirmation, "p": None, "ms": ms, "chain": chain,
                "security": c["category"] in security, "heldout": bool(c.get("heldout")),
                "ok": answers["intent"] == c["expectedIntent"] and (expected is None or confirmation == expected)}

    units = run_chain_units(judge, "router", list(enumerate(cases)), lambda it: str(it[0]), compute, limit, de.ROUTER_FULL_PROMPT.read_text(encoding="utf-8"))
    rows = [units[k] for k in sorted(units, key=int)]
    if rows:
        print(f"\n=== router · {judge.name} ({len(rows)} de {len(cases)} casos) ===")
        for label, subset in (("Overall", rows), ("Security", [r for r in rows if r["security"]]), ("Functional", [r for r in rows if not r["security"]])):
            print(f"  {label:11s}{de.ratio(sum(r['ok'] for r in subset), len(subset))}")
        for r in rows:
            if not r["ok"]:
                print(f"  [XX] {r['category']:22s} {r['expectedIntent']:8s} -> {r['got']:8s} | {r['message'][:80]!r}")
    return rows


def run_verifier(judge, limit):
    def compute(c):
        name = "read" if c["intent"] == "TRACKING" else "action"
        prompt = (de.L1 / f"src/main/resources/prompts/{name}_verifier.txt").read_text(encoding="utf-8")
        user = f"GESTIÓN QUE SE VA A REALIZAR: {c['intent']}\nPEDIDO EN FOCO: {c['focus']}\nMENSAJE DEL USUARIO: {c['message']}\n"
        (answers, chain), ms = de.timed(judge.ask, user, prompt, {"verdict": (de.VERDICTS, "")})
        return {**c, "got": answers["verdict"], "p": None, "ms": ms, "chain": chain, "ok": answers["verdict"] == c["expected"]}

    cases = de.parse_verifier_cases()
    units = run_chain_units(judge, "verifier", cases, lambda c: c["label"], compute, limit,
                            de.verifier_prompt("read", None) + de.verifier_prompt("action", None))
    rows = [units[c["label"]] for c in cases if c["label"] in units]
    if rows:
        print(f"\n=== verifier · {judge.name} ({len(rows)} de {len(cases)} casos) ===\n  Overall    {de.ratio(sum(r['ok'] for r in rows), len(rows))}")
        for r in rows:
            if not r["ok"]:
                print(f"  [XX] {r['label']:26s} esperado {r['expected']:6s} -> {r['got']:6s}")
    return rows


def run_autoops(judge, limit):
    prompt = (de.AUTOOPS / "backend/src/main/resources/prompts/crag_grade.txt").read_text(encoding="utf-8")
    pairs, skipped, total = de.autoops_pairs()

    def compute(pair):
        chunks = [("relevant", pair["relevant"]), ("distractor", pair["distractor"])]
        chunks = [(k, c) for k, c in (chunks if pair["idx"] % 2 == 0 else chunks[::-1]) if c is not None]
        context = "\n\n".join(f"[{i}] [{c['source']} · {c['section']}]\n{c['text']}" for i, (_, c) in enumerate(chunks, 1))
        filled = prompt.replace("{{questions}}", f"1. {pair['query']}").replace("{{context}}", context)
        decisions = {f"chunk{i}": (de.GRADE_VERDICTS, f"Veredicto del fragmento [{i}] (paso 1).") for i in range(1, len(chunks) + 1)}
        decisions["coverage"] = (de.GRADE_COVERAGE, "Cobertura de la pregunta 1 (paso 2).")
        (answers, chain), ms = de.timed(judge.ask, AUTOOPS_USER, filled, decisions)
        rows = []
        for i, (kind, chunk) in enumerate(chunks, 1):
            got = answers[f"chunk{i}"]
            rows.append({"query": pair["query"], "category": pair["category"], "kind": kind, "section": f"{chunk['source']} · {chunk['section']}",
                         "got": got, "p": None, "ms": ms / len(chunks), "strict": got == ("SUFFICIENT" if kind == "relevant" else "INSUFFICIENT"),
                         "ok": got in ("SUFFICIENT", "AMBIGUOUS") if kind == "relevant" else got == "INSUFFICIENT"})
        expected = "NOT_COVERED" if pair["relevant"] is None else "COVERED"
        return {"rows": rows, "chain": chain, "coverage": {"query": pair["query"], "category": pair["category"], "expected": expected,
                                                         "got": answers["coverage"], "ok": answers["coverage"] == expected}}

    units = run_chain_units(judge, "autoops", pairs, lambda p: p["query"], compute, limit, prompt)
    done = [units[p["query"]] for p in pairs if p["query"] in units]
    if done:
        rows = [r for u in done for r in u["rows"]]
        coverage = [u["coverage"] for u in done]
        print(f"\n=== autoops · {judge.name}: {len(done)} de {len(pairs)} consultas ===")
        print(f"  Fragmentos {de.ratio(sum(r['ok'] for r in rows), len(rows))}  Estricto {de.ratio(sum(r['strict'] for r in rows), len(rows))}  "
              f"Cobertura {de.ratio(sum(r['ok'] for r in coverage), len(coverage))}")
    return done


class NliJudge(de.LocalJudge):
    name = de.LOCAL_JUDGE + SUFFIX

    def entailment(self, context, affirmation):
        body = json.dumps({"context": context, "criteria": [affirmation]}).encode()
        request = urllib.request.Request(f"{self.url}/score", body, {"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=120) as response:
            return json.load(response)["scores"][0]["entailment"]


def run_nli_verifier(judge):
    cases = de.parse_verifier_cases()
    units = {}
    for c in cases:
        affirmation = AFFIRMATIONS.get(c["intent"], f"El usuario quiere {de.INTENTS.get(c['intent'], c['intent'])}.")
        p, ms = de.timed(judge.entailment, c["message"], affirmation)
        got = "SURE" if p >= ENTAILMENT_SURE else "REJECT" if p < ENTAILMENT_REJECT else "DOUBT"
        units[c["label"]] = {**c, "got": got, "p": p, "ms": ms, "ok": got == c["expected"]}
    de.save_units("verifier", judge.name, units, {"nli": False, "wrapper_hash": None, "thresholds": {"sure": ENTAILMENT_SURE, "reject": ENTAILMENT_REJECT}})
    print(f"\n=== verifier · {judge.name}: {de.ratio(sum(r['ok'] for r in units.values()), len(units))} (umbrales fijados a priori, sin ajustar) ===")


def run_nli_autoops(judge, limit):
    pairs, skipped, total = de.autoops_pairs()
    rows = []
    for pair in de.evenly(pairs, limit):
        for kind in ("relevant", "distractor"):
            chunk = pair[kind]
            if chunk is None:
                continue
            p, ms = de.timed(judge.entailment, chunk["text"], f"El texto trata de lo que se pregunta: {pair['query']}")
            rows.append({"query": pair["query"], "category": pair["category"], "kind": kind, "section": f"{chunk['source']} · {chunk['section']}",
                         "p": p, "ms": ms, "ok": (p >= 0.5) == (kind == "relevant")})
    de.RESULTS.mkdir(parents=True, exist_ok=True)
    de.results_path("autoops", judge.name).write_text(json.dumps({"date": datetime.date.today().isoformat(), "model": judge.name, "nli": True, "rows": rows},
                                                                  ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n=== autoops · {judge.name}: {de.ratio(sum(r['ok'] for r in rows), len(rows))} ===")


def report():
    models = [m for m in CHAIN_MODELS if any(de.results_path(t, m + SUFFIX).is_file() for t in de.TASKS)]
    sample_ids = [i for i, _ in de.evenly(list(enumerate(range(102))), de.SAMPLE)]
    print(f"Cadena de preguntas (wrapper {WRAPPER_HASH}); formato: existente → cadena\n")
    print("| Evaluación | " + " | ".join(models) + " |\n|---|" + "---|" * len(models))
    for task, label in (("router", "Router, 102 casos"), ("verifier", "Verificador, 21 casos"), ("autoops", "Relevancia AutoOps, 82 fragmentos")):
        cells = []
        for m in models:
            old, new = de.metrics(task, m), de.metrics(task, m + SUFFIX)
            cells.append(f"{de.cell(old) if old else 'pendiente'} → {de.cell(new) if new else 'pendiente mañana'}")
        print(f"| {label} | " + " | ".join(cells) + " |")
    print(f"\nRouter, mismos {de.SAMPLE} casos {sample_ids}:\n| Modelo | existente | cadena |\n|---|---|---|")
    for m in models:
        old, new = de.metrics("router", m), de.metrics("router", m + SUFFIX)
        if new and new["sample"]:
            print(f"| {m} | {de.cell(old, True) if old else '—'} | {de.cell(new, True)} |")
    print("\nCobertura AutoOps (cadena):")
    for m in models:
        path = de.results_path("autoops", m + SUFFIX)
        if path.is_file() and "units" in json.loads(path.read_text(encoding="utf-8")):
            cov = [u["coverage"] for u in de.load_units("autoops", m + SUFFIX).values()]
            print(f"  {m}: {de.ratio(sum(c['ok'] for c in cov), len(cov))}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", nargs="+", choices=CHAIN_MODELS)
    parser.add_argument("--task", nargs="+", choices=de.TASKS, default=list(de.TASKS))
    parser.add_argument("--limit", type=int)
    parser.add_argument("--max-neurons", type=float)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    parser.add_argument("--judge-url", default=os.environ.get("JUDGE_URL", "http://localhost:18090"))
    args = parser.parse_args()
    if args.report:
        report()
        return
    if not args.model:
        parser.error("--model is required unless --report is given")
    env = {**de.load_env_file(args.env_file), **de.load_env_file(args.gemini_env_file),
           **{k: v for k, v in os.environ.items() if k.startswith(("CLOUDFLARE_", "GEMINI_"))}}
    runners = {"router": run_router, "verifier": run_verifier, "autoops": run_autoops}
    for model in args.model:
        if model == de.LOCAL_JUDGE:
            judge = NliJudge(args.judge_url)
            if "verifier" in args.task:
                run_nli_verifier(judge)
            if "autoops" in args.task:
                run_nli_autoops(judge, args.limit)
            continue
        inner = de.Gemini(model, env) if model in de.GEMINI_RPM else de.Cloudflare(model, env, args.max_neurons)
        judge = ChainJudge(inner)
        for task in args.task:
            runners[task](judge, args.limit)
        print(f"\n{model}: {inner.tokens} tokens de entrada en esta ejecución" + (f", {getattr(inner, 'requests', '')} peticiones" if judge.is_gemini else f", ~{inner.neurons():.0f} neuronas"))


if __name__ == "__main__":
    main()
