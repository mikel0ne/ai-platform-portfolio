#!/usr/bin/env python3
"""Does gemini-decision-2 order better than Horizon and than the search alone, on questions that played no part in choosing it?

rag-golden-fresh.json: questions a model wrote from random fragments of the evaluation corpus that no other set targets (optimistic: the writer
had the fragment in front). The section must match exactly, because a root heading is a substring of all its subsections.

  python scripts/eval/rag_rerank_confirm.py --measure   # needs the port-forwards of Weaviate (8088) and Horizon (8091)
  python scripts/eval/rag_rerank_confirm.py             # prints the saved results
"""
import argparse
import datetime
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import rag_compound_eval as compound  # noqa: E402
import rerank_decision  # noqa: E402
from evalkit import load, stats  # noqa: E402

QUESTIONS = HERE.parents[1] / "autoops/backend/src/test/resources/rag-golden-fresh.json"
RESULT = HERE / "results/rerank-fresh.json"
ARMS = ("search", "horizon", "decision-2")


def measure(weaviate, reranker):
    cases = load.read_json(QUESTIONS)
    vectors = compound.embed([c["query"] for c in cases])
    rows = []
    for case in cases:
        query = case["query"]
        hybrid = f"query:{json.dumps(query, ensure_ascii=False)},alpha:{compound.ALPHA},vector:{json.dumps(vectors[query])}"
        ten = compound.post(f"{weaviate}/v1/graphql", {"query": "{Get{%s(hybrid:{%s},limit:%d){title source section text}}}" % (compound.CLASS, hybrid, compound.READ)})["data"]["Get"][compound.CLASS]
        horizon = compound.post(f"{reranker}/rerank", {"query": query, "documents": [f"{c['title']}\n{c['section']}\n{c['text']}" for c in ten]})["scores"]
        orders = {"search": ten, "horizon": [c for _, c in sorted(zip(horizon, ten), key=lambda pair: -pair[0])], "decision-2": rerank_decision.order(query, ten)}
        rank = lambda found: next((i for i, c in enumerate(found, 1) if c["source"] == case["source"] and c["section"] in case["sections"]), 0)
        rows.append({"query": query, "category": case["category"], "ranks": {arm: rank(orders[arm]) for arm in ARMS}})
        print(f"\r{len(rows)}/{len(cases)}", end="", file=sys.stderr)
    RESULT.write_text(json.dumps({"date": datetime.date.today().isoformat(), "embeddingModel": compound.MODEL, "corpusCommit": (HERE / "out/rag/commit.txt").read_text().strip(), "cases": rows},
                                 ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(f"\n{rerank_decision.asked} calls to {rerank_decision.MODEL}", file=sys.stderr)


def report():
    rows = load.read_json(RESULT)["cases"]
    print(f"{len(rows)} questions; section among the 10 candidates: {sum(r['ranks']['search'] > 0 for r in rows)}")
    for label, hit in (("first", lambda rank: rank == 1), ("among the 5 read", lambda rank: 0 < rank <= 5)):
        print(f"\nsection {label}")
        for arm in ARMS:
            print(f"  {arm:12}{sum(hit(r['ranks'][arm]) for r in rows):>3}")
        for after, before in (("decision-2", "search"), ("decision-2", "horizon"), ("horizon", "search")):
            a, b = [hit(r["ranks"][after]) for r in rows], [hit(r["ranks"][before]) for r in rows]
            wins, losses = sum(x and not y for x, y in zip(a, b)), sum(y and not x for x, y in zip(a, b))
            print(f"  {after} vs {before}: +{wins} -{losses}, p = {stats.mcnemar(wins, losses):.4f}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--measure", action="store_true")
    parser.add_argument("--weaviate", default="http://127.0.0.1:8088")
    parser.add_argument("--reranker", default="http://127.0.0.1:8091")
    args = parser.parse_args()
    if args.measure:
        measure(args.weaviate, args.reranker)
    report()


if __name__ == "__main__":
    main()
