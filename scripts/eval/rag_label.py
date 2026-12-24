#!/usr/bin/env python3
"""Builds the page where a person labels the AutoOps answers: is everything it says in the fragments? Keys S, N and D.

Labelling the judge is what tells whether its verdicts can be trusted. The page shows neither the verdict of the judge nor
the version of the answer. Real answers are nearly always right, so it also mixes in answers with a false statement added by
code: without wrong ones nobody can tell whether the judge notices them. The report splits the labels by a hash into train, dev and test, and only quotes test. It keeps the progress in the browser. "Exportar" downloads rag_labels.json: leave it in scripts/eval and rebuild the report.

  python scripts/eval/rag_label.py            # out/rag-labels.html
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import rag_judge_eval  # noqa: E402
from evalkit import checks, load, rag  # noqa: E402

PAGE = HERE / "evalkit/label.html"


def pick(results, evidence_dir, accepted, planted):
    """Every answer some judge rejected and as many accepted and tampered ones as asked, in an order that says nothing."""
    rejected, passed, tampered, texts = [], [], [], set()
    for path in sorted(results.glob("rag-*.json")):
        if path.stem.startswith("rag-retrieval-"):
            continue
        data = load.read_json(path)
        judges = rag.load_judges(results, data["arm"], data["set"])
        source = evidence_dir / f"evidence-{path.stem}.json"
        if not judges or not source.is_file():
            continue
        evidence = {e["query"]: e["chunks"] for e in load.read_json(source)}
        for c in data["cases"]:
            verdicts = [j["units"][c["query"]]["grounded"] for j in judges.values() if c["query"] in j["units"]]
            if not verdicts or checks.NO_DOCS.search(c["answer"]) or c["answer"] in texts:
                continue
            texts.add(c["answer"])
            item = {"key": f"{data['arm']}|{data['set']}|{c['query']}", "query": c["query"], "answer": c["answer"],
                    "chunks": [{k: chunk[k] for k in ("source", "section", "text")} for chunk in evidence[c["query"]]]}
            (passed if all(verdicts) else rejected).append(item)
        for position, c in enumerate(rag_judge_eval.can_be_tampered(data["cases"])):
            for subtle, suffix in ((False, "planted"), (True, "planted-subtle")):
                made = rag_judge_eval.tampered(c["answer"], position, subtle)
                if made:
                    tampered.append({"key": f"{data['arm']}|{data['set']}-{suffix}|{c['query']}", "query": c["query"], "answer": made[0],
                                     "chunks": [{k: chunk[k] for k in ("source", "section", "text")} for chunk in evidence[c["query"]]]})

    def shuffled(items):
        return sorted(items, key=lambda x: hashlib.sha256(x["key"].encode()).hexdigest())

    return shuffled(rejected + shuffled(passed)[:accepted] + shuffled(tampered)[:planted])


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--accepted", type=int, default=60, help="answers the judge accepted, to notice what it misses")
    parser.add_argument("--planted", type=int, default=35, help="answers with a false statement added by code")
    parser.add_argument("--out", type=Path, default=HERE / "out/rag-labels.html")
    args = parser.parse_args()
    items = pick(HERE / "results", HERE / "out/rag", args.accepted, args.planted)
    if not items:
        sys.exit("No hay respuestas juzgadas: antes, RagEvalTest y rag_judge_eval.py")
    payload = json.dumps(items, ensure_ascii=False).replace("</", "<\\/").replace("<!--", "<\\u0021--")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(PAGE.read_text(encoding="utf-8").replace("/*ITEMS*/null", payload, 1), encoding="utf-8")
    print(f"{args.out}: {len(items)} respuestas")


if __name__ == "__main__":
    main()
