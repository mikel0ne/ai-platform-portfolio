#!/usr/bin/env python3
"""Two questions in one: does searching each part on its own find what a single search misses?

111 questions with a right section for each half: the 31 of rag-golden-compound.json, written by hand from pairs of sections drawn at
random, and 80 joined by code from pairs of the synthetic set. Here the split is given; in the product the grader makes it.

  python scripts/eval/rag_compound_eval.py --measure    # needs the port-forward of Weaviate (8088); orders with gemini-decision-2
  python scripts/eval/rag_compound_eval.py              # prints the saved results, the final answers included
"""
import argparse
import datetime
import hashlib
import json
import os
import random
import re
import struct
import sys
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import rerank_decision  # noqa: E402
from evalkit import checks, load, stats  # noqa: E402

RESOURCES = HERE.parents[1] / "autoops/backend/src/test/resources"
# RESULT is the published measurement, ordered by Horizon; --measure saves the decision-2 one apart.
RESULT = HERE / "results/compound-retrieval.json"
NEW_RESULT = HERE / "results/compound-retrieval-decision2.json"
ANSWERS = HERE / "results/rag-{}-compound.json"
VECTORS = HERE / "out/rag/cache/embeddings"
MODEL, CLASS, ALPHA, READ, K = "gemini-embedding-2", "RagEvalTitled", .65, 10, 5
SEED, JOINED = 20261228, 80
# What SearchPartsNode.java reads and keeps in the retry.
PART_READ, K_MAX, MIN_PER_PART, MAX_PER_PART = 20, 12, 3, 5
ARMS = ("search", "deployed", "split, reranked whole", "split", "missing parts", "missing parts, quota")
LABELS = {"search": "Una búsqueda, sin reordenar", "deployed": "Una búsqueda, reordenada con la pregunta entera", "split, reranked whole": "Una búsqueda por parte, reordenadas con la pregunta entera",
          "split": "Cada parte con su búsqueda y su reordenación", "missing parts": "La primera, y después cada parte que falte por separado",
          "missing parts, quota": "La primera, y de 3 a 5 fragmentos nuevos por parte que falte"}


def joined():
    """Pairs of single questions in one sentence, drawn by code so that nobody chooses the easy ones."""
    single = [c for c in load.read_json(RESOURCES / "rag-synthetic.json") if c["query"].startswith("¿") and c["query"].endswith("?") and c["query"].count("?") == 1 and " y " not in c["query"]]
    random.Random(SEED).shuffle(single)
    half = len(single) // 2
    for a, b in list(zip(single[:half], single[half:]))[:JOINED]:
        second = b["query"][1:]
        same = a["source"].split("/")[0] == b["source"].split("/")[0]
        yield {"query": f"{a['query'][:-1]} y {second[0].lower()}{second[1:]}", "parts": [a["query"], b["query"]], "group": "same project" if same else "other project",
               "source": a["source"], "sections": a["sections"], "also": [{"source": b["source"], "sections": b["sections"]}]}


def matches(reference, chunk):
    return chunk["source"].endswith(reference["source"]) and any(s.lower() in chunk["section"].lower() for s in reference["sections"])


def covered(case, chunks):
    """For each half, whether its section is among the chunks."""
    return [any(matches(half, c) for c in chunks) for half in (case, case["also"][0])]


def in_turns(lists):
    out = []
    for i in range(max(map(len, lists))):
        out += [found[i] for found in lists if i < len(found) and found[i] not in out]
    return out


def fused(lists):
    score, chunks = {}, {}
    for found in lists:
        for rank, c in enumerate(found):
            key = json.dumps(c)
            chunks[key], score[key] = c, score.get(key, 0) + 1 / (61 + rank)
    return [chunks[key] for key in sorted(score, key=lambda k: -score[k])]


def quota_turns(lists, approved, quota):
    out = []
    for _ in range(quota):
        for found in lists:
            out += [c for c in found if c not in approved and c not in out][:1]
    return out


def with_quota(approved, lists):
    quota = max(MIN_PER_PART, min(MAX_PER_PART, (K_MAX - len(approved)) // len(lists)))
    return (approved[:max(0, K_MAX - quota * len(lists))] + quota_turns(lists, approved, quota))[:K_MAX]


def designs(case, search, rerank):
    """{arm: chunks that reach the model}. `missing parts` takes what is missing from the labels: what a perfect grader would say."""
    whole, parts = search(case["query"]), [search(p) for p in case["parts"]]
    first = rerank(case["query"], whole)[:K]
    each = [rerank(p, found) for p, found in zip(case["parts"], parts)]
    good = [c for c in first if any(covered(case, [c]))]
    deep = [rerank(p, search(p, PART_READ)) for p, ok in zip(case["parts"], covered(case, first)) if not ok]
    missing = in_turns([[], *deep])
    return {"search": whole[:K], "deployed": first, "split, reranked whole": rerank(case["query"], fused(parts)[:READ])[:K], "split": in_turns(each)[:K],
            "missing parts": (good + [c for c in missing if c not in good])[:K + 3] if missing else first,
            "missing parts, quota": with_quota(good, deep) if deep else first}


def post(url, body):
    request = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=600) as response:
        return json.load(response)


def embedded(question):
    """What EmbeddingInput.java sends to gemini-embedding-2 for a question."""
    return f"task: search result | query: {question}"


def embed(texts):
    """Same files as EvalModels.java, so both sides share the vectors."""
    file = lambda t: VECTORS / f"{hashlib.sha256(f'{MODEL}|query|{embedded(t)}'.encode()).hexdigest()}.f32"
    missing = [t for t in dict.fromkeys(texts) if not file(t).is_file()]
    for i in range(0, len(missing), 50):
        batch = missing[i:i + 50]
        request = urllib.request.Request(f"https://generativelanguage.googleapis.com/v1beta/models/{MODEL}:batchEmbedContents", json.dumps({"requests": [
            {"model": f"models/{MODEL}", "content": {"parts": [{"text": embedded(t)}]}} for t in batch]}).encode(),
            {"Content-Type": "application/json", "x-goog-api-key": os.environ["GEMINI_API_KEY"]})
        with urllib.request.urlopen(request, timeout=120) as response:
            for text, found in zip(batch, json.load(response)["embeddings"]):
                file(text).write_bytes(struct.pack(f"<{len(found['values'])}f", *found["values"]))
    return {t: list(struct.unpack(f"<{file(t).stat().st_size // 4}f", file(t).read_bytes())) for t in texts}


def measure(weaviate):
    cases = [{**c, "group": "written"} for c in load.read_json(RESOURCES / "rag-golden-compound.json")] + list(joined())
    vectors = embed([t for c in cases for t in (c["query"], *c["parts"])])

    def search(query, limit=READ):
        hybrid = f"query:{json.dumps(query, ensure_ascii=False)},alpha:{ALPHA},vector:{json.dumps(vectors[query])}"
        found = post(f"{weaviate}/v1/graphql", {"query": "{Get{%s(hybrid:{%s},limit:%d){title source section text}}}" % (CLASS, hybrid, limit)})
        return found["data"]["Get"][CLASS]

    rows = []
    for c in cases:
        rows.append({"query": c["query"], "group": c["group"], "arms": {arm: covered(c, chunks) for arm, chunks in designs(c, search, rerank_decision.order).items()}})
        print(f"\r{len(rows)}/{len(cases)}", end="", file=sys.stderr)
    NEW_RESULT.write_text(json.dumps({"date": datetime.date.today().isoformat(), "embeddingModel": MODEL, "corpusCommit": (HERE / "out/rag/commit.txt").read_text().strip(), "k": K, "cases": rows},
                                 ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")


def paired(after, before):
    wins, losses = sum(a and not b for a, b in zip(after, before)), sum(b and not a for a, b in zip(after, before))
    return f"+{wins} -{losses}, p = {stats.mcnemar(wins, losses):.4f}"


def right(case, row):
    """Every expected fact is in the answer, which does not say that a half is undocumented."""
    return all(re.search(f, row["answer"], re.I) for f in case["facts"]) and not checks.NO_DOCS.search(row["answer"])


def report():
    saved_by_new = NEW_RESULT.is_file()
    rows = load.read_json(NEW_RESULT if saved_by_new else RESULT)["cases"]
    print(f"Las dos secciones llegan al modelo (ordena {'gemini-decision-2' if saved_by_new else 'Horizon'})")
    for group in ("written", "same project", "other project", None):
        chosen = [r for r in rows if group in (None, r["group"])]
        print(f"\n{group or 'all'} ({len(chosen)})")
        for arm in (a for a in ARMS if a in rows[0]["arms"]):
            both, before = [all(r["arms"][arm]) for r in chosen], [all(r["arms"]["deployed"]) for r in chosen]
            print(f"  {LABELS[arm]:58}{sum(both):>4}   solo una {sum(sum(r['arms'][arm]) == 1 for r in chosen):>3}   {paired(both, before)}")
    cases = {c["query"]: c for c in load.read_json(RESOURCES / "rag-golden-compound.json")}
    saved = {arm: {r["query"]: r for r in load.read_json(Path(str(ANSWERS).format(arm)))["cases"]} for arm in ("compound-before", "compound-after") if Path(str(ANSWERS).format(arm)).is_file()}
    if len(saved) < 2:
        return
    both = [q for q in cases if all(q in runs for runs in saved.values())]
    print(f"\nRespuesta final ({len(both)} preguntas escritas)")
    ok = {arm: [right(cases[q], runs[q]) for q in both] for arm, runs in saved.items()}
    for arm, runs in saved.items():
        found = [runs[q] for q in both]
        print(f"  {arm:16} bien {sum(ok[arm]):>3}   las dos secciones {sum(bool(r['complete']) for r in found):>3}   llamadas por pregunta {sum(len(r['calls']) for r in found) / len(found):.2f}"
              f"   sin reintentos {sum(r['iterations'] == 0 for r in found):>3}")
    print("  " + paired(ok["compound-after"], ok["compound-before"]))
    for q, a, b in zip(both, ok["compound-after"], ok["compound-before"]):
        if a != b:
            print(f"    {'gana  ' if a else 'pierde'} {q}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--measure", action="store_true")
    parser.add_argument("--weaviate", default="http://127.0.0.1:8088")
    args = parser.parse_args()
    if args.measure:
        measure(args.weaviate)
    report()


if __name__ == "__main__":
    main()
