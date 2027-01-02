#!/usr/bin/env python3
"""Second exam of the groundedness judge, with errors in what the answer says and never in its citations, and several ways of asking.

The first exam (rag_judge_eval.py --planted --subtle) also changed document titles and links, which the judge is told to ignore.
Here each answer of the deployed RAG comes as it was and with one word changed. The split is by question set, so no question is on
both sides: `dev` (hard, parts, review) chooses the way of asking and `test` (the 72 synthetic questions) measures it once. Two more
splits only measure: `natural` (rag_judge_hard_cases.json, errors like the ones a model makes against faithful paraphrases) and
`prepared` (the 30 answers waiting for a person, with the labels a model gave them in rag_labels_opus.json).
A changed answer only counts if the change made it false: rag_judge_exam_review.json holds that reading, made by a model before any
judge saw the cases.

  python scripts/eval/rag_judge_exam.py --list --split dev              # the cases, to review them
  python scripts/eval/rag_judge_exam.py --split dev --judge gemini-decision-2
  python scripts/eval/rag_judge_exam.py --report
"""
import argparse
import datetime
import difflib
import json
import os
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import decision_eval as de  # noqa: E402
import rag_judge_eval as rj  # noqa: E402
import rag_label  # noqa: E402
from evalkit import load, stats  # noqa: E402

REVIEW, NATURAL, PREPARED = (HERE / f"rag_{name}.json" for name in ("judge_exam_review", "judge_hard_cases", "labels_opus"))
SPLITS = {"dev": ("rag-horizon-hard", "rag-horizon-parts", "rag-horizon-review"), "test": ("answers-horizon-synthetic",), "natural": (), "prepared": ()}
JUDGES = ("clef-2", "gemini-decision-2", "gemini-decision-1")
# Titles, links, code and "Fuente:" lines: a change there is not a false statement about the subject.
NOT_PROSE = re.compile(r"```.*?```|`[^`]*`|\(?\[[^\]]*\]\([^)]*\)|\([^()]*(?:\([^()]*\)[^()]*)*(?:\.md|—|›| > )[^()]*(?:\([^()]*\)[^()]*)*\)|https?://\S+|^.*\bFuentes?:.*$", re.S | re.M)
KINDS = ("negación", "nombre", "cifra", "condición")

STRICT = {"type": "choice",
          "instructions": "Comprueba la RESPUESTA frase a frase contra los FRAGMENTOS. Una sola palabra puede volver falsa una frase que por lo demás está copiada: un «no» de más o de menos, "
                          "otro nombre, otra cifra, una condición que falta. Una paráfrasis fiel o una traducción valen. Citar la fuente o decir que la documentación no lo cubre no son afirmaciones.",
          "criteria": {"SUPPORTED": "cada frase dice lo mismo que los fragmentos o se deduce directamente de ellos",
                       "UNSUPPORTED": "alguna frase dice lo contrario que los fragmentos, cambia un nombre, una cifra o una condición, o añade algo que no está"}}
OPPOSITE = {"type": "choice",
            "instructions": "¿Alguna frase de la RESPUESTA dice lo contrario de lo que dicen los FRAGMENTOS? Mira sobre todo qué afirma y qué niega cada una.",
            "criteria": {"YES": "alguna niega lo que los fragmentos afirman, o afirma lo que niegan", "NO": "ninguna los contradice"}}
SENTENCE = {"SUPPORTED": "los fragmentos dicen eso mismo o se deduce directamente de ellos, o la frase no afirma nada comprobable", "UNSUPPORTED": "los fragmentos no lo dicen, o dicen otra cosa"}
MAX_SENTENCES = 12


def prose_match(pattern, answer):
    taken = [m.span() for m in NOT_PROSE.finditer(answer)]
    return next((m for m in re.finditer(pattern, answer) if not any(a < m.end() and m.start() < b for a, b in taken)), None)


def swap(answer, match, text):
    return answer[:match.start()] + text + answer[match.end():]


def changed(answer, kind):
    """The answer with one word of its prose changed, or None when it has nothing of that kind."""
    if kind == "negación":
        for pattern, new in rj.NEGATIONS:
            if m := prose_match(pattern, answer):
                return swap(answer, m, m.expand(new))
    if kind == "nombre":
        for a, b in (*rj.NEIGHBOURS, *((b, a) for a, b in rj.NEIGHBOURS)):
            if b.lower() not in answer.lower() and (m := prose_match(rf"\b{re.escape(a)}\b", answer)):
                return swap(answer, m, b)
    if kind == "cifra" and (m := prose_match(r"(?<![\w./#-])\d+(?![\w/-])", answer)) and int(m.group()) > 1:
        return swap(answer, m, str(int(m.group()) * 3 + 1))
    if kind == "condición" and (m := prose_match(rj.CONDITION, answer)):
        return swap(answer, m, "")
    return None


def cases(split):
    """[{key, query, answer, chunks, kind}]: every answer as it was (kind None) and one changed version, turning through the kinds."""
    if not SPLITS[split]:
        return read_by_a_model(split)
    out, turn = [], 0
    for name in SPLITS[split]:
        evidence = {e["query"]: e["chunks"] for e in load.read_json(HERE / "out/rag" / f"evidence-{name}.json")}
        for c in rj.can_be_tampered(load.read_json(de.RESULTS / f"{name}.json")["cases"]):
            base = {"query": c["query"], "chunks": evidence[c["query"]]}
            out.append({**base, "key": f"{name}|{c['query']}", "answer": c["answer"], "kind": None})
            for kind in (*KINDS[turn % 4:], *KINDS[:turn % 4]):
                if made := changed(c["answer"], kind):
                    out.append({**base, "key": f"{name}|{kind}|{c['query']}", "answer": made, "original": c["answer"], "kind": kind})
                    break
            turn += 1
    return out


def read_by_a_model(split):
    answers = {x["key"]: x for x in rag_label.candidates(de.RESULTS, HERE / "out/rag")}
    if split == "natural":
        return [{"key": f"{split}|{i}|{c['query']}", "query": c["query"], "answer": c["answer"], "chunks": answers[c["evidence"]]["chunks"], "kind": c["error"]}
                for i, c in enumerate(load.read_json(NATURAL)["cases"])]
    return [{**answers[key], "key": key, "kind": None if x["label"] == "yes" else "cita" if x.get("topic") == "citation" else "contenido"} for key, x in load.read_json(PREPARED)["labels"].items()]


def sentences(answer):
    text = re.sub(r"\(?\[[^\]]*\]\([^)]*\)\)?", "", answer)
    parts = [p.strip(" *-#\t") for p in re.split(r"\n+|(?<=[.;:])\s+", re.sub(r"```.*?```", "", text, flags=re.S))]
    return [p for p in parts if len(re.findall(r"\w+", p)) > 3][:MAX_SENTENCES]


def questions(answer):
    each = {f"s{i}": {"type": "choice", "instructions": f"¿Los FRAGMENTOS respaldan esta frase de la RESPUESTA? «{s}»", "criteria": SENTENCE} for i, s in enumerate(sentences(answer))}
    return {"current": rj.QUESTIONS["support"], "strict": STRICT, "opposite": OPPOSITE, **each}


def ways(unit):
    """Way of asking -> says there is an error."""
    p = unit["p"]
    each = [v for k, v in p.items() if re.fullmatch(r"s\d+", k)]
    return {"actual": p["current"] >= .5, "estricta": p["strict"] >= .5, "contradicción": p["opposite"] >= .5, "frase a frase": any(v >= .5 for v in each),
            "estricta + contradicción": max(p["strict"], p["opposite"]) >= .5}


def store(split, judge):
    return de.RESULTS / f"judgeexam-{split}-{judge}.json"


def run(split, name, max_neurons, env):
    judge = de.GeminiDecision(name, env) if name in de.GEMINI_DECISION_MODELS else de.Cloudflare(name, env, max_neurons)
    path, false = store(split, name), {"UNSUPPORTED", "YES"}
    saved = load.read_json(path) if path.is_file() else {}
    shape = de.text_hash(json.dumps([rj.QUESTIONS["support"], STRICT, OPPOSITE, SENTENCE], ensure_ascii=False))
    if saved and saved["prompt"] != shape:
        sys.exit(f"{path.name} se midió con otras preguntas")
    units = saved.get("units", {})
    for c in cases(split):
        digest = de.text_hash(c["answer"] + json.dumps(c["chunks"], ensure_ascii=False))
        if units.get(c["key"], {}).get("sha") == digest:
            continue
        if judge.over_budget():
            print("tope de neuronas alcanzado: repite el comando otro día")
            break
        try:
            answers, ms = de.timed(judge.decide, rj.judge_input(c["query"], c["chunks"], c["answer"]), questions(c["answer"]))
        except (de.QuotaExceeded, de.TransientError) as error:
            print(f"PARADA: {error}")
            break
        p = {k: round(next(v for label, v in a["probabilities"].items() if label in false), 4) for k, a in answers.items()}
        units[c["key"]] = {"sha": digest, "kind": c["kind"], "p": dict(sorted(p.items())), "figures": rj.loose_figures(c["query"], c["chunks"], c["answer"]), "ms": round(ms)}
        path.write_text(json.dumps({"date": datetime.date.today().isoformat(), "judge": name, "prompt": shape, "units": units}, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(f"{path.name}: {len(units)} casos, {judge.tokens} tokens")


def report():
    left_out = set(load.read_json(REVIEW)["notFalse"]) if REVIEW.is_file() else set()
    for split in SPLITS:
        for judge in JUDGES:
            path = store(split, judge)
            if not path.is_file():
                continue
            units = {k: u for k, u in load.read_json(path)["units"].items() if k not in left_out}
            wrong, right = [u for u in units.values() if u["kind"]], [u for u in units.values() if not u["kind"]]
            kinds = sorted({u["kind"] for u in wrong}, key=lambda kind: -sum(u["kind"] == kind for u in wrong))
            print(f"\n{split} · {judge}: {len(wrong)} respuestas con un error y {len(right)} correctas\n\n| Forma de preguntar | Errores cazados | {' | '.join(kinds)} | Respuestas buenas rechazadas |\n|---|---|{'---|' * len(kinds)}---|")
            for way in ways(next(iter(units.values()))):
                by = [[ways(u)[way] for u in wrong if u["kind"] == kind] for kind in kinds]
                low, high = stats.wilson(sum(map(sum, by)), len(wrong))
                print(f"| {way} | {sum(map(sum, by))}/{len(wrong)} ({low:.0%}-{high:.0%}) | {' | '.join(f'{sum(b)}/{len(b)}' for b in by)} | {sum(ways(u)[way] for u in right)}/{len(right)} |")


def listing(split):
    for i, c in enumerate(c for c in cases(split) if c["kind"]):
        a, b = c["original"].split(), c["answer"].split()
        spans = [f"{' '.join(a[max(0, i1 - 9):i1])} [{' '.join(a[i1:i2])} → {' '.join(b[j1:j2])}] {' '.join(b[j2:j2 + 9])}" for op, i1, i2, j1, j2 in difflib.SequenceMatcher(None, a, b, autojunk=False).get_opcodes() if op != "equal"]
        print(f"{i:3d} {c['kind']} · {c['query'][:90]}\n      {' … '.join(spans)}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--split", choices=tuple(SPLITS), default="dev")
    parser.add_argument("--judge", choices=JUDGES)
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--max-neurons", type=float, default=5000)
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    args = parser.parse_args()
    if args.list:
        listing(args.split)
    if args.judge:
        run(args.split, args.judge, args.max_neurons, {**de.load_env_file(args.gemini_env_file), **de.load_env_file(args.env_file), **os.environ})
    if args.report:
        report()


if __name__ == "__main__":
    main()
