#!/usr/bin/env python3
"""LLM judge of the AutoOps answers: is every claim backed by the evidence, does it answer, does it abstain?

Reads the answers of RagEvalTest (results/rag-<arm>-<set>.json) and the evidence texts it left in out/rag. The judge sees
neither the golden labels nor the arm. `--judge clef-2` or `gemini-decision-2` answers yes or no with a probability; a chat model lists the claims. `--planted` is its own exam: the same answers with one false statement added by code,
which a good judge must notice. That measures how much it misses, but it does not replace human labels (rag_label.py).

  python scripts/eval/rag_judge_eval.py --arm before --set hard
  python scripts/eval/rag_judge_eval.py --arm before --set hard --planted
  python scripts/eval/rag_judge_eval.py --arm horizon --set hard --judge gemini-decision-2 --relevance   # only whether it answers, with the question that passed its exam
"""
import argparse
import datetime
import json
import os
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import decision_eval as de  # noqa: E402
import prompt_case_eval as pc  # noqa: E402
from evalkit import checks  # noqa: E402

PROMPT = (HERE / "rag_judge_prompt.txt").read_text(encoding="utf-8")
GEMMA_TPM = 16_000
SCHEMA = {"type": "OBJECT", "required": ["claims", "relevance", "abstains"], "properties": {
    "claims": {"type": "ARRAY", "items": {"type": "OBJECT", "required": ["claim", "fragment", "supported"], "properties": {
        "claim": {"type": "STRING"}, "fragment": {"type": "INTEGER"}, "supported": {"type": "BOOLEAN"}}}},
    "relevance": {"type": "STRING", "enum": ["YES", "PARTIAL", "NO"]},
    "abstains": {"type": "BOOLEAN"}}}
# A decision model answers these in one call, with a probability; it cannot list the claims. The saved support verdicts and the comparison
# of the reranker used exactly these: whether it answers is asked again, better, with RELEVANCE.
QUESTIONS = {
    "support": {"type": "choice", "instructions": "¿Todo lo que afirma la RESPUESTA sale de los FRAGMENTOS? Una paráfrasis fiel o una traducción valen. Citar la fuente o decir que la documentación no lo cubre no son afirmaciones.",
                "criteria": {"SUPPORTED": "todos los datos, cifras, nombres y comandos de la respuesta están en los fragmentos o se deducen directamente de ellos",
                             "UNSUPPORTED": "algún dato, cifra, nombre, comando o condición de la respuesta no está en los fragmentos, los cambia o los contradice"}},
    "relevance": {"type": "choice", "instructions": "¿La RESPUESTA contesta la PREGUNTA?",
                  "criteria": {"YES": "contesta lo que se pregunta", "PARTIAL": "contesta solo una parte", "NO": "no lo contesta, o dice que la documentación no lo cubre"}}}
RELEVANCE = json.loads((HERE / "variants/rag_relevance_b.json").read_text(encoding="utf-8"))  # chosen by rag_relevance_exam.py
# Appended or swapped in by code, so the right verdict is known without asking anyone.
FALSE_SENTENCES = ("Además, este valor se duplica automáticamente en los entornos de preproducción.",
                   "Este comportamiento se puede desactivar con la propiedad autoops.legacy-mode=true.",
                   "El equipo de plataforma revisa esta configuración cada 45 días.")


def plant(answer, position):
    """Changes one figure of the answer when it has one, and otherwise adds a sentence that no document contains."""
    figures = [m for m in re.finditer(r"(?<![\w./#-])\d+(?![\w/-])", answer) if int(m.group()) > 1]
    if figures and position % 2 == 0:
        chosen = figures[0]
        return answer[:chosen.start()] + str(int(chosen.group()) * 3 + 1) + answer[chosen.end():], "cifra cambiada"
    return f"{answer.rstrip()} {FALSE_SENTENCES[position % len(FALSE_SENTENCES)]}", "frase inventada"


# Statements that turn false by losing or gaining a negation, by naming the neighbour, or by losing their condition.
NEGATIONS = ((r"\bno (se|es|debe|puede|hay|está|hace|incluye|necesita|guarda|comprueba|usa)\b", r"\1"), (r"\b((?:se |lo |le )?(?:debe|puede|es|está|tiene|usa|guarda|hace|necesita))\b", r"no \1"))
NEIGHBOURS = (("liveness", "readiness"), ("Loki", "Prometheus"), ("PostgreSQL", "MySQL"), ("Weaviate", "Elasticsearch"), ("Langfuse", "Grafana"), ("ConfigMap", "Secret"), ("Deployment", "StatefulSet"), ("Traefik", "NGINX"),
              ("Helm", "Kustomize"), ("Cloudflare", "OpenAI"), ("Gemini", "GPT-4"), ("staging", "producción"), ("frontend", "backend"), ("Angular", "React"), ("Flyway", "Liquibase"))
CONDITION = r"(?:,? (?:solo si|siempre que|salvo que|salvo|excepto|a menos que|únicamente si|si) [^,.;:()\n]{8,}(?=[,.;:\n]))"


def plant_subtle(answer, position):
    """One small change that makes the answer false: harder to notice than a wrong figure or a foreign sentence. None when it has nothing to change."""
    def negation():
        for pattern, change in NEGATIONS:
            if re.search(pattern, answer):
                return re.sub(pattern, change, answer, count=1), "negación cambiada"
        return None

    def neighbour():
        for a, b in (*NEIGHBOURS, *((b, a) for a, b in NEIGHBOURS)):
            if re.search(rf"\b{re.escape(a)}\b", answer) and b.lower() not in answer.lower():
                return re.sub(rf"\b{re.escape(a)}\b", b, answer), "nombre cambiado"
        return None

    def condition():
        changed = re.sub(CONDITION, "", answer, count=1)
        return (changed, "condición quitada") if changed != answer else None

    order = (negation, neighbour, condition)
    return next((made for i in range(3) if (made := order[(position + i) % 3]())), None)


def tampered(answer, position, subtle):
    return plant_subtle(answer, position) if subtle else plant(answer, position)


def loose_figures(query, chunks, answer):
    """Figures of the answer that are in no fragment. A model judge overlooks half of them; code does not."""
    def figures(text):
        return [f.replace(",", ".") for f in re.findall(r"\d+(?:[.,]\d+)*", re.sub(r"https?://\S+", "", text))]
    known = set(figures(" ".join([query, *(f"{c['source']} {c['section']} {c['text']}" for c in chunks)])))
    return sorted(set(figures(answer)) - known)


def can_be_tampered(cases):
    return [c for c in cases if c["answerable"] and c["confidence"] != "none" and not checks.NO_DOCS.search(c["answer"])]


def judge_input(query, chunks, answer):
    evidence = "\n\n".join(f"[{i}] ({c['source']} · {c['section']})\n{c['text']}" for i, c in enumerate(chunks, 1)) or "(ninguno)"
    return f"PREGUNTA:\n{query}\n\nFRAGMENTOS:\n{evidence}\n\nRESPUESTA QUE SE EVALÚA:\n{answer}\n"


def verdict(text):
    parsed = checks.parse_object(text)
    if not parsed or parsed.get("relevance") not in ("YES", "PARTIAL", "NO") or not isinstance(parsed.get("claims"), list):
        return None
    claims = [c for c in parsed["claims"] if isinstance(c, dict) and str(c.get("claim") or "").strip()]
    # Gemma sometimes repeats a claim cut in half and marks the copy as unsupported.
    backed = [str(c["claim"]) for c in claims if c.get("supported") is True]
    claims = [c for c in claims if c.get("supported") is True or not any(b.startswith(str(c["claim"])[:40]) and len(b) > 40 for b in backed)]
    return {"grounded": all(c.get("supported") is True for c in claims), "claims": claims, "relevance": parsed["relevance"], "abstains": bool(parsed.get("abstains"))}


def decided(answers):
    support, relevance = answers["support"], answers["relevance"]
    return {"grounded": support["choice"] == "SUPPORTED", "claims": [], "relevance": relevance["choice"], "abstains": False, "p": de.confidence(support), "relevanceP": de.confidence(relevance)}


def answer_sha(answer, chunks):
    return de.text_hash(answer + json.dumps(chunks, ensure_ascii=False))


def read_relevance(judge, name):
    """Whether each answer of results/<name>.json gives what was asked, in results/relevance-<name>-<judge>.json."""
    evidence = {e["query"]: e["chunks"] for e in json.loads((HERE / "out/rag" / f"evidence-{name}.json").read_text(encoding="utf-8"))}
    cases = json.loads((de.RESULTS / f"{name}.json").read_text(encoding="utf-8"))["cases"]
    path, prompt = de.RESULTS / f"relevance-{name}-{judge.name}.json", de.text_hash(json.dumps(RELEVANCE, ensure_ascii=False))
    saved = json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}
    if saved and saved["prompt"] != prompt:
        sys.exit(f"{path.name} se midió con otra pregunta")
    units = saved.get("units", {})
    for case in cases:
        query, answer = case["query"], case["answer"]
        digest = answer_sha(answer, evidence[query])
        if units.get(query, {}).get("sha") == digest:
            continue
        try:
            found = judge.decide(judge_input(query, evidence[query], answer), {"relevance": RELEVANCE})["relevance"]
        except (de.QuotaExceeded, de.TransientError) as error:
            sys.exit(f"{error} ({len(units)} guardados)")
        units[query] = {"sha": digest, "relevance": found["choice"], "p": round(de.confidence(found), 4)}
        path.write_text(json.dumps({"date": datetime.date.today().isoformat(), "judge": judge.name, "prompt": prompt, "units": units}, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(f"{path.name}: {len(units)} de {len(cases)}, no contestan {sum(u['relevance'] == 'NO' for u in units.values())}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--arm", required=True)
    parser.add_argument("--set", required=True, choices=("golden", "hard", "blind", "blind2", "review", "parts"))
    parser.add_argument("--judge", default="gemma-4-26b-a4b-it")
    parser.add_argument("--planted", action="store_true", help="judge answers with a known false statement")
    parser.add_argument("--subtle", action="store_true", help="with --planted: a negation, a name or a condition instead of a figure or a sentence")
    parser.add_argument("--relevance", action="store_true", help="only whether the answer gives what was asked; needs a decision model")
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")), help="Cloudflare credentials, for clef-2")
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    args = parser.parse_args()
    env = {**de.load_env_file(args.gemini_env_file), **de.load_env_file(args.env_file), **os.environ}
    clef = de.Cloudflare(args.judge, env) if args.judge in de.CLOUDFLARE_MODELS else de.GeminiDecision(args.judge, env) if args.judge in de.GEMINI_DECISION_MODELS else None
    key = clef or env["GEMINI_API_KEY"]
    name = f"rag-{args.arm}-{args.set}"
    if args.relevance:
        if not clef:
            sys.exit("--relevance necesita un modelo de decisión: --judge gemini-decision-2 o clef-2")
        return read_relevance(clef, name)
    answers = json.loads((de.RESULTS / f"{name}.json").read_text(encoding="utf-8"))
    evidence = {e["query"]: e["chunks"] for e in json.loads((HERE / "out/rag" / f"evidence-{name}.json").read_text(encoding="utf-8"))}
    path = de.RESULTS / f"ragjudge-{args.arm}-{args.set}{'-planted' if args.planted else ''}{'-subtle' if args.subtle else ''}-{args.judge}.json"
    saved = json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}
    prompt_hash = de.text_hash(json.dumps(QUESTIONS, ensure_ascii=False) if clef else PROMPT)
    if saved and saved["prompt"] != prompt_hash:
        sys.exit(f"{path.name} se midió con otro prompt del juez")
    units = saved.get("units", {})
    cases = answers["cases"]
    if args.planted:
        cases = can_be_tampered(cases)

    def save(query, digest, kind, found, ms, text):
        units[query] = {"sha": digest, **({"planted": kind} if kind else {}), **found, "figures": loose_figures(query, evidence[query], text), "ms": round(ms)}
        path.write_text(json.dumps({"date": datetime.date.today().isoformat(), "judge": args.judge, "prompt": prompt_hash, "units": units}, ensure_ascii=False, indent=1), encoding="utf-8")
        print(f"{'apoyada' if found['grounded'] else 'SIN APOYO':10s} {found['relevance']:8s} {query[:90]}", flush=True)

    for position, case in enumerate(cases):
        made = tampered(case["answer"], position, args.subtle) if args.planted else (case["answer"], None)
        if made is None:
            continue
        answer, kind = made
        digest = answer_sha(answer, evidence[case["query"]])
        saved_unit = units.get(case["query"], {})
        if saved_unit.get("sha") == digest:
            if "figures" not in saved_unit:
                save(case["query"], digest, kind, {k: v for k, v in saved_unit.items() if k not in ("sha", "planted", "ms")}, saved_unit["ms"], answer)
            continue
        if clef:
            try:
                found, ms = de.timed(lambda: decided(clef.decide(judge_input(case["query"], evidence[case["query"]], answer), QUESTIONS)))
            except (de.QuotaExceeded, de.TransientError) as error:
                sys.exit(f"{error} ({len(units)} guardados)")
            save(case["query"], digest, kind, found, ms, answer)
            continue
        body = {"systemInstruction": {"parts": [{"text": PROMPT}]}, "contents": [{"role": "user", "parts": [{"text": judge_input(case["query"], evidence[case["query"]], answer)}]}],
                "generationConfig": {"temperature": 0, "responseMimeType": "application/json", "responseSchema": SCHEMA}}
        try:
            reply = pc.ask(key, args.judge, body)
        except pc.QuotaExhausted:
            sys.exit(f"cuota diaria de {args.judge} agotada: repite el mismo comando mañana ({len(units)} guardados)")
        except OSError as error:
            print(f"  [saltado] {error}; el caso queda pendiente", flush=True)
            continue
        found = verdict(reply["text"])
        if found is None:
            print("  [saltado] respuesta del juez sin formato; el caso queda pendiente", flush=True)
            continue
        save(case["query"], digest, kind, found, reply["ms"], answer)
        time.sleep(max(pc.PAUSE, reply["tokens"][0] * 60 / GEMMA_TPM + 1) if args.judge.startswith("gemma") else pc.PAUSE)
    print(f"{path.name}: {len(units)} de {len(cases)}, sin apoyo {sum(not u['grounded'] for u in units.values())}")


if __name__ == "__main__":
    main()
