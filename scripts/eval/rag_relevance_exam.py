#!/usr/bin/env python3
"""Exam of the other question put to the judge of the RAG answers: does the answer address what was asked?

rag_relevance_cases.json holds the cases, their labels and the criterion, written before any judge read them. The current wording and
the ones in variants/rag_relevance_*.json go in the same call. `dev` chooses the wording and `test` measures it once. `confirm` compares, on
other cases, the current wording and the chosen one as they are really asked: the first next to the support, the second alone.

  python scripts/eval/rag_relevance_exam.py --split dev --judge gemini-decision-2
  python scripts/eval/rag_relevance_exam.py --report
"""
import argparse
import datetime
import json
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import decision_eval as de  # noqa: E402
import rag_judge_eval as rj  # noqa: E402
from evalkit import load, stats  # noqa: E402

CASES = HERE / "rag_relevance_cases.json"
SPLITS = ("dev", "test", "confirm")
CHOSEN = "b"
JUDGES = ("gemini-decision-2", "gemini-decision-1", "clef-2")
# Frozen here: the exam compares against the question as it was when the cases were written.
FIRST = {"type": "choice", "instructions": "¿La RESPUESTA contesta la PREGUNTA?",
         "criteria": {"YES": "contesta lo que se pregunta", "PARTIAL": "contesta solo una parte", "NO": "no lo contesta, o dice que la documentación no lo cubre"}}


def wordings():
    return {"actual": FIRST, **{p.stem[-1]: load.read_json(p) for p in sorted((HERE / "variants").glob("rag_relevance_?.json"))}}


def store(split, judge):
    return de.RESULTS / f"relevanceexam-{split}-{judge}.json"


def ask(judge, split, text):
    """{wording: answer} of one case."""
    if split != "confirm":
        return judge.decide(text, {"support": rj.QUESTIONS["support"], **wordings()})
    return {"actual": judge.decide(text, {"support": rj.QUESTIONS["support"], "relevance": FIRST})["relevance"], CHOSEN: judge.decide(text, {"relevance": wordings()[CHOSEN]})["relevance"]}


def run(split, name, env, max_neurons):
    judge = de.GeminiDecision(name, env) if name in de.GEMINI_DECISION_MODELS else de.Cloudflare(name, env, max_neurons)
    data, asked, path = load.read_json(CASES), {"support": rj.QUESTIONS["support"], **wordings()}, store(split, name)
    shape = de.text_hash(json.dumps(asked, ensure_ascii=False))
    saved = load.read_json(path) if path.is_file() else {}
    if saved and saved["prompt"] != shape:
        sys.exit(f"{path.name} se midió con otras preguntas")
    units = saved.get("units", {})
    for c in (c for c in data["cases"] if c["split"] == split):
        text = rj.judge_input(c["query"], [data["texts"][ref] for ref in c["chunks"]], c["answer"])
        key, digest = f"{c['query']}|{c['answer'][:40]}", de.text_hash(text)
        if units.get(key, {}).get("sha") == digest:
            continue
        if judge.over_budget():
            print("tope de neuronas alcanzado: repite el comando otro día")
            break
        try:
            answers, ms = de.timed(ask, judge, split, text)
        except (de.QuotaExceeded, de.TransientError) as error:
            print(f"PARADA: {error}")
            break
        units[key] = {"sha": digest, "kind": c["kind"], "label": c["label"], "said": {w: answers[w]["choice"] for w in answers},
                      "p": {w: {k: round(v, 4) for k, v in answers[w]["probabilities"].items()} for w in answers if w != "support"}, "ms": round(ms)}
        path.write_text(json.dumps({"date": datetime.date.today().isoformat(), "judge": name, "prompt": shape, "units": units}, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(f"{path.name}: {len(units)} casos, {judge.tokens} tokens")


def right(unit, wording):
    """Only NO makes an answer fail in evalkit.rag.outcome, so a PARTIAL taken for a YES is not a mistake here."""
    return (unit["said"][wording] == "NO") == (unit["label"] == "NO")


def report():
    for split in SPLITS:
        for judge in JUDGES:
            if not store(split, judge).is_file():
                continue
            units = load.read_json(store(split, judge))["units"]
            asked = [w for w in wordings() if w in next(iter(units.values()))["said"]]
            kinds = list(dict.fromkeys(u["kind"] for u in units.values()))
            print(f"\n{split} · {judge} · {len(units)} casos\n\n| Pregunta | Acierta (NO frente al resto) | {' | '.join(kinds)} | Buenas rechazadas | Malas aceptadas | Etiqueta exacta | Frente a la actual |\n|---|---|{'---|' * (len(kinds) + 4)}")
            for w in asked:
                ok = sum(right(u, w) for u in units.values())
                low, high = stats.wilson(ok, len(units))
                by = [[right(u, w) for u in units.values() if u["kind"] == kind] for kind in kinds]
                good, bad = ([u for u in units.values() if (u["label"] == "NO") == is_bad] for is_bad in (False, True))
                gained, lost = (sum(right(u, w) == won and right(u, "actual") != won for u in units.values()) for won in (True, False))
                print(f"| {w} | {ok}/{len(units)} ({low:.0%}-{high:.0%}) | {' | '.join(f'{sum(b)}/{len(b)}' for b in by)} | {sum(not right(u, w) for u in good)}/{len(good)} | {sum(not right(u, w) for u in bad)}/{len(bad)} "
                      f"| {sum(u['said'][w] == u['label'] for u in units.values())}/{len(units)} | +{gained} −{lost}, p = {stats.mcnemar(gained, lost):.4f} |")
            for w in asked:
                for key, u in units.items():
                    if not right(u, w):
                        print(f"  {w} · {u['kind']} · dice {u['said'][w]} (P(NO) = {u['p'][w]['NO']}): {key}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--split", choices=SPLITS, default="dev")
    parser.add_argument("--judge", choices=JUDGES)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--max-neurons", type=float, default=5000)
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    args = parser.parse_args()
    if args.judge:
        run(args.split, args.judge, {**de.load_env_file(args.gemini_env_file), **de.load_env_file(args.env_file), **os.environ}, args.max_neurons)
    if args.report:
        report()


if __name__ == "__main__":
    main()
