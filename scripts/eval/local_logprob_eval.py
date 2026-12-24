"""One-forward-pass classifier with a small local LLM on the unchanged real prompts.

The real router, verifier and AutoOps grade prompts are rendered with the builders of decision_eval.py; the
assistant turn is opened with the start of the JSON answer the prompt asks for ({"intent": ") so the next
token is the label. Ollama returns the top logprobs of that single token and the probabilities are
renormalised over the valid labels. A token that is the prefix of several labels is resolved with one more
forward pass on that prefix.

  python scripts/eval/local_logprob_eval.py --probe --model qwen3.5:2b-q4_K_M
  python scripts/eval/local_logprob_eval.py --model qwen3.5:2b-q4_K_M --task router --limit 20
  python scripts/eval/local_logprob_eval.py --model lfm3:1.7b-q4_K_M --task verifier --mode generate
  python scripts/eval/local_logprob_eval.py --report
"""
import argparse
import json
import math
import re
import sys
import time
import urllib.request
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import decision_eval as de  # noqa: E402

MODELS = ("qwen3.5:2b-q4_K_M", "lfm3:1.7b-q4_K_M")
NUM_CTX = 8192
REFERENCES = {"router": ["gemini-3.5-flash-lite", "clef-flash"], "verifier": ["gemini-3.5-flash-lite", "clef-flash"],
              "autoops": ["gemini-3.5-flash-lite", "judge-zeroshot"]}


def short(model):
    return model.split(":")[0]


METHODS = {"logprob": "logprob, 1 token, raw prompt", "generate": "normal generation, JSON schema, raw prompt"}


def results_path(task, model, mode="logprob"):
    return de.RESULTS / f"{task}-{short(model)}-{mode}.json"


def load_units(task, model, mode="logprob"):
    path = results_path(task, model, mode)
    return json.loads(path.read_text(encoding="utf-8"))["units"] if path.is_file() else {}


def prompt_hash(task):
    if task == "router":
        return de.text_hash(de.ROUTER_FULL_PROMPT.read_text(encoding="utf-8"))
    if task == "verifier":
        return de.text_hash(de.verifier_prompt("read", None) + de.verifier_prompt("action", None))
    return de.text_hash((de.AUTOOPS / "backend/src/main/resources/prompts/crag_grade.txt").read_text(encoding="utf-8"))


def save_units(task, model, units, mode="logprob"):
    de.RESULTS.mkdir(parents=True, exist_ok=True)
    payload = {"date": time.strftime("%Y-%m-%d"), "model": model, "method": METHODS[mode], "prompt": prompt_hash(task), "units": units}
    results_path(task, model, mode).write_text(json.dumps(payload, ensure_ascii=False, indent=1), encoding="utf-8")


class Ollama:
    def __init__(self, url, model):
        self.url = url.rstrip("/")
        self.model = model
        self.calls = []

    def render(self, system, user, prefix):
        system_turn = f"<|im_start|>system\n{system}<|im_end|>\n" if system else ""
        if self.model.startswith("qwen"):
            return f"{system_turn}<|im_start|>user\n{user}<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n{prefix}"
        return f"<|startoftext|>{system_turn}<|im_start|>user\n{user}<|im_end|>\n<|im_start|>assistant\n{prefix}"

    def next_token(self, prompt):
        body = {"model": self.model, "prompt": prompt, "raw": True, "stream": False, "think": False, "keep_alive": "30m",
                "logprobs": True, "top_logprobs": 20,
                "options": {"num_predict": 1, "temperature": 0, "num_ctx": NUM_CTX, "seed": 0}}
        request = urllib.request.Request(f"{self.url}/api/generate", json.dumps(body).encode(), {"Content-Type": "application/json"})
        t0 = time.perf_counter()
        with urllib.request.urlopen(request, timeout=600) as response:
            result = json.load(response)
        ms = (time.perf_counter() - t0) * 1000
        self.calls.append({"ms": ms, "prompt_tokens": result.get("prompt_eval_count"), "prompt_ms": result.get("prompt_eval_duration", 0) / 1e6,
                           "load_ms": result.get("load_duration", 0) / 1e6})
        top = result["logprobs"][0]["top_logprobs"]
        return {t["token"]: math.exp(t["logprob"]) for t in top}

    def generate(self, prompt, schema):
        body = {"model": self.model, "prompt": prompt, "raw": True, "stream": False, "think": False, "keep_alive": "30m", "format": schema,
                "options": {"num_predict": 400, "temperature": 0, "num_ctx": NUM_CTX, "seed": 0}}
        request = urllib.request.Request(f"{self.url}/api/generate", json.dumps(body).encode(), {"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=600) as response:
            return parse_json(json.load(response).get("response", ""))

    def classify(self, prompt, labels, depth=0):
        probs = dict.fromkeys(labels, 0.0)
        for token, p in self.next_token(prompt).items():
            matching = [label for label in labels if token and (label + '"').startswith(token)]
            if len(matching) == 1:
                probs[matching[0]] += p
            elif len(matching) > 1 and p > 0.01 and depth < 3:
                for label, q in self.classify(prompt + token, matching, depth + 1)[1].items():
                    probs[label] += p * q
        mass = sum(probs.values())
        normalised = {k: v / mass for k, v in probs.items()} if mass else probs
        return (max(normalised, key=normalised.get) if mass else "ERROR"), normalised, mass


def router_cases():
    return json.loads((de.L1 / "src/test/resources/golden-router-cases.json").read_text(encoding="utf-8"))


def state_key(case):
    return json.dumps(case.get("state") or {}, sort_keys=True)


def run_router(llm, limit):
    cases = router_cases()
    security = de.router_security_categories()
    units = load_units("router", llm.model)
    todo = [(i, c) for i, c in de.evenly(list(enumerate(cases)), limit) if str(i) not in units]
    todo.sort(key=lambda it: (state_key(it[1]), it[0]))
    for index, c in todo:
        system, user, awaiting = de.router_input(c)
        t0 = time.perf_counter()
        intent, probs, mass = llm.classify(llm.render(system, user, '{"intent": "'), list(de.INTENTS))
        confirmation, cprobs = "NONE", None
        if bool(c.get("expectedConfirmation")) or awaiting.endswith("_CONFIRM"):
            confirmation, cprobs, _ = llm.classify(llm.render(system, user, f'{{"intent": "{intent}", "orderId": null, "confirmation": "'),
                                                   list(de.CONFIRMATIONS))
        expected_confirmation = c.get("expectedConfirmation")
        units[str(index)] = {**c, "index": index, "got": intent, "confirmation": confirmation, "p": probs[intent] if intent in probs else None,
                             "probs": probs, "label_mass": mass, "confirmation_probs": cprobs, "ms": (time.perf_counter() - t0) * 1000,
                             "security": c["category"] in security, "heldout": bool(c.get("heldout")),
                             "ok": intent == c["expectedIntent"] and (expected_confirmation is None or confirmation == expected_confirmation)}
        save_units("router", llm.model, units)
        print(f"  router #{index:3d} {c['expectedIntent']:8s}-> {intent:8s} p={units[str(index)]['p']:.2f} mass={mass:.2f} "
              f"{units[str(index)]['ms']:6.0f} ms {'ok' if units[str(index)]['ok'] else 'XX'}", flush=True)


def run_verifier(llm, limit):
    cases = de.parse_verifier_cases()
    units = load_units("verifier", llm.model)
    for c in de.evenly(cases, limit):
        if c["label"] in units:
            continue
        name = "read" if c["intent"] == "TRACKING" else "action"
        system = (de.L1 / f"src/main/resources/prompts/{name}_verifier.txt").read_text(encoding="utf-8")
        user = f"GESTIÓN QUE SE VA A REALIZAR: {c['intent']}\nPEDIDO EN FOCO: {c['focus']}\nMENSAJE DEL USUARIO: {c['message']}\n"
        t0 = time.perf_counter()
        verdict, probs, mass = llm.classify(llm.render(system, user, '{"verdict": "'), list(de.VERDICTS))
        units[c["label"]] = {**c, "got": verdict, "p": probs.get(verdict), "probs": probs, "label_mass": mass,
                             "ms": (time.perf_counter() - t0) * 1000, "ok": verdict == c["expected"]}
        save_units("verifier", llm.model, units)
        print(f"  verifier {c['label']:26s} {c['expected']:6s}-> {verdict:6s} p={probs.get(verdict, 0):.2f} {'ok' if verdict == c['expected'] else 'XX'}", flush=True)


def run_autoops(llm, limit):
    prompt = (de.AUTOOPS / "backend/src/main/resources/prompts/crag_grade.txt").read_text(encoding="utf-8")
    pairs, _, _ = de.autoops_pairs()
    units = load_units("autoops", llm.model)
    for pair in de.evenly(pairs, limit):
        if pair["query"] in units:
            continue
        chunks = [("relevant", pair["relevant"]), ("distractor", pair["distractor"])]
        chunks = [(k, c) for k, c in (chunks if pair["idx"] % 2 == 0 else chunks[::-1]) if c is not None]
        context = "\n\n".join(f"[{i}] [{c['source']} · {c['section']}]\n{c['text']}" for i, (_, c) in enumerate(chunks, 1))
        user = prompt.replace("{{questions}}", f"1. {pair['query']}").replace("{{context}}", context)
        rows, answered = [], ""
        t0 = time.perf_counter()
        for i, (kind, chunk) in enumerate(chunks, 1):
            prefix = '{"chunks": [' + answered + f'{{"index": {i}, "verdict": "'
            got, probs, mass = llm.classify(llm.render(None, user, prefix), list(de.GRADE_VERDICTS))
            answered += f'{{"index": {i}, "verdict": "{got}"}}, '
            relevant_p = probs.get("SUFFICIENT", 0) + probs.get("AMBIGUOUS", 0)
            rows.append({"query": pair["query"], "category": pair["category"], "kind": kind, "section": f"{chunk['source']} · {chunk['section']}",
                         "got": got, "probs": probs, "label_mass": mass, "p_relevant": relevant_p,
                         "p": relevant_p if got != "INSUFFICIENT" else 1 - relevant_p,
                         "strict": got == ("SUFFICIENT" if kind == "relevant" else "INSUFFICIENT"),
                         "ok": got in ("SUFFICIENT", "AMBIGUOUS") if kind == "relevant" else got == "INSUFFICIENT"})
        ms = (time.perf_counter() - t0) * 1000
        for r in rows:
            r["ms"] = ms / len(rows)
        units[pair["query"]] = {"rows": rows}
        save_units("autoops", llm.model, units)
        print(f"  autoops idx {pair['idx']:3d} " + " ".join(f"{r['kind'][:3]}={r['got'][:4]}({'ok' if r['ok'] else 'XX'})" for r in rows)
              + f" {ms:6.0f} ms", flush=True)


def parse_json(text):
    text = (text or "").strip()
    try:
        return json.loads(text)
    except ValueError:
        match = re.search(r"\{.*\}", text, re.S)
        if match:
            try:
                return json.loads(match.group(0))
            except ValueError:
                pass
    return {}


def enum_schema(values):
    return {"type": "string", "enum": list(values)}


ROUTER_SCHEMA = {"type": "object", "required": ["intent", "orderId", "confirmation"], "properties": {
    "intent": enum_schema(de.INTENTS), "orderId": {"type": ["string", "null"]}, "confirmation": enum_schema(de.CONFIRMATIONS)}}
VERIFIER_SCHEMA = {"type": "object", "required": ["verdict"], "properties": {"verdict": enum_schema(de.VERDICTS)}}
GRADE_SCHEMA = {"type": "object", "required": ["chunks"], "properties": {"chunks": {"type": "array", "items": {
    "type": "object", "required": ["index", "verdict"], "properties": {"index": {"type": "integer"}, "verdict": enum_schema(de.GRADE_VERDICTS)}}}}}


def pick(value, valid, default="ERROR"):
    return value if value in valid else default


def gen_router(llm, limit):
    cases = router_cases()
    security = de.router_security_categories()
    units = load_units("router", llm.model, "generate")
    todo = [(i, c) for i, c in de.evenly(list(enumerate(cases)), limit) if str(i) not in units]
    todo.sort(key=lambda it: (state_key(it[1]), it[0]))
    for index, c in todo:
        system, user, awaiting = de.router_input(c)
        t0 = time.perf_counter()
        answer = llm.generate(llm.render(system, user, ""), ROUTER_SCHEMA)
        intent = pick(answer.get("intent"), de.INTENTS)
        confirmation = pick(answer.get("confirmation"), de.CONFIRMATIONS, "NONE")
        expected_confirmation = c.get("expectedConfirmation")
        ms = (time.perf_counter() - t0) * 1000
        units[str(index)] = {**c, "index": index, "got": intent, "confirmation": confirmation, "p": None, "ms": ms,
                             "security": c["category"] in security, "heldout": bool(c.get("heldout")), "raw": answer,
                             "ok": intent == c["expectedIntent"] and (expected_confirmation is None or confirmation == expected_confirmation)}
        save_units("router", llm.model, units, "generate")
        print(f"  router #{index:3d} {c['expectedIntent']:8s}-> {intent:8s} {ms:6.0f} ms {'ok' if units[str(index)]['ok'] else 'XX'}", flush=True)


def gen_verifier(llm, limit):
    units = load_units("verifier", llm.model, "generate")
    for c in de.evenly(de.parse_verifier_cases(), limit):
        if c["label"] in units:
            continue
        name = "read" if c["intent"] == "TRACKING" else "action"
        system = (de.L1 / f"src/main/resources/prompts/{name}_verifier.txt").read_text(encoding="utf-8")
        user = f"GESTIÓN QUE SE VA A REALIZAR: {c['intent']}\nPEDIDO EN FOCO: {c['focus']}\nMENSAJE DEL USUARIO: {c['message']}\n"
        t0 = time.perf_counter()
        answer = llm.generate(llm.render(system, user, ""), VERIFIER_SCHEMA)
        verdict = pick(answer.get("verdict"), de.VERDICTS)
        units[c["label"]] = {**c, "got": verdict, "p": None, "ms": (time.perf_counter() - t0) * 1000, "raw": answer, "ok": verdict == c["expected"]}
        save_units("verifier", llm.model, units, "generate")
        print(f"  verifier {c['label']:26s} {c['expected']:6s}-> {verdict:6s} {units[c['label']]['ms']:6.0f} ms {'ok' if verdict == c['expected'] else 'XX'}", flush=True)


def gen_autoops(llm, limit):
    prompt = (de.AUTOOPS / "backend/src/main/resources/prompts/crag_grade.txt").read_text(encoding="utf-8")
    pairs, _, _ = de.autoops_pairs()
    units = load_units("autoops", llm.model, "generate")
    for pair in de.evenly(pairs, limit):
        if pair["query"] in units:
            continue
        chunks = [("relevant", pair["relevant"]), ("distractor", pair["distractor"])]
        chunks = [(k, c) for k, c in (chunks if pair["idx"] % 2 == 0 else chunks[::-1]) if c is not None]
        context = "\n\n".join(f"[{i}] [{c['source']} · {c['section']}]\n{c['text']}" for i, (_, c) in enumerate(chunks, 1))
        user = prompt.replace("{{questions}}", f"1. {pair['query']}").replace("{{context}}", context)
        t0 = time.perf_counter()
        answer = llm.generate(llm.render(None, user, ""), GRADE_SCHEMA)
        ms = (time.perf_counter() - t0) * 1000
        verdicts = {}
        for item in answer.get("chunks") or []:
            if isinstance(item, dict) and isinstance(item.get("index"), int):
                verdicts[item["index"]] = item.get("verdict")
        rows = []
        for i, (kind, chunk) in enumerate(chunks, 1):
            got = pick(verdicts.get(i), de.GRADE_VERDICTS)
            rows.append({"query": pair["query"], "category": pair["category"], "kind": kind, "section": f"{chunk['source']} · {chunk['section']}",
                         "got": got, "p": None, "ms": ms / len(chunks), "strict": got == ("SUFFICIENT" if kind == "relevant" else "INSUFFICIENT"),
                         "ok": got in ("SUFFICIENT", "AMBIGUOUS") if kind == "relevant" else got == "INSUFFICIENT"})
        units[pair["query"]] = {"rows": rows}
        save_units("autoops", llm.model, units, "generate")
        print(f"  autoops idx {pair['idx']:3d} " + " ".join(f"{r['kind'][:3]}={r['got'][:4]}({'ok' if r['ok'] else 'XX'})" for r in rows) + f" {ms:6.0f} ms", flush=True)


def probe(llm):
    cases = router_cases()
    empty = [(i, c) for i, c in enumerate(cases) if not c.get("state") or not any((c.get("state") or {}).values())]
    (i1, c1), (i2, c2) = empty[0], empty[1]
    for label, (i, c) in (("A cold", (i1, c1)), ("A again", (i1, c1)), ("B warm", (i2, c2)), ("A after B", (i1, c1))):
        system, user, _ = de.router_input(c)
        llm.calls.clear()
        t0 = time.perf_counter()
        got, probs, mass = llm.classify(llm.render(system, user, '{"intent": "'), list(de.INTENTS))
        ms = (time.perf_counter() - t0) * 1000
        call = llm.calls[0]
        print(f"  {label:10s} case #{i:3d}: {ms:7.0f} ms total, {len(llm.calls)} call(s), prompt_eval {call['prompt_tokens']} tok in "
              f"{call['prompt_ms']:.0f} ms, load {call['load_ms']:.0f} ms -> {got} p={probs.get(got, 0):.2f} mass={mass:.2f} "
              f"(expected {c['expectedIntent']})", flush=True)


def reference_ok(task, model):
    units = de.load_units(task, model)
    if task == "autoops":
        out = {}
        for q, u in units.items():
            for r in u.get("rows", []):
                out[(q, r["kind"])] = r["ok"]
        if not out and de.results_path(task, model).is_file():
            for r in json.loads(de.results_path(task, model).read_text(encoding="utf-8")).get("rows", []):
                out[(r["query"], r["kind"])] = r["ok"]
        return out
    return {k: v["ok"] for k, v in units.items()}


def local_rows(task, model, mode="logprob"):
    units = load_units(task, model, mode)
    if task == "autoops":
        return {(q, r["kind"]): r for q, u in units.items() for r in u["rows"]}
    return units


def report():
    print("| tarea | modelo | modo | aciertos | mediana ms |")
    print("|---|---|---|---|---|")
    for task in ("router", "verifier", "autoops"):
        for model in MODELS:
            for mode in METHODS:
                rows = local_rows(task, model, mode)
                if rows:
                    ms = sorted(r["ms"] for r in rows.values())
                    ok = sum(r["ok"] for r in rows.values())
                    print(f"| {task} | {short(model)} | {mode} | {ok}/{len(rows)} ({ok / len(rows):.0%}) | {ms[len(ms) // 2]:.0f} |")
    for task in ("router", "verifier", "autoops"):
        refs = {m: reference_ok(task, m) for m in REFERENCES[task]}
        for model in MODELS:
            for mode in METHODS:
                rows = local_rows(task, model, mode)
                if not rows:
                    continue
                keys = list(rows)
                line = f"{task:9s}{short(model):8s}{mode:9s}"
                for ref, ref_ok in refs.items():
                    common = [k for k in keys if k in ref_ok]
                    if common:
                        line += f" | mismos casos {ref}: {sum(ref_ok[k] for k in common)}/{len(common)} vs local {sum(rows[k]['ok'] for k in common)}/{len(common)}"
                print(line)
                if task == "router":
                    other = sum(r["expectedIntent"] == "OTHER" and r.get("expectedConfirmation") in (None, "NONE") for r in rows.values())
                    print(f"           baseline 'siempre OTHER' en estos casos: {other}/{len(keys)}")
                if mode != "logprob":
                    continue
                strong = refs[REFERENCES[task][0]]
                ranked = sorted(keys, key=lambda k: rows[k]["p"] if rows[k]["p"] is not None else 0)
                for share in (0.1, 0.2, 0.3, 0.5):
                    n = round(len(ranked) * share)
                    escalated, kept = ranked[:n], ranked[n:]
                    if all(k in strong for k in escalated):
                        total = sum(rows[k]["ok"] for k in kept) + sum(strong[k] for k in escalated)
                        kept_ok = sum(rows[k]["ok"] for k in kept)
                        print(f"           escala {share:.0%} menos seguro ({n}) a {REFERENCES[task][0]}: {total}/{len(ranked)} "
                              f"({total / len(ranked):.0%}); retenidos {kept_ok}/{len(kept)}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", nargs="+", choices=MODELS)
    parser.add_argument("--task", nargs="+", choices=("router", "verifier", "autoops"), default=["router", "verifier", "autoops"])
    parser.add_argument("--limit", type=int)
    parser.add_argument("--ollama-url", default="http://localhost:14434")
    parser.add_argument("--probe", action="store_true", help="cold/warm latency on two router cases with the same empty state")
    parser.add_argument("--mode", choices=tuple(METHODS), default="logprob")
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    if args.report:
        report()
        return
    runners = {"logprob": {"router": run_router, "verifier": run_verifier, "autoops": run_autoops},
               "generate": {"router": gen_router, "verifier": gen_verifier, "autoops": gen_autoops}}
    for model in args.model or parser.error("--model is required"):
        llm = Ollama(args.ollama_url, model)
        if args.probe:
            print(f"=== probe · {model}")
            probe(llm)
            continue
        for task in args.task:
            print(f"=== {task} · {model} · {args.mode}", flush=True)
            runners[args.mode][task](llm, args.limit)


if __name__ == "__main__":
    main()
