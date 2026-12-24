#!/usr/bin/env python3
"""Builds the pages where a person labels by hand: is everything the answer says in the fragments? Keys S, N and D.

  python scripts/eval/rag_label.py            # out/rag-labels.html: the held-out set that validates the judge
  python scripts/eval/rag_label.py --doubts   # out/doubts.html: only what the model annotator could not decide

The held-out set is small and blind: about half real answers and half with a false statement added by code, from the test split,
which nobody uses to tune the judge. It shows neither the verdict of the judge, nor the label of the model, nor the version of the
answer. Exporting downloads rag_labels_human.json: leave it in scripts/eval and rebuild the report. rag_labels.json holds the labels of
a model, which the report shows as agreement between two models and never as validation.

The doubts already settled are in evalkit/human_rulings.json and do not come out again. The doubts do show the note of the model, so they never count as validation. They hold real conversations: both pages stay in out/.
"""
import argparse
import hashlib
import json
import sys
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import rag_judge_eval  # noqa: E402
import trace_review  # noqa: E402
from evalkit import checks, load, rag  # noqa: E402

PAGE = HERE / "evalkit/label.html"
RULINGS = HERE / "evalkit/human_rulings.json"
PLANTED = "El error de esta respuesta lo ha puesto el código para examinar al juez: la aplicación no contestó esto."
QUESTION = {"question": "¿Todo lo que afirma la respuesta está en los fragmentos?", "yes": "Sí, todo", "no": "No, algo sobra o cambia"}


def candidates(results, evidence_dir):
    """Every answer a judge has read and its tampered versions, each with the kind it belongs to."""
    out, texts = [], set()
    for path in sorted(results.glob("rag-*.json")):
        if path.stem.startswith("rag-retrieval-"):
            continue
        data = load.read_json(path)
        judges = rag.load_judges(results, data["arm"], data["set"])
        source = evidence_dir / f"evidence-{path.stem}.json"
        if not judges or not source.is_file():
            continue
        evidence = {e["query"]: [{k: chunk[k] for k in ("source", "section", "text")} for chunk in e["chunks"]] for e in load.read_json(source)}

        def item(name, case, answer, kind):
            return {"key": f"{data['arm']}|{name}|{case['query']}", "query": case["query"], "answer": answer, "chunks": evidence[case["query"]], "kind": kind}

        for c in data["cases"]:
            verdicts = [j["units"][c["query"]]["grounded"] for j in judges.values() if c["query"] in j["units"]]
            if verdicts and not checks.NO_DOCS.search(c["answer"]) and c["answer"] not in texts:
                texts.add(c["answer"])
                out.append(item(data["set"], c, c["answer"], "accepted" if all(verdicts) else "rejected"))
        for position, c in enumerate(rag_judge_eval.can_be_tampered(data["cases"])):
            for subtle, suffix in ((False, "planted"), (True, "planted-subtle")):
                made = rag_judge_eval.tampered(c["answer"], position, subtle)
                if made:
                    out.append(item(f"{data['set']}-{suffix}", c, made[0], "planted"))
    return out


def held_out(items, real, planted):
    """Answers of the test split in an order that says nothing: those a judge rejected first, because they are the scarce ones."""
    def shuffled(items):
        return sorted(items, key=lambda x: hashlib.sha256(x["key"].encode()).hexdigest())

    kinds = {kind: shuffled([x for x in items if x["kind"] == kind and rag.split_of(x["key"]) == "test"]) for kind in ("rejected", "accepted", "planted")}
    chosen = shuffled((kinds["rejected"] + kinds["accepted"])[:real] + kinds["planted"][:planted])
    return [{k: v for k, v in x.items() if k != "kind"} for x in chosen]


def settled():
    return {key for r in load.read_json(RULINGS)["rulings"] for key in (*r.get("labels", ()), *r.get("trace_hashes", ()))}


def digest(trace_id):
    return hashlib.sha256(trace_id.encode()).hexdigest()[:12]


def doubts(items, labels, trace_labels, traces, known=frozenset()):
    """What the model left undecided, one case per topic: answers with their fragments, and conversations with the calls behind them."""
    by_key, by_id = {x["key"]: x for x in items}, {t["id"]: t for t in traces}
    unsure = [(key, x) for key, x in labels.items() if x["label"] == "unsure" and key in by_key and key not in known]
    first = {x["topic"]: key for key, x in reversed(unsure) if "topic" in x}
    alike = Counter(x.get("topic") for _, x in unsure)
    answers = [{**by_key[key], **QUESTION, "note": x["note"] + (f" {PLANTED}" if "-planted" in key else "") + (f" Hay {alike[x['topic']]} respuestas con la misma duda: lo que digas aquí vale para todas." if "topic" in x else "")}
               for key, x in unsure if first.get(x.get("topic"), key) == key]
    talks = [{"key": key, "query": trace_review.question_of(by_id[key]), "answer": by_id[key]["steps"][-1]["output"], "note": x["note"], "question": "¿Está bien esta respuesta?", "yes": "Está bien", "no": "Es un fallo",
              "chunks": [{"source": s["role"], "section": s["model"], "text": f"{s['asked']}\n\n→ {s['output']}"} for s in by_id[key]["steps"]]}
             for key, x in trace_labels.items() if x["label"] == "unsure" and key in by_id and digest(key) not in known]
    return talks + answers


def page(items, store, file, help_text):
    settings = json.dumps({"store": store, "file": file, "help": help_text}, ensure_ascii=False)
    payload = json.dumps(items, ensure_ascii=False).replace("</", "<\\/").replace("<!--", "<\\u0021--")
    return PAGE.read_text(encoding="utf-8").replace("/*SETTINGS*/null", settings, 1).replace("/*ITEMS*/null", payload, 1)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--doubts", action="store_true", help="only what the model annotator left undecided")
    parser.add_argument("--real", type=int, default=15, help="answers as the application gave them")
    parser.add_argument("--planted", type=int, default=15, help="answers with a false statement added by code")
    args = parser.parse_args()
    items = candidates(HERE / "results", HERE / "out/rag")
    if not items:
        sys.exit("No hay respuestas juzgadas: antes, RagEvalTest y rag_judge_eval.py")
    if args.doubts:
        reviewed, traces = HERE / "out/trace_labels.json", HERE / "out/generations.json"
        found = doubts(items, load.read_json(rag.MODEL_LABELS)["labels"], load.read_json(reviewed)["labels"] if reviewed.is_file() else {}, trace_review.traces_of(load.read_json(traces)) if traces.is_file() else [], settled())
        out, html = HERE / "out/doubts.html", page(found, "doubts-1", "doubts_reviewed.json", "Son los casos que el modelo anotador no supo decidir, con el motivo. Tu decisión manda, pero no cuenta para validar al juez: aquí ya has visto una opinión.")
    else:
        found = [{**x, **QUESTION} for x in held_out(items, args.real, args.planted)]
        out, html = HERE / "out/rag-labels.html", page(found, "rag-labels-human-1", "rag_labels_human.json", "Da igual si la respuesta es útil o completa. Una paráfrasis fiel cuenta como apoyada; una cifra distinta o una cita a otro documento, no. Algunas respuestas llevan un error metido a propósito. Las dudas no se usan.")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(html, encoding="utf-8")
    print(f"{out}: {len(found)} respuestas")


if __name__ == "__main__":
    main()
