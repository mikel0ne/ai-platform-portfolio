#!/usr/bin/env python3
"""Does the reranker improve the final answer? The same questions through the whole CRAG, with and without it.

The design and the expected facts are in rag_answer_sample.json, fixed before any answer existed. The answers come from RagEvalTest
(bash scripts/eval/remeasure.sh answers, which calls the first two steps below); the last one prints the result.

  python scripts/eval/rag_answer_effect.py --queries 24     # writes the first 24 questions for RagEvalTest
  python scripts/eval/rag_answer_effect.py --judge          # clef-2 reads the answers of both versions, shuffled and unlabelled
  python scripts/eval/rag_answer_effect.py
  (--model gemini-decision-2 with either of the last two: a second reading of both versions, in its own file)
"""
import argparse
import datetime
import json
import os
import random
import sys
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import decision_eval as de  # noqa: E402
import rag_judge_eval as rj  # noqa: E402
from evalkit import load, rag, stats  # noqa: E402

SAMPLE = HERE / "rag_answer_sample.json"
QUERIES = HERE / "out/rag/answer-queries.json"
# The published pair was ordered by Horizon; RAG_ANSWER_ARM names a newer round, saved apart so it never mixes with it.
NEW = os.environ.get("RAG_ANSWER_ARM")
ARMS = (NEW, f"no-reranker-{NEW}") if NEW else ("horizon", "no-reranker")
# The published comparison was read whole by this judge: changing it means reading both versions again, never one.
JUDGE = "clef-2"
DRAWS = 100_000


def answers(results, arm):
    path = results / f"answers-{arm}-synthetic.json"
    return {r["query"]: r for r in load.read_json(path)["cases"]} if path.is_file() else {}


def digest(answer, chunks):
    return de.text_hash(answer + json.dumps(chunks, ensure_ascii=False))


def graded(sample, rows, judged):
    """{query: failure, or None when it is right} for one version. `judged` is {query: verdict}."""
    out = {}
    for c in sample["cases"]:
        r = rows.get(c["query"])
        if r:
            out[c["query"]] = rag.outcome({"facts": c["facts"], "forbidden": []}, r, judged.get(c["query"]))
    return out


def effect(population, table, draws=DRAWS):
    """Points the reranker adds over the whole population: each stratum weighs what it weighs there, not in the sample.
    The interval draws the shares of wins, losses and ties of each stratum from a Dirichlet, so one without changes still carries doubt."""
    total = sum(population.values())
    point = sum(population[s] * (w - l) / n for s, (w, l, n) in table.items()) / total
    rng, drawn = random.Random(1), []
    for _ in range(draws):
        value = 0
        for s, (w, l, n) in table.items():
            win, loss, tie = (rng.gammavariate(count + 1 / 3, 1) for count in (w, l, n - w - l))
            value += population[s] * (win - loss) / (win + loss + tie)
        drawn.append(value / total)
    return point, [stats.percentile(drawn, .025), stats.percentile(drawn, .975)]


def compare(sample, with_reranker, without):
    """{stratum: wins, losses, right with, right without, n} over the questions graded in both versions."""
    table = {}
    for c in sample["cases"]:
        a, b = (side.get(c["query"], rag.UNJUDGED) for side in (with_reranker, without))
        if rag.UNJUDGED in (a, b):
            continue
        cell = table.setdefault(c["stratum"], {"wins": 0, "losses": 0, "with": 0, "without": 0, "n": 0})
        cell["n"] += 1
        cell["with"] += a is None
        cell["without"] += b is None
        cell["wins"] += a is None and b is not None
        cell["losses"] += a is not None and b is None
    return table


def judge(results, env, model=JUDGE):
    reader = de.GeminiDecision(model, env) if model in de.GEMINI_DECISION_MODELS else de.Cloudflare(model, env)
    path = results / f"answers-judge-{model}.json"
    saved = load.read_json(path) if path.is_file() else {}
    prompt = de.text_hash(json.dumps(rj.QUESTIONS, ensure_ascii=False))
    if saved and saved["prompt"] != prompt:
        sys.exit(f"{path.name} se midió con otro prompt del juez")
    units, pending, keys = saved.get("units", {}), {}, {}
    for arm in ARMS:
        evidence = {e["query"]: e["chunks"] for e in load.read_json(HERE / "out/rag" / f"evidence-answers-{arm}-synthetic.json")}
        for query, r in answers(results, arm).items():
            key = digest(r["answer"], evidence[query])
            pending[key] = (query, evidence[query], r["answer"])
            keys.setdefault(arm, {})[query] = key

    def save():
        path.write_text(json.dumps({"date": datetime.date.today().isoformat(), "judge": model, "prompt": prompt, "answers": keys, "units": units}, ensure_ascii=False, indent=1) + "\n",
                        encoding="utf-8", newline="\n")

    save()
    missing = [k for k in sorted(pending) if k not in units]
    for done, key in enumerate(missing, 1):
        query, chunks, answer = pending[key]
        try:
            found, ms = de.timed(lambda: rj.decided(reader.decide(rj.judge_input(query, chunks, answer), rj.QUESTIONS)))
        except (de.QuotaExceeded, de.TransientError) as error:
            sys.exit(f"{error} ({len(missing) - done + 1} respuestas por juzgar)")
        units[key] = {**found, "figures": rj.loose_figures(query, chunks, answer), "ms": round(ms)}
        save()
    print(f"{path.name}: {len(units)} respuestas distintas")


def load_result(results, model=JUDGE):
    sample = load.read_json(SAMPLE)
    path = results / f"answers-judge-{model}.json"
    saved = load.read_json(path) if path.is_file() else {"answers": {}, "units": {}}
    judged = {arm: {q: saved["units"].get(key) for q, key in saved["answers"].get(arm, {}).items()} for arm in ARMS}
    return sample, [graded(sample, answers(results, arm), judged[arm]) for arm in ARMS]


def summary(results, model=JUDGE):
    """The table and the weighted effect, or None until every stratum has pairs."""
    sample, (a, b) = load_result(results, model)
    table = compare(sample, a, b)
    if set(table) != set(sample["population"]):
        return None
    point, interval = effect(sample["population"], {s: (c["wins"], c["losses"], c["n"]) for s, c in table.items()})
    return {"rows": [{"stratum": s, "population": sample["population"][s], **c, "p": stats.mcnemar(c["wins"], c["losses"])} for s, c in table.items()],
            "population": sum(sample["population"].values()), "effect": point, "ci": interval}


def report(results, model=JUDGE):
    sample, (a, b) = load_result(results, model)
    found = summary(results, model)
    if not found:
        sys.exit("faltan respuestas o veredictos: bash scripts/eval/remeasure.sh answers")
    print(f"{'':10}{'n':>5}{'con':>6}{'sin':>6}{'gana':>6}{'pierde':>8}  p")
    for c in found["rows"]:
        print(f"{c['stratum']:10}{c['n']:>5}{c['with']:>6}{c['without']:>6}{c['wins']:>6}{c['losses']:>8}  {c['p']:.4f}")
    print(f"\nEn las {found['population']}, ponderado: {found['effect']:+.1%} (IC 95 % {found['ci'][0]:+.1%} a {found['ci'][1]:+.1%})")
    for arm, side in zip(ARMS, (a, b)):
        print(f"{arm}: {dict(Counter(v for v in side.values() if v))}")
    for c in sample["cases"]:
        q = c["query"]
        if q in a and q in b and (a[q] is None) != (b[q] is None):
            print(f"  [{c['stratum']}] {q}\n      con: {a[q] or 'bien'} · sin: {b[q] or 'bien'}")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--queries", type=int)
    parser.add_argument("--judge", action="store_true")
    parser.add_argument("--model", choices=(JUDGE, "gemini-decision-2"), default=JUDGE)
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")), help="Cloudflare credentials")
    args = parser.parse_args()
    if args.queries:
        QUERIES.parent.mkdir(parents=True, exist_ok=True)
        QUERIES.write_text(json.dumps([c["query"] for c in load.read_json(SAMPLE)["cases"][:args.queries]], ensure_ascii=False), encoding="utf-8")
    elif args.judge:
        judge(de.RESULTS, {**de.load_env_file(args.gemini_env_file), **de.load_env_file(args.env_file), **os.environ}, args.model)
    else:
        report(de.RESULTS, args.model)


if __name__ == "__main__":
    main()
