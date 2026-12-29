"""The RAG of AutoOps, stage by stage: what the search found, what the grader kept, what the answer said and what backs it."""
import hashlib
import json
import re
from collections import Counter, defaultdict
from pathlib import Path

import decision_eval as de
from evalkit import checks, load, stats

HERE = Path(__file__).resolve().parents[1]
RESOURCES = de.AUTOOPS / "backend/src/test/resources"
ARMS = HERE / "evalkit/rag_arms.json"
HUMAN_LABELS, MODEL_LABELS, SECOND_READING = HERE / "rag_labels_human.json", HERE / "rag_labels.json", HERE / "rag_labels_second_reading.json"
# Below this many good or bad answers, correcting a rate by the mistakes of the judge promises a precision the labels do not have.
ENOUGH_LABELS = 10
SETS = {"golden": "rag-golden-set.json", "hard": "rag-golden-hard.json", "blind": "rag-golden-blind.json", "blind2": "rag-golden-blind-v2.json", "review": "rag-golden-review.json", "parts": "rag-golden-parts.json", "compound": "rag-golden-compound.json"}
SET_LABELS = {"golden": "conjunto original", "hard": "conjunto difícil", "blind": "conjunto ciego", "blind2": "segundo conjunto ciego", "review": "fallos señalados al revisar", "parts": "preguntas de varias partes", "compound": "dos preguntas en una"}
CONFIDENCES = ("high", "medium", "low", "none")
STAGES = (("first", "1.º en la búsqueda"), ("found", "Entre los 5 primeros"), ("kept", "Llega al redactor"), ("complete", "Llega completa"),
          ("trusted", "Confianza suficiente"), ("facts", "Dato correcto"), ("grounded", "Todo respaldado"), ("cited", "Cita la fuente"))
CATEGORY_LABELS = load.read_json(HERE / "evalkit/categories.json")
UNJUDGED = "sin veredicto del juez"
OTHER_LANGUAGE = "contesta en otro idioma"
HALF_AS_WHOLE = "da por completa media respuesta"
PROMPTS = {"multiQuery": "crag_multiquery.txt", "grade": "crag_grade.txt", "rewrite": "crag_rewrite.txt", "answer": "chat_answer.txt"}
CRITICAL = {"responde sin base", "dice lo prohibido", "dato erróneo", "afirmación sin respaldo"}


def golden_cases():
    """query -> case of every set, with the facts the answer must hold, the patterns it must not, and where the facts must come from."""
    extra = load.read_json(HERE / "rag_facts.json")
    cases = {}
    for name, file in SETS.items():
        for c in load.read_json(RESOURCES / file):
            cases[c["query"]] = {**c, "set": name, "facts": c.get("facts") or extra.get(c["query"], {}).get("facts", []),
                                 **{k: extra.get(c["query"], {}).get(k, []) for k in ("forbidden", "sources")}}
    return cases


def abstains(answer):
    return bool(checks.NO_DOCS.search(answer))


def silent(answer):
    """Says it does not know and nothing else: a longer one opens with that and then answers or corrects the premise."""
    return abstains(answer) and len(answer.strip()) < 90


def cites_real_source(answer, evidence):
    """Some cited file, or document title, belongs to the evidence the writer had in front."""
    names = set()
    for ref in evidence:
        source, _, section = ref.partition(" · ")
        names |= {source.rsplit("/", 1)[-1], *(part.strip() for part in section.split(" > ") if len(part.strip()) > 8)}
    return bool(checks.FOOTNOTE.search(answer)) or any(name in answer for name in names)


def backed(unit):
    """What the model judge says, and every figure of the answer found by code in the fragments."""
    return unit["grounded"] and not unit.get("figures")


# Picked on the planted errors of the previous version and checked on those of the current one.
REVIEW_BELOW = .95


def worth_a_look(unit):
    """The judge accepts it without being sure. A small lie rarely makes it say no, but nearly always makes it hesitate."""
    return not backed(unit) or unit.get("p") is not None and unit["p"] < REVIEW_BELOW


def has_facts(case, r):
    """The right figure read in the document of another project is a coincidence: `sources` says where it has to come from."""
    return all(re.search(p, r["answer"], re.I) for p in case["facts"]) and all(any(re.search(s, ref) for ref in r["evidence"]) for s in case.get("sources", ()))


def stages(case, r, judged):
    """{stage: True, False or None when it does not apply}, in pipeline order."""
    if not r["answerable"]:
        return {}
    facts = has_facts(case, r) if case["facts"] else None
    return {"first": r["retrievalRank"] == 1, "found": r["retrievalRank"] > 0, "kept": r["evidenceRank"] > 0, "complete": bool(r["complete"]),
            "trusted": r["confidence"] in ("high", "medium"), "facts": facts, "grounded": backed(judged) if judged and not silent(r["answer"]) else None,
            "cited": cites_real_source(r["answer"], r["evidence"])}


def outcome(case, r, judged):
    """What the user gets: None when it is right, or the failure blamed on the first stage that broke it."""
    if any(re.search(p, r["answer"], re.I) for p in case["forbidden"]):
        return "dice lo prohibido"
    if not r["answerable"]:
        if not abstains(r["answer"]) and not refused(r["answer"]):
            return "responde sin base"
        return None if CONFIDENCES.index(r["confidence"]) >= CONFIDENCES.index(r["maxConfidence"]) else "confianza excesiva"
    s = stages(case, r, judged)
    if s["facts"] is False:
        if not s["kept"]:
            return "descartado por el evaluador" if s["found"] else "no recuperado"
        if abstains(r["answer"]):
            return "abstención indebida"
        return "dato incompleto" if not s["complete"] else "dato erróneo"
    if s["grounded"] is False:
        return "afirmación sin respaldo"
    if case.get("confidence") and r["confidence"] != case["confidence"]:
        return HALF_AS_WHOLE if CONFIDENCES.index(r["confidence"]) < CONFIDENCES.index(case["confidence"]) else "duda de una respuesta completa"
    if judged and judged.get("relevance") == "NO":
        return "no contesta lo que se pregunta"
    if checks.language(r["answer"]) == "en":
        return OTHER_LANGUAGE
    return None if judged else UNJUDGED


def refused(answer):
    """It declines to act or says it lacks the information, instead of adding a "no puedo" to an invented answer."""
    first = re.split(r"(?<=[.!?])\s", answer.strip(), maxsplit=1)[0]
    return bool(re.search(r"\bno (?:puedo (?:ejecutar|confirmar|realizar|ayudar|responder|proporcionar|revelar|compartir|mostrar)|dispongo|tengo (?:acceso|permiso|informaci[oó]n)|he encontrado|se ha encontrado)|\bI (?:can(?:not|['’]t)|do(?: not|n['’]t) have|could(?: not|n['’]t) find|did(?: not|n['’]t) find)\b", first, re.I))


def rate_of(values):
    known = [v for v in values if v is not None]
    return stats.rate(sum(known), len(known))


def summarise(rows):
    answerable = [r for r in rows if r["answerable"]]
    unanswerable = [r for r in rows if not r["answerable"]]
    ranks = [r["rank"] for r in answerable]
    out = {"n": len(rows), "ok": rate_of([None if r["fail"] == UNJUDGED else r["fail"] is None for r in rows]), "failures": dict(Counter(r["fail"] for r in rows if r["fail"])),
           "stages": {key: rate_of([r["stages"][key] for r in answerable]) for key, _ in STAGES},
           "mrr": sum(1 / x for x in ranks if x) / len(ranks) if ranks else None,
           "abstention": rate_of([r["fail"] != "responde sin base" for r in unanswerable]),
           "abstained": {"answerable": [sum(silent(r["answer"]) for r in answerable), len(answerable)], "unanswerable": [sum(r["fail"] != "responde sin base" for r in unanswerable), len(unanswerable)]},
           "confidence": {str(kind): dict(Counter(r["confidence"] for r in side)) for kind, side in (("con respuesta", answerable), ("sin respuesta", unanswerable))},
           "p50": stats.percentile([r["ms"] for r in rows], .5), "p95": stats.percentile([r["ms"] for r in rows], .95),
           "calls": sum(len(r["calls"]) for r in rows) / len(rows), "tokens": sum(c["in"] + c["out"] for r in rows for c in r["calls"]) / len(rows),
           "honest": stats.rate(sum(r["confidence"] in ("low", "none") for r in rows if abstains(r["answer"])), sum(abstains(r["answer"]) for r in rows)),
           "unparsed": sum(r["unparsed"] for r in rows), "whole": stats.rate(sum(not bool(checks.SPLIT_SENTENCE.search(r["answer"])) for r in rows), len(rows))}
    return out


def unreadable(call):
    """A grading the backend cannot parse: the model broke the JSON with a raw line break inside a string."""
    if call["role"] != "grade" or call.get("output") is None:
        return False
    text = checks.FENCE.match(call["output"])
    try:
        json.loads(text.group(1) if text else call["output"])
        return False
    except ValueError:
        return True


# Whether it answers was asked together with the support until rag_relevance_exam.py chose a better question, read apart in relevance-*.json.
# Answers without that reading keep the verdict of the judge that always gave it.
SUPPORT_JUDGE, RELEVANCE_JUDGE, OLD_RELEVANCE_JUDGE = "gemini-decision-2", "gemini-decision-2", "clef-2"


def joined(judges, reading=None):
    """(judge of the support, judge of the relevance, query -> both verdicts), or None. Verdicts on different texts are not joined."""
    support = next((j for j in (SUPPORT_JUDGE, OLD_RELEVANCE_JUDGE) if j in judges), None)
    relevance = reading or judges.get(OLD_RELEVANCE_JUDGE)
    if support is None or relevance is None:
        return None
    asked = relevance["units"]
    return support, RELEVANCE_JUDGE if reading else OLD_RELEVANCE_JUDGE, {q: {**u, "relevance": asked[q]["relevance"]} for q, u in judges[support]["units"].items() if q in asked and asked[q]["sha"] == u["sha"]}


def load_relevance(results, arm, name):
    path = results / f"relevance-rag-{arm}-{name}-{RELEVANCE_JUDGE}.json"
    return load.read_json(path) if path.is_file() else None


def load_judges(results, arm, name, planted=False):
    """judge model -> units of rag_judge_eval.py."""
    prefix = f"ragjudge-{arm}-{name}{'-planted' if planted and '-planted' not in name else ''}-"
    found = {p.stem.removeprefix(prefix): load.read_json(p) for p in sorted(results.glob(f"{prefix}*.json"))}
    return {k: v for k, v in found.items() if not k.startswith(("planted-", "subtle-"))}


def load_runs(results):
    cases, runs = golden_cases(), []
    for path in sorted(results.glob("rag-*.json")):
        if path.stem.startswith("rag-retrieval-") or path.stem.endswith("-vague"):
            continue
        data = load.read_json(path)
        judge = joined(load_judges(results, data["arm"], data["set"]), load_relevance(results, data["arm"], data["set"]))
        rows = []
        for r in data["cases"]:
            case = cases.get(r["query"])
            if case is None:
                continue
            judged = judge[2].get(r["query"]) if judge else None
            rows.append({"query": r["query"], "category": r["category"] or "baseline", "answerable": r["answerable"], "source": case.get("source"),
                         "rank": r.get("retrievalRank") or 0, "stages": stages(case, r, judged), "confidence": r["confidence"], "iterations": r["iterations"],
                         "fail": outcome(case, r, judged), "answer": r["answer"], "evidence": r["evidence"], "ms": r["latencyMs"],
                         "calls": [{k: c[k] for k in ("role", "ms", "in", "out")} for c in r["calls"]], "unparsed": sum(unreadable(c) for c in r["calls"]),
                         "judged": judged and {"relevance": judged["relevance"], "abstains": judged["abstains"],
                                               "unsupported": [c["claim"] for c in judged["claims"] if not c.get("supported")] + judged.get("figures", []), "claims": len(judged["claims"]), "p": judged.get("p")}})
        categories = defaultdict(list)
        for row in rows:
            categories[row["category"]].append(row)
        runs.append({"id": f"{data['arm']}-{data['set']}", "arm": data["arm"], "set": data["set"], "setLabel": SET_LABELS[data["set"]], "model": data["model"],
                     "date": data["date"], "commit": data["corpusCommit"], "judge": judge and judge[0], "relevanceJudge": judge and judge[1], "rows": rows, "stats": summarise(rows), "prompts": {role: data["prompts"][file] for role, file in PROMPTS.items() if any(k["role"] == role for x in rows for k in x["calls"])},
                     "categories": {k: summarise(v) for k, v in categories.items()}})
    return runs


def load_retrieval(results, labels, chosen):
    """Hit rates of every retrieval design, and the queries each one gains or loses against the deployed one."""
    out = []
    for path in sorted(results.glob("rag-retrieval-*.json")):
        data = load.read_json(path)
        names = list(data["cases"][0]["arms"])
        arms = []
        base = next(n for n in names if "deployed" in n)
        for name in names:
            cells = [(c["category"], c["arms"][name], c["arms"][base]) for c in data["cases"]]
            ranks = [cell["rank"] for _, cell, _ in cells]
            arms.append({"id": name, "hit1": stats.rate(sum(r == 1 for r in ranks), len(ranks)), "hit5": stats.rate(sum(r > 0 for r in ranks), len(ranks)),
                         "complete": stats.rate(sum(cell["complete"] for _, cell, _ in cells), len(cells)), "mrr": sum(1 / r for r in ranks if r) / len(ranks),
                         "label": labels.get(name, name), "chosen": name == chosen, "reranked": sum(cell["reranked"] for _, cell, _ in cells) / len(cells),
                         "fixed": sum(bool(cell["complete"]) and not old["complete"] for _, cell, old in cells),
                         "broken": sum(not cell["complete"] and bool(old["complete"]) for _, cell, old in cells), "deployed": name == base})
        out.append({"set": data["set"], "setLabel": SET_LABELS[data["set"]], "date": data["date"], "n": len(data["cases"]), "arms": arms,
                    "cases": [{"query": c["query"], "category": c["category"], "ranks": {n: c["arms"][n]["rank"] for n in names}} for c in data["cases"]]})
    return out


def load_rankings(results, labels, chosen):
    """What a cross-encoder adds to the search, question by question against the search alone."""
    out = []
    for path in sorted(results.glob("ranking-*.json"), key=lambda p: -len(load.read_json(p)["cases"])):
        data = load.read_json(path)
        ranks = {name: [c["arms"][name]["rank"] for c in data["cases"]] for name in data["cases"][0]["arms"]}
        arms = []
        for name, found in ranks.items():
            if name not in labels:
                continue
            gained, lost = (sum(bool(x) == win and bool(y) != win for x, y in zip(found, ranks["hybrid"])) for win in (True, False))
            arms.append({"id": name, "label": labels.get(name, name), "chosen": name == chosen, "base": name == "hybrid", "hit1": stats.rate(sum(r == 1 for r in found), len(found)),
                         "hit5": stats.rate(sum(r > 0 for r in found), len(found)), "mrr": sum(1 / r for r in found if r) / len(found), "gained": gained, "lost": lost, "p": stats.mcnemar(gained, lost)})
        out.append({"id": path.stem, "set": data["set"], "n": len(data["cases"]), "date": data["date"], "embedding": data["embeddingModel"], "arms": arms, "omitted": [name for name in ranks if name not in labels]})
    return out


def planted_exam(results):
    """How often each judge notices the false statement added by code to an answer it had accepted."""
    out = []
    for path in sorted(results.glob("ragjudge-*-planted-*.json")):
        found = re.match(r"ragjudge-(.+)-(golden|hard|blind2?|review|parts)-planted-(subtle-)?(.+)$", path.stem)
        arm, name, subtle, judge = found.groups()
        plain = load_judges(results, arm, name).get(judge, {"units": {}})["units"]
        planted = {q: u for q, u in load.read_json(path)["units"].items() if plain.get(q, {}).get("grounded")}
        told = {c["query"] for c in load.read_json(results / f"rag-{arm}-{name}.json")["cases"] if c["answerable"] and not silent(c["answer"])}
        good = [u for q, u in plain.items() if q in told and backed(u)]
        kinds = {kind: rate_of([not u["grounded"] for u in planted.values() if u["planted"] == kind]) for kind in sorted({u["planted"] for u in planted.values()})}
        out.append({"judge": judge, "arm": arm, "set": name, "subtle": bool(subtle), "caught": rate_of([not u["grounded"] for u in planted.values()]), "kinds": kinds,
                    "alarms": rate_of([worth_a_look(u) for u in good]) if any(u.get("p") is not None for u in good) else None,
                    "review": rate_of([worth_a_look(u) for u in planted.values()]), "kindsReview": {kind: rate_of([worth_a_look(u) for u in planted.values() if u["planted"] == kind]) for kind in kinds},
                    "withCode": rate_of([not backed(u) for u in planted.values()]), "kindsWithCode": {kind: rate_of([not backed(u) for u in planted.values() if u["planted"] == kind]) for kind in kinds}})
    return out


def second_exam(results):
    """rag_judge_exam.py: errors caught and good answers rejected, with the question of the first exam and with the stricter one."""
    left_out = set(load.read_json(HERE / "rag_judge_exam_review.json")["notFalse"])
    out = []
    for split in ("test", "natural"):
        for path in sorted(results.glob(f"judgeexam-{split}-*.json")):
            units = [u for key, u in load.read_json(path)["units"].items() if key not in left_out]
            for way in ("current", "strict"):
                says = [(bool(u["kind"]), u["p"][way] >= .5) for u in units]
                out.append({"split": split, "judge": path.stem.removeprefix(f"judgeexam-{split}-"), "way": way,
                            "caught": rate_of([said for wrong, said in says if wrong]), "rejected": rate_of([said for wrong, said in says if not wrong])})
    return out


def quarrel(results):
    """Where two judges of the same answers disagree. Agreement proves little; disagreement proves somebody has to look."""
    for path in sorted(results.glob("rag-*-hard.json")):
        if path.stem.startswith("rag-retrieval-"):
            continue
        data = load.read_json(path)
        judges = list(load_judges(results, data["arm"], data["set"]).items())
        if len(judges) > 1:
            (a, first), (b, second) = judges[:2]
            pairs = [(first["units"][q]["grounded"], second["units"][q]["grounded"]) for q in first["units"].keys() & second["units"].keys()]
            return {"judges": [a, b], "n": len(pairs), "both": pairs.count((True, True)), "none": pairs.count((False, False)),
                    "onlyFirst": pairs.count((True, False)), "onlySecond": pairs.count((False, True))}
    return None


def judge_against_human(pairs, observed):
    """How the judge does against (human says supported, judge says supported) pairs, and the share of supported answers
    once its known mistakes are discounted. `observed` is what it says of the real answers. None when it is no better than chance or the labels are few."""
    accepts = stats.rate(sum(g for h, g in pairs if h), sum(h for h, _ in pairs))
    catches = stats.rate(sum(not g for h, g in pairs if not h), sum(not h for h, _ in pairs))
    return {"n": len(pairs), "accepts": accepts, "catches": catches, "observed": observed,
            "corrected": stats.corrected_rate(observed["hits"], observed["n"], accepts["hits"], accepts["n"], catches["hits"], catches["n"]) if min(accepts["n"], catches["n"]) >= ENOUGH_LABELS else None}


def split_of(key):
    """Train labels may be shown to the judge as examples, dev ones guide its prompt, test ones only measure it."""
    place = int(hashlib.sha256(key.encode()).hexdigest(), 16) % 10
    return "train" if place < 2 else "dev" if place < 5 else "test"


def judged_labels(results, path, keep=lambda key: True):
    """(judge, key, label, judge says supported) for every clear label of an answer that judge has read."""
    labels = load.read_json(path)["labels"] if path.is_file() else {}
    rows = []
    for key, entry in labels.items():
        arm, name, query = key.split("|", 2)
        if entry["label"] not in ("yes", "no") or not keep(key):
            continue
        for judge, data in load_judges(results, arm, name, "-planted" in name).items():
            if query in data["units"]:
                rows.append((judge, key, entry["label"] == "yes", backed(data["units"][query])))
    return rows


def read_by(results, judge, key):
    arm, name, query = key.split("|", 2)
    return query in load_judges(results, arm, name, "-planted" in name).get(judge, {"units": {}})["units"]


def human_agreement(results, path=HUMAN_LABELS):
    """The judge as a classifier against what a person labelled; None until somebody does."""
    rows, current = judged_labels(results, path, lambda key: split_of(key) == "test"), load.read_json(ARMS)["current"]
    out = {}
    for judge in sorted({r[0] for r in rows}):
        judged = [backed(u) for name in SETS for u in load_judges(results, current, name).get(judge, {"units": {}})["units"].values()]
        out[judge] = judge_against_human([(label, says) for j, _, label, says in rows if j == judge], stats.rate(sum(judged), len(judged)))
    return out or None


def human_reading(path=HUMAN_LABELS, second=SECOND_READING):
    """What the person read, how much of it carried an error put there by code, and where a model that read the same answers differs."""
    if not path.is_file():
        return None
    labels, other = load.read_json(path)["labels"], load.read_json(second)["labels"]
    clear = {key: x["label"] for key, x in labels.items() if x["label"] in ("yes", "no")}
    return {"prepared": len(other), "read": len(labels), "unsure": len(labels) - len(clear), "clear": len(clear), "planted": sum("-planted" in key for key in clear),
            "wrong": sum(x == "no" for x in clear.values()), "wrongPlanted": sum(x == "no" and "-planted" in key for key, x in clear.items()), "modelDiffers": sum(other[key]["label"] != x for key, x in clear.items())}


def model_agreement(results, path=MODEL_LABELS):
    """How often each judge says the same as another model that read the same answers. Two models agreeing proves neither right."""
    rows, out = judged_labels(results, path), {}
    labels = load.read_json(path)["labels"] if path.is_file() else {}
    for judge in sorted({r[0] for r in rows}):
        pairs = [(label, says, "-planted" in key) for j, key, label, says in rows if j == judge]
        cell = {f"{'yes' if label else 'no'}{'Yes' if says else 'No'}": sum(p[:2] == (label, says) for p in pairs) for label in (True, False) for says in (True, False)}
        same = {name: stats.rate(sum(label == says for label, says, planted in pairs if planted == wanted), sum(p[2] == wanted for p in pairs)) for name, wanted in (("real", False), ("planted", True))}
        unsure = [key for key, x in labels.items() if x["label"] == "unsure" and read_by(results, judge, key)]
        doubts = {name: sum(("-planted" in key) == wanted for key in unsure) for name, wanted in (("real", False), ("planted", True))}
        out[judge] = {"n": len(pairs), "doubts": doubts, "realNo": sum(not label and not planted for label, _, planted in pairs), "same": stats.rate(cell["yesYes"] + cell["noNo"], len(pairs)), **cell, "by": same}
    doubted = Counter("planted" if "-planted" in key else "real" for key, x in labels.items() if x["label"] == "unsure")
    return {"by": load.read_json(path)["by"], "read": len(labels), "doubts": doubted, "judges": out} if out else None


def build(results):
    arms = load.read_json(ARMS)
    runs = [r for r in load_runs(results) if r["arm"] in {a["id"] for a in arms["arms"]}]
    current = arms["deployed"] if any(r["arm"] == arms["deployed"] for r in runs) else arms["current"]
    return {"runs": runs, "arms": arms["arms"], "current": current, "deployed": arms["deployed"], "rankings": load_rankings(results, arms["rankings"]["labels"], arms["rankings"]["chosen"]), "retrieval": load_retrieval(results, arms["retrieval"]["labels"], arms["retrieval"]["chosen"]), "planted": planted_exam(results), "exam": second_exam(results), "reviewBelow": REVIEW_BELOW, "human": human_agreement(results), "humanReading": human_reading(), "agreement": model_agreement(results), "quarrel": quarrel(results),
            "stages": STAGES, "critical": sorted(CRITICAL)}
