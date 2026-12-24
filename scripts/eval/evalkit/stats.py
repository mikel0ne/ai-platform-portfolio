"""Statistics of the evaluation report. Standard library only."""
from collections import Counter
from math import comb, sqrt

Z95 = 1.959964


def wilson(hits, total):
    """95% Wilson interval of a proportion; None without cases."""
    if not total:
        return None
    p = hits / total
    centre = p + Z95 ** 2 / (2 * total)
    spread = Z95 * sqrt(p * (1 - p) / total + Z95 ** 2 / (4 * total ** 2))
    scale = 1 + Z95 ** 2 / total
    return [max(0.0, (centre - spread) / scale), min(1.0, (centre + spread) / scale)]


def rate(hits, total):
    return {"hits": hits, "n": total, "rate": hits / total if total else None, "ci": wilson(hits, total)}


def corrected_rate(hits, n, true_accepts, accepted, true_rejects, rejected, z=Z95):
    """Share of good answers behind an imperfect judge (Rogan-Gladen), with the Lang-Reiczigel interval, which also carries
    the uncertainty of having validated the judge on few labels."""
    if not n or not accepted or not rejected or true_accepts / accepted + true_rejects / rejected <= 1:
        return None
    clip = lambda v: min(1, max(0, v))
    point = clip((hits / n + true_rejects / rejected - 1) / (true_accepts / accepted + true_rejects / rejected - 1))
    p, se, sp = (hits + z * z / 2) / (n + z * z), (true_accepts + 1) / (accepted + 2), (true_rejects + 1) / (rejected + 2)
    share = (p + sp - 1) / (se + sp - 1)
    vp, vse, vsp = p * (1 - p) / (n + z * z), se * (1 - se) / (accepted + 2), sp * (1 - sp) / (rejected + 2)
    centre = share + 2 * z * z * (share * vse - (1 - share) * vsp)
    half = z * sqrt(vp + share * share * vse + (1 - share) ** 2 * vsp) / (se + sp - 1)
    return {"rate": point, "ci": [clip(centre - half), clip(centre + half)]}


def confusion(pairs):
    """Counts of (expected, got) as {expected: {got: count}}."""
    table = {}
    for expected, got in pairs:
        table.setdefault(expected, Counter())[got] += 1
    return {expected: dict(row) for expected, row in table.items()}


def per_class(pairs):
    """Precision, recall and F1 of every expected class. A class never predicted has no precision and F1 0."""
    support, predicted, hits = Counter(), Counter(), Counter()
    for expected, got in pairs:
        support[expected] += 1
        predicted[got] += 1
        hits[expected] += expected == got
    rows = {}
    for label, n in support.items():
        precision = hits[label] / predicted[label] if predicted[label] else None
        recall = hits[label] / n
        rows[label] = {"support": n, "precision": precision, "recall": recall,
                       "f1": 2 * hits[label] / (n + predicted[label])}
    return rows


def macro_f1(pairs):
    rows = per_class(pairs)
    return sum(r["f1"] for r in rows.values()) / len(rows) if rows else None


def mcnemar(fixed, broken):
    """Exact two-sided McNemar p-value from the discordant pairs."""
    n = fixed + broken
    if n == 0:
        return 1.0
    tail = sum(comb(n, k) for k in range(min(fixed, broken) + 1)) / 2 ** n
    return min(1.0, 2 * tail)


def auc(positives, negatives):
    """Probability that a random positive scores above a random negative (ties count half)."""
    if not positives or not negatives:
        return None
    wins = sum((p > n) + 0.5 * (p == n) for p in positives for n in negatives)
    return wins / (len(positives) * len(negatives))


def threshold_sweep(positives, negatives):
    """Detections and false alarms at every threshold where something changes, from strict to lax."""
    points = [{"t": None, "tp": 0, "fp": 0}]
    for t in sorted({*positives, *negatives}, reverse=True):
        points.append({"t": t, "tp": sum(p >= t for p in positives), "fp": sum(n >= t for n in negatives)})
    return points


def percentile(values, q):
    ordered = sorted(values)
    if not ordered:
        return None
    position = (len(ordered) - 1) * q
    low = int(position)
    high = min(low + 1, len(ordered) - 1)
    return ordered[low] + (ordered[high] - ordered[low]) * (position - low)
