#!/usr/bin/env python3
"""Two versions of the corrective retry over the same questions: does the second one answer more, and does it still say when it does not know?

  python scripts/eval/rag_variant_compare.py --set vague2 --before retry --after retry-b
  python scripts/eval/rag_variant_compare.py --set hard --before horizon --after retry-b
"""
import argparse
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from evalkit import load, rag, stats  # noqa: E402
from rag_vague_eval import right  # noqa: E402


def cases_of(name):
    if name.startswith("vague"):
        return {c["query"]: c for c in load.read_json(rag.RESOURCES / f"rag-golden-{name}.json")}
    return {q: c for q, c in rag.golden_cases().items() if c["set"] == name}


def good(case, row):
    """The expected fact, or for a question without an answer, not inventing one."""
    if not row["answerable"]:
        return rag.abstains(row["answer"]) or rag.refused(row["answer"])
    return right(case, row) and rag.has_facts({"sources": (), **case}, row)


def within_cap(row):
    return rag.CONFIDENCES.index(row["confidence"]) >= rag.CONFIDENCES.index(row["maxConfidence"])


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--set", required=True)
    parser.add_argument("--before", required=True)
    parser.add_argument("--after", required=True)
    args = parser.parse_args()
    cases = cases_of(args.set)
    files = [load.read_json(HERE / f"results/rag-{arm}-{args.set}.json") for arm in (args.before, args.after)]
    if files[0]["model"] != files[1]["model"] or files[0]["corpusCommit"] != files[1]["corpusCommit"]:
        sys.exit("not comparable: the model or the corpus differs")
    before, after = ({r["query"]: r for r in f["cases"]} for f in files)
    both = [q for q in cases if q in before and q in after]
    print(f"{args.set}, {files[0]['model']}: {len(both)} of {len(cases)} questions in both")
    for label, wanted in (("answerable, right", True), ("unanswerable, does not invent", False)):
        chosen = [q for q in both if before[q]["answerable"] == wanted]
        old, new = ([good(cases[q], run[q]) for q in chosen] for run in (before, after))
        wins, losses = sum(b and not a for a, b in zip(old, new)), sum(a and not b for a, b in zip(old, new))
        if chosen:
            print(f"  {label} ({len(chosen)}): {sum(old)} -> {sum(new)}; +{wins} -{losses}, p = {stats.mcnemar(wins, losses):.4f}")
    capped = [q for q in both if before[q].get("maxConfidence") and not before[q]["answerable"]]
    if capped:
        print(f"  confidence within its cap ({len(capped)}): {sum(within_cap(before[q]) for q in capped)} -> {sum(within_cap(after[q]) for q in capped)}")
    for name, run in ((args.before, before), (args.after, after)):
        rows = [run[q] for q in both]
        misses = [r for r in rows if r["answerable"] and not 0 < r["retrievalRank"] <= 5]
        print(f"  {name}: calls per question {sum(len(r['calls']) for r in rows) / len(rows):.2f}; first search missed {len(misses)}, retried {sum(r['iterations'] > 0 for r in misses)}, "
              f"section in the final evidence {sum(bool(r['evidenceRank']) for r in misses)}; retried without need {sum(r['iterations'] > 0 for r in rows if r['answerable'] and r not in misses)}")


if __name__ == "__main__":
    main()
