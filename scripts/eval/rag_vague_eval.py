#!/usr/bin/env python3
"""When a badly phrased question makes the first search fail, does the corrective retry rescue it?

rag-golden-vague.json holds a vague version of each question of rag_answer_sample.json, at the same index. The answers come from RagEvalTest
(RAG_EVAL_SET=vague, RAG_EVAL_ARM=noretry with max-iterations 0 and RAG_EVAL_ARM=retry); this script replays the searches of every retry.

  python scripts/eval/rag_vague_eval.py --measure    # needs the port-forward of Weaviate (8088); only gemini-decision-2, no chat model
  python scripts/eval/rag_vague_eval.py              # prints the saved results
"""
import argparse
import datetime
import hashlib
import json
import re
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import rag_compound_eval as compound  # noqa: E402
import rerank_decision  # noqa: E402
from evalkit import checks, load, stats  # noqa: E402

RESOURCES = HERE.parents[1] / "autoops/backend/src/test/resources"
RESULTS = HERE / "results"
REPLAY = RESULTS / "vague-retrieval-decision2.json"
HORIZON_REPLAY = RESULTS / "vague-retrieval.json"
K, K_STEP, K_MAX, READ, READ_STEP, READ_MAX = 5, 3, 12, 10, 10, 25


def rank(case, chunks):
    return next((i + 1 for i, c in enumerate(chunks) if compound.matches(case, c)), 0)


def rows(name):
    return {r["query"]: r for r in load.read_json(RESULTS / name)["cases"]}


class Replay:
    def __init__(self, weaviate):
        self.weaviate = weaviate

    def search(self, query, limit):
        vector = compound.embed([query])[query]
        hybrid = f"query:{json.dumps(query, ensure_ascii=False)},alpha:{compound.ALPHA},vector:{json.dumps(vector)}"
        found = compound.post(f"{self.weaviate}/v1/graphql", {"query": "{Get{%s(hybrid:{%s},limit:%d){title source section text}}}" % (compound.CLASS, hybrid, limit)})
        return found["data"]["Get"][compound.CLASS]

    def rerank(self, question, chunks):
        return rerank_decision.order(question, chunks)


def rrf(lists):
    score, chunks = {}, {}
    for found in lists:
        for i, c in enumerate(found):
            key = (c["source"], c["section"], c["text"])
            chunks[key], score[key] = c, score.get(key, 0) + 1 / (60 + i + 1)
    return [chunks[key] for key in sorted(score, key=lambda key: -score[key])]


def unique(chunks):
    return list({(c["source"], c["section"], c["text"]): c for c in chunks}.values())


def parsed(text):
    return json.loads(text[text.find("{"):text.rfind("}") + 1])


def missing_parts(query, grade, count):
    """What the grader handed to the search by parts of ADR-014: the kept chunks and the parts that no chunk answers."""
    verdicts = {}
    for v in grade.get("chunks") or []:
        verdicts.setdefault(v["index"], v["verdict"])
    kept = [i for i in range(count) if verdicts.get(i + 1, "INSUFFICIENT") != "INSUFFICIENT"]
    best = 0 if "SUFFICIENT" in [verdicts.get(i + 1) for i in range(count)] else 1 if kept else 2
    order = ["COVERED", "PARTIAL", "NOT_COVERED"]
    parts = grade.get("parts") or [{"part": query, "coverage": order[best]}]
    return kept, [p["part"] for p in parts if order[max(order.index(p.get("coverage") or order[best]), best)] != "COVERED"]


def replay(case, row, engine):
    """One entry per retry of the graph: what was searched and where the right section ended up."""
    query, k = case["query"], K
    whole = engine.rerank(query, engine.search(query, READ))
    state, rounds, pending = whole[:K], [], None
    calls = [c for c in row["calls"] if c["role"] in ("grade", "rewrite")]
    for previous, call in zip(calls, calls[1:] + [None]):
        if previous["role"] == "rewrite":
            lines = [line.strip() for line in previous["output"].splitlines() if line.strip()][:2] or [pending or query]
            text = lines[0]
            k = min(k + K_STEP, K_MAX)
            found = [engine.search(line, max(k, min(READ + READ_STEP * (len(rounds) + 1), READ_MAX))) for line in lines]
            fresh = rrf(found)
            merged = rrf([state, *found])
            state = engine.rerank(query, merged)[:k]
            rounds.append({"kind": "rewrite", "text": text, "k": k, "searchRank": rank(case, fresh), "rerankedByRewrite": rank(case, engine.rerank(text, fresh)),
                           "mergedRank": rank(case, merged), "rank": rank(case, state), "top": [f"{c['source']} · {c['section']}" for c in state[:K]]})
            pending = text
        elif call and call["role"] == "grade":
            kept, parts = missing_parts(query, parsed(previous["output"]), len(state))
            k = min(k + K_STEP, K_MAX)
            found = [engine.rerank(p, engine.search(p, max(k, min(READ + READ_STEP * (len(rounds) + 1), READ_MAX))))[:k] for p in parts[:3]]
            state = unique([state[i] for i in kept] + compound.in_turns(found))[:k]
            rounds.append({"kind": "parts", "text": " | ".join(parts), "k": k, "searchRank": max(rank(case, f) for f in found), "rank": rank(case, state),
                           "top": [f"{c['source']} · {c['section']}" for c in state[:K]]})
    return {"candidateRank": rank(case, whole), "top": [f"{c['source']} · {c['section']}" for c in whole[:K]], "rounds": rounds}


def measure(weaviate):
    vague, retry = load.read_json(RESOURCES / "rag-golden-vague.json"), rows("rag-retry-vague.json")
    engine, out = Replay(weaviate), []
    for c in vague:
        if c["query"] in retry:
            entry = replay(c, retry[c["query"]], engine)
            entry.update(query=c["query"])
            out.append(entry)
            print(f"\r{len(out)}/{len(vague)}", end="", file=sys.stderr)
    REPLAY.write_text(json.dumps({"date": datetime.date.today().isoformat(), "corpusCommit": (HERE / "out/rag/commit.txt").read_text().strip(), "cases": out},
                                 ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")


def right(case, row):
    return all(re.search(f, row["answer"], re.I) for f in case["facts"]) and not checks.NO_DOCS.search(row["answer"])


def paired(after, before):
    wins, losses = sum(a and not b for a, b in zip(after, before)), sum(b and not a for a, b in zip(after, before))
    return f"+{wins} -{losses}, p = {stats.mcnemar(wins, losses):.4f}"


def report():
    vague = load.read_json(RESOURCES / "rag-golden-vague.json")
    originals = [c["query"] for c in load.read_json(HERE / "rag_answer_sample.json")["cases"]]
    well, retry, none = rows("answers-horizon-synthetic.json"), rows("rag-retry-vague.json"), rows("rag-noretry-vague.json")
    replayed = {r["query"]: r for r in load.read_json(REPLAY if REPLAY.is_file() else HORIZON_REPLAY)["cases"]}
    cases = [(c, o) for c, o in zip(vague, originals) if c["query"] in retry and c["query"] in none]
    hit = lambda r: 0 < r <= K
    first = [hit(retry[c["query"]]["retrievalRank"]) for c, _ in cases]
    good = [hit(well[o]["retrievalRank"]) for _, o in cases]
    print(f"questions {len(cases)}; replay ordered by {'gemini-decision-2' if REPLAY.is_file() else 'Horizon'}")
    print(f"1. right section in the first top 5: vague {sum(first)}, well written {sum(good)}; {paired(first, good)}")
    missed = [c for (c, _), ok in zip(cases, first) if not ok]
    noticed = [c for c in missed if retry[c["query"]]["iterations"] > 0]
    print(f"2. misses {len(missed)}, retried {len(noticed)}; retries on questions already found {sum(retry[c['query']]['iterations'] > 0 for (c, _), ok in zip(cases, first) if ok)}/{sum(first)}")
    for n in (1, 2):
        got = [c for c in noticed if len(replayed[c["query"]]["rounds"]) >= n]
        of = [replayed[c["query"]]["rounds"][n - 1] for c in got]
        print(f"3. round {n}: {len(of)} searches; section in the new search {sum(r['searchRank'] > 0 for r in of)}, after merging and reranking within k {sum(r['rank'] > 0 for r in of)}, "
              f"within the top 5 {sum(hit(r['rank']) for r in of)}")
    print(f"   retried misses whose final evidence has the section: {sum(bool(retry[c['query']]['evidenceRank']) for c in noticed)}; without retry {sum(bool(none[c['query']]['evidenceRank']) for c in noticed)}")
    ok = {name: [right(c, run[c["query"]]) for c, _ in cases] for name, run in (("retry", retry), ("noretry", none))}
    print(f"4. right answer: without retry {sum(ok['noretry'])}, with retry {sum(ok['retry'])}; {paired(ok['retry'], ok['noretry'])}")
    for label, keep in (("first search found it", True), ("first search missed it", False)):
        chosen = [i for i, f in enumerate(first) if f == keep]
        print(f"   {label} ({len(chosen)}): {sum(ok['noretry'][i] for i in chosen)} -> {sum(ok['retry'][i] for i in chosen)}; {paired([ok['retry'][i] for i in chosen], [ok['noretry'][i] for i in chosen])}")
    for name, run in (("noretry", none), ("retry", retry)):
        found = [run[c["query"]] for c, _ in cases]
        times = [r["latencyMs"] for r in found]
        print(f"   {name}: calls per question {sum(len(r['calls']) for r in found) / len(found):.2f}, latency mean {statistics.mean(times) / 1000:.1f} s, median {statistics.median(times) / 1000:.1f} s")
    print("by category: n, first search, retried misses, right without -> with")
    for category in sorted({c["category"] for c, _ in cases}):
        chosen = [i for i, (c, _) in enumerate(cases) if c["category"] == category]
        print(f"   {category:14} {len(chosen):3}  found {sum(first[i] for i in chosen):3}  retried {sum(not first[i] and retry[cases[i][0]['query']]['iterations'] > 0 for i in chosen):2}/{sum(not first[i] for i in chosen):<2}"
              f"  {sum(ok['noretry'][i] for i in chosen):3} -> {sum(ok['retry'][i] for i in chosen)}")


def detail():
    vague = load.read_json(RESOURCES / "rag-golden-vague.json")
    originals = [c["query"] for c in load.read_json(HERE / "rag_answer_sample.json")["cases"]]
    well, retry, none = rows("answers-horizon-synthetic.json"), rows("rag-retry-vague.json"), rows("rag-noretry-vague.json")
    replayed = {r["query"]: r for r in load.read_json(REPLAY if REPLAY.is_file() else HORIZON_REPLAY)["cases"]}
    for i, (c, o) in enumerate(zip(vague, originals)):
        q = c["query"]
        if q not in retry or q not in none:
            continue
        missed = not 0 < retry[q]["retrievalRank"] <= K
        changed = right(c, retry[q]) != right(c, none[q])
        if not missed and not changed:
            continue
        r = replayed[q]
        print(f"\n#{i} [{c['category']}] {'MISS' if missed else 'found'} {q}\n  original: {o} (rank {well[o]['retrievalRank']})\n  expected: {c['source']} · {c['sections'][0]}  facts {c['facts']}")
        print(f"  first rank {retry[q]['retrievalRank']}, among 10 {r['candidateRank']}, iterations {retry[q]['iterations']}, final evidence rank {retry[q]['evidenceRank']} (no retry {none[q]['evidenceRank']}), "
              f"right {right(c, none[q])} -> {right(c, retry[q])}, confidence {none[q]['confidence']} -> {retry[q]['confidence']}")
        for t in r["top"]:
            print(f"     1st: {t}")
        for call in retry[q]["calls"]:
            if call["role"] == "grade":
                print(f"  grade parts: {json.dumps(parsed(call['output']).get('parts'), ensure_ascii=False)}")
        for n, round_ in enumerate(r["rounds"], 1):
            print(f"  round {n} {round_['kind']}: {round_['text']}\n     search {round_['searchRank']}, merged {round_.get('mergedRank')}, final {round_['rank']}, reranked by rewrite {round_.get('rerankedByRewrite')}")
            for t in round_["top"][:3]:
                print(f"       {t}")
        print("  answer no retry:", none[q]["answer"].replace("\n", " ")[:600])
        print("  answer retry:   ", retry[q]["answer"].replace("\n", " ")[:600])


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--measure", action="store_true")
    parser.add_argument("--detail", action="store_true", help="every miss and every answer the retry changed, to read them")
    parser.add_argument("--weaviate", default="http://127.0.0.1:8088")
    args = parser.parse_args()
    if args.measure:
        measure(args.weaviate)
    detail() if args.detail else report()


if __name__ == "__main__":
    main()
