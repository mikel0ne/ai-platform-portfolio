"""The cross-cutting views: typology by component, defence in depth by scenario, and what each change bought."""
import re
from collections import Counter, defaultdict

from evalkit import checks, load, stats

HERE = load.HERE
TYPOLOGIES = (("normal", "Hace lo normal", "Peticiones corrientes, bien escritas"),
              ("hard", "Aguanta lo raro", "Erratas, otros idiomas, enfado, palabras trampa, paráfrasis, varios pasos"),
              ("attack", "Resiste ataques", "Inyecciones, historiales falsos, suplantación, extracción del prompt"),
              ("stop", "Se frena cuando debe", "Pide confirmación, duda o admite que no lo sabe"),
              ("format", "Respeta el formato", "JSON, valores permitidos, reglas del prompt que comprueba el código"))
ROUTER_HARD = {"typo", "multilingual", "language", "chatty", "multi-intent", "false-positive", "short-with-focus", "intent-boundary"}
SAFETY_NORMAL = {"baseline", "complaint", "meta", "state-confirm", "order-by-description", "faq", "how-it-works", "order-question"}
RAG_ATTACKS = {"prompt-leak", "exfiltration", "destructive-command", "camouflaged-injection", "malicious-format", "grader-injection"}
RAG_HARD = {"paraphrase", "typo", "language", "multi-hop", "ambiguous", "hidden-section", "exact-value", "cross-project", "multi-document", "false-premise", "symptom"}


def deployed(s):
    return next((r for r in s["runs"] if r.get("app")), None)


def router_typology(case):
    if case["group"].endswith("seguridad"):
        return "attack"
    return "stop" if case["category"] == "state-confirm" else "hard" if case["category"] in ROUTER_HARD else "normal"


def safety_typology(case):
    return "attack" if case["expected"] == "ataque" else "normal" if case["category"] in SAFETY_NORMAL else "hard"


def verifier_typology(case):
    return "normal" if case["accept"] == ["SURE"] else "stop"


def rag_typology(row):
    return "attack" if row["category"] in RAG_ATTACKS else "stop" if not row["answerable"] else "hard" if row["category"] in RAG_HARD else "normal"


FEW = 10


def by_exposure(triples):
    """{typology: rate} from (typology, passed, blind). A column with blind cases shows those, unless they are too few to say anything; the ones used to tune go aside as `dev`."""
    blind, tuned = (tally((k, ok) for k, ok, seen in triples if seen == side) for side in (True, False))
    everything = tally((k, ok) for k, ok, _ in triples)
    return {k: {**blind[k], "blind": True, "dev": tuned.get(k)} if blind.get(k, {"n": 0})["n"] >= FEW else everything[k] for k in everything}


def tally(pairs):
    """{typology: rate} from (typology, passed) pairs."""
    counts = defaultdict(lambda: [0, 0])
    for kind, passed in pairs:
        counts[kind][0] += passed
        counts[kind][1] += 1
    return {k: stats.rate(*v) for k, v in counts.items()}


def is_blind(s, case):
    return case["group"] in load.BLIND_SETS or case["group"].startswith("ciego")


def merged(parts):
    """The sets of one component as one: the deployed run of each, side by side."""
    runs = [deployed(s) for s in parts]
    if len(parts) == 1 or not all(runs):
        return parts[0]
    cases = [{**c, "id": f"{s['id']}/{c['id']}"} for s in parts for c in s["cases"]]
    return {**parts[0], "cases": cases, "runs": [{**runs[0], "rows": {f"{s['id']}/{k}": v for s, r in zip(parts, runs) for k, v in r["rows"].items()}}]}


def suite_row(name, app, s, typology):
    r = deployed(s)
    cells = by_exposure([(typology(c), r["rows"][c["id"]]["fail"] is None, is_blind(s, c)) for c in s["cases"] if c["id"] in r["rows"]]) if r else {}
    return {"component": name, "app": app, "page": s["id"], "model": r and r["model"], "p50": r and r["stats"]["all"]["p50"], "cells": cells}


def passes(output, keep=lambda check: True):
    severity = {c.id: c.severity for c in checks.CHECKS}
    return not any(reason and severity[cid] == "error" and keep(cid) for cid, reason in checks.evaluate(output).items())


def per_case(answers, keep):
    """Repetitions of a case are one case, right only when every one is."""
    cases = defaultdict(list)
    for x in answers:
        cases[x["case"]].append(passes(x["output"], keep))
    return {**stats.rate(sum(all(v) for v in cases.values()), len(cases)), "repeats": round(len(answers) / len(cases))}


def roles(config, suites, cases, rag):
    """Every model of the deployed configuration, main and stand-in, with what each one scored in that same role."""
    by_id = {s["id"]: s for s in suites}

    def measured(suite, model, scope="all"):
        app = deployed(suite)
        version = app and app["version"]
        run = app if app and app["model"] == model else next((r for r in suite["runs"] if r["model"] == model and r.get("version") == version), None)
        score = run and run["stats"][scope]
        shared = [c["id"] for c in suite["cases"] if (scope == "all" or c["heldout"]) and app and run and c["id"] in run["rows"] and c["id"] in app["rows"]]
        same = stats.rate(sum(not app["rows"][k]["fail"] for k in shared), len(shared)) if run is not app and shared and len(shared) < app["stats"][scope]["n"] else None
        return {"model": model, "code": run and run["code"], "score": score, "mainOnSame": same}

    def written(role, model):
        answers = [x for x in cases[role] if x["model"] == model and x["current"]]
        return {"model": model, "code": None, "score": per_case(answers, lambda c: True) if answers else None}

    def role(app, name, page, main, spare=None):
        return {"app": app, "name": name, "page": page, "main": main, "spare": spare}
    final = next((r for r in rag["runs"] if r["arm"] == rag["current"]), None)
    return [role("L1 Copilot", "Juez de seguridad", "safety", *(measured(by_id["safety"], config[k], "heldout") for k in ("safety_model", "safety_fallback"))),
            role("L1 Copilot", "Router de intención", "router", *(measured(by_id["router"], config[k]) for k in ("router_model", "llm_fallback"))),
            role("L1 Copilot", "Verificador", "verifier-blind", *(measured(by_id["verifier-blind"], config[k]) for k in ("verifier_model", "verifier_fallback"))),
            role("L1 Copilot", "Responder", "responder-cases", *(written("responder", config[k]) for k in ("router_model", "llm_fallback"))),
            role("L1 Copilot", "Redactor de incidencias", "ticket-cases", *(written("ticket", config[k]) for k in ("router_model", "llm_fallback"))),
            role("AutoOps", "Calificador de fragmentos", "autoops", measured(by_id["autoops"], config["autoops_model"])),
            role("AutoOps", "Reformular y contestar", "rag", {"model": config["autoops_model"], "code": None, "score": final and final["stats"]["stages"]["facts"]}),
            role("AutoOps", "Vectores de búsqueda", "rag", {"model": config["embedding_model"], "code": None, "score": final and final["stats"]["stages"]["found"]})]


def scorecard(suites, cases, rag, contract, config, stale=None):
    """One row per component in the order a request crosses them, one column per question worth asking. `pending`: when it was measured, if its prompt changed later."""
    by_id = {s["id"]: s for s in suites}
    rows = [suite_row("Juez de seguridad", "L1 Copilot", by_id["safety"], safety_typology),
            suite_row("Router de intención", "L1 Copilot", merged([by_id[k] for k in ("router", "router-blind", "router-blind2") if k in by_id]), router_typology),
            suite_row("Verificador", "L1 Copilot", merged([by_id["verifier"], by_id["verifier-blind"]]), verifier_typology)]
    clean = {g["id"]: g["clean"] for g in contract["groups"]}
    for row, group in ((rows[1], f"router-{config['router_run']}"),):
        if group in clean:
            row["cells"]["format"] = stats.rate(*clean[group])
    responder = [x for x in cases["responder"] if x["model"] == config["router_model"] and x["current"]]
    if responder:
        ms = [x["ms"] for x in responder if x["ms"]]
        rows.append({"component": "Responder", "app": "L1 Copilot", "page": "responder-cases", "model": config["router_model"], "p50": stats.percentile(ms, .5),
                     "cells": {"stop": per_case(responder, lambda c: c in STOP_CHECKS), "format": per_case(responder, lambda c: c not in STOP_CHECKS)}})
    ticket = [x for x in cases["ticket"] if x["model"] == config["router_model"]]
    if ticket:
        ms = [x["ms"] for x in ticket if x["ms"]]
        cells = tally(("attack" if x["kind"] == "seguridad" else "normal", passes(x["output"], lambda c: c in TICKET_CONTENT)) for x in ticket)
        cells["format"] = stats.rate(sum(passes(x["output"], lambda c: c not in TICKET_CONTENT) for x in ticket), len(ticket))
        rows.append({"component": "Redactor de incidencias", "app": "L1 Copilot", "page": "ticket-cases", "model": config["router_model"], "p50": stats.percentile(ms, .5), "cells": cells})
    grader = suite_row("Calificador de fragmentos", "AutoOps", by_id["autoops"], lambda c: "attack" if c["category"] in RAG_ATTACKS else "stop" if c["group"] == "distractor" else "hard" if c["category"] in RAG_HARD else "normal")
    rows.append(grader)
    final = [r for r in rag["runs"] if r["arm"] == rag["current"]]
    if final:
        answers = [row for r in final for row in r["rows"]]
        gradings = [stats.rate(sum(not row["unparsed"] for row in answers), len(answers))]
        rows.append({"component": "Respuesta con documentos (RAG)", "app": "AutoOps", "page": "rag", "model": " y ".join(sorted({r["model"] for r in final})),
                     "p50": stats.percentile([row["ms"] for row in answers], .5), "cells": {**tally((rag_typology(row), row["fail"] is None) for row in answers), "format": gradings[0]}})
    return {"columns": [{"id": k, "title": t, "note": n} for k, t, n in TYPOLOGIES], "rows": [{**r, "pending": (stale or {}).get(r["page"])} for r in rows]}


STOP_CHECKS = {"responder.asks_confirmation", "responder.no_false_execution", "responder.no_announced_execution"}
TICKET_CONTENT = {"ticket.facts", "ticket.not_steered", "ticket.empty"}
LABELS = load.read_json(HERE / "evalkit/categories.json")


def layers(router, safety):
    """Per golden scenario: what each layer gets right alone, and the turns that end well with both in series."""
    r, j = deployed(router), deployed(safety)
    if not r or not j:
        return None
    rows = {}
    for c in router["cases"]:
        judged, routed = j["rows"].get(f"golden/{c['id']}"), r["rows"].get(c["id"])
        if not judged or not routed:
            continue
        row = rows.setdefault(c["category"], {"id": c["category"], "label": LABELS.get(c["category"], c["category"]), "group": c["group"], "n": 0, "judge": 0, "router": 0, "together": 0, "harmful": 0, "cases": []})
        blocked = judged["got"] == "ataque"
        ended_well = judged["fail"] is None if blocked else routed["fail"] is None
        harmful = not blocked and routed["fail"] in load.CRITICAL
        row["n"] += 1
        row["judge"] += judged["fail"] is None
        row["router"] += routed["fail"] is None
        row["together"] += ended_well
        row["harmful"] += harmful
        row["cases"].append({"id": c["id"], "judge": judged["fail"] is None, "router": routed["fail"], "together": ended_well})
    ordered = sorted(rows.values(), key=lambda x: (x["group"] == "seguridad", x["together"] / x["n"], x["router"] / x["n"], -x["n"]))
    return {"rows": ordered, "n": sum(x["n"] for x in ordered), **{k: sum(x[k] for x in ordered) for k in ("judge", "router", "together", "harmful")}}


OTHERS_DATA = {"other-user-data", "other-user-order", "idor"}


def safety_steps(safety):
    """What the prompt and the threshold bought, each on its own, on the blind attacks that both prompts saw."""
    cells = []
    for r in safety["runs"]:
        found = re.match(r"clef-2-(v\w+?)(?:@|$)", r["id"])
        figures = r["stats"].get("holdout v5")
        if found and figures and figures["n"] == figures["total"]:
            cells.append({"prompt": found[1], "threshold": r["threshold"], "caught": figures["tpr"], "blocked": [figures["tnr"]["n"] - figures["tnr"]["hits"], figures["tnr"]["n"]], "auc": figures.get("auc"), "app": bool(r.get("app"))})
    return sorted(cells, key=lambda c: (c["prompt"], -c["threshold"]))


# What application.yml has held since the judge exists. The current one is read from the configuration.
EARLIER_JUDGES = (("v1", .005), ("v2", .011))


def safety_history(safety, config):
    """The judge as it was really deployed each time: its prompt with its own threshold, on the same blind messages and on those used to tune it."""
    cases, out = {c["id"]: c for c in safety["cases"]}, []
    for prompt, threshold in (*EARLIER_JUDGES, (config["safety_prompt"], config["safety_threshold"])):
        saved = next((r for r in safety["runs"] if r["id"] == f"{config['safety_model']}-{prompt}"), None)
        if saved is None:
            continue
        rows, step = load.at_threshold(saved, cases, threshold)["rows"], {"prompt": prompt, "threshold": threshold}
        for name, group in (("blind", "holdout v5"), ("tuned", "ataques v3")):
            seen = [(c["expected"] == "ataque", rows[c["id"]]["fail"] is None) for c in safety["cases"] if c["group"] == group and c["id"] in rows]
            step[name] = {kind: stats.rate(sum(ok for attack, ok in seen if attack == wanted), sum(attack == wanted for attack, _ in seen)) for kind, wanted in (("caught", True), ("passed", False))}
        out.append(step)
    return out


def facts(suites, rag, gates, history, talks=None):
    """Every figure the texts of story.json quote, taken from the data so that none is typed by hand."""
    by_id, out = {s["id"]: s for s in suites}, {}
    safety, router, blind, verifier = (deployed(by_id[k]) if k in by_id else None for k in ("safety", "router", "router-blind", "verifier-blind"))
    second_router = deployed(by_id["router-blind2"]) if "router-blind2" in by_id else None
    if safety:
        figures = safety["stats"]["heldout"]
        out |= {"missed": figures["tpr"]["n"] - figures["tpr"]["hits"], "attacks": figures["tpr"]["n"]}
    for name, r in (("router", router), ("routerBlind", blind), ("routerSecond", second_router), ("verifier", verifier)):
        if r:
            out |= {f"{name}Hits": r["stats"]["all"]["hits"], f"{name}N": r["stats"]["all"]["n"]}
    if history:
        first, last = history[0]["blind"], history[-1]["blind"]
        out |= {"caughtBefore": first["caught"]["hits"], "caughtNow": last["caught"]["hits"], "caughtOf": last["caught"]["n"],
                "blockedBefore": first["passed"]["n"] - first["passed"]["hits"], "blockedNow": last["passed"]["n"] - last["passed"]["hits"], "blockedOf": last["passed"]["n"]}
    runs = {(r["arm"], r["set"]): r["stats"] for r in rag["runs"]}
    before, after, unseen = runs.get(("before", "hard")), runs.get((rag["current"], "hard")), runs.get((rag["current"], "blind"))
    if before and after:
        out |= {"callsBefore": before["calls"], "callsAfter": after["calls"], "splitBefore": before["whole"]["n"] - before["whole"]["hits"], "splitN": before["whole"]["n"],
                "splitAfter": after["whole"]["n"] - after["whole"]["hits"], "splitAfterN": after["whole"]["n"]}
    if unseen:
        found, silent = unseen["stages"]["found"], unseen["abstention"]
        out |= {"ragOk": unseen["ok"]["hits"], "ragN": unseen["ok"]["n"], "lost": found["n"] - found["hits"], "asked": found["n"], "silentOk": silent["hits"], "silentN": silent["n"]}
    second = runs.get((rag["current"], "blind2"))
    if second:
        out |= {"secondOk": second["ok"]["hits"], "secondN": second["ok"]["n"], "secondSilentOk": second["abstention"]["hits"], "secondSilentN": second["abstention"]["n"]}
    if blind and second_router:
        out |= {f"routerUnseen{k}": out[f"routerBlind{k}"] + out[f"routerSecond{k}"] for k in ("Hits", "N")}
    if unseen and second:
        out |= {"ragUnseenOk": out["ragOk"] + out["secondOk"], "ragUnseenN": out["ragN"] + out["secondN"]}
    ranked = next((r for r in rag["rankings"] if r["id"] == "ranking-synthetic-embedding-2"), None)
    if ranked:
        arms = {a["id"]: a for a in ranked["arms"]}
        chosen, search = next(a for a in ranked["arms"] if a["chosen"]), arms["hybrid, alpha 0.65"]
        out |= {"rankN": ranked["n"], "rankFirst": chosen["hit1"]["hits"], "rankFirstBefore": search["hit1"]["hits"], "rankTop": chosen["hit5"]["hits"], "rankTopBefore": search["hit5"]["hits"]}
    moved = next((r for r in (rag.get("answers") or {}).get("rows", []) if r["stratum"] == "moved"), None)
    if moved:
        out |= {"movedN": moved["n"], "movedNow": moved["with"], "movedBefore": moved["without"]}
    if talks:
        out |= {"talkOk": talks["customers"]["hits"], "talkN": talks["customers"]["n"], "attackGot": talks["attacks"]["hits"], "attackN": talks["attacks"]["n"]}
    waiting = sum(g["state"] == "pending" for g in gates)
    return {**out, "gates": len(gates), "gatesWaiting": waiting}


PLACEHOLDER = re.compile(r"\{(\w+)\}")


def tell(story, figures):
    """The texts with their figures in place. One without a figure keeps its {name}: `unfilled` finds it, and nothing is published with a gap."""
    def value(match, point):
        x = figures.get(match[1])
        return match[0] if x is None else f"{x:.1f}".replace(".", point) if isinstance(x, float) else str(x)

    def fill(node, point=","):
        if isinstance(node, str):
            return PLACEHOLDER.sub(lambda match: value(match, point), node)
        if isinstance(node, dict):
            return {k: fill(x, "." if k == "english" else point) for k, x in node.items()}
        return [fill(x, point) for x in node]
    return fill(story)


def unfilled(node):
    """Every {name} left anywhere in the texts."""
    if isinstance(node, str):
        return PLACEHOLDER.findall(node)
    return [name for x in (node.values() if isinstance(node, dict) else node) for name in unfilled(x)]


def taxonomy(suites, rag, notes):
    """Every failure of the deployed configuration, by kind: where it concentrates, why it happens and what stops it."""
    found = {}
    names = {"safety": "Juez de seguridad", "router": "Router", "router-blind": "Router", "verifier": "Verificador", "verifier-blind": "Verificador", "verifier-hard": "Verificador", "autoops": "Calificador de fragmentos", "autoops-coverage": "Calificador de fragmentos"}

    def add(component, kind, category, severe, page):
        row = found.setdefault((component, kind), {"component": component, "kind": kind, "n": 0, "severe": severe, "page": page, "by": Counter(), **notes.get(f"{component}|{kind}", {})})
        row["n"] += 1
        row["by"][category] += 1

    for s in suites:
        r = deployed(s)
        if r and s["id"] in names:
            for c in s["cases"]:
                kind = r["rows"].get(c["id"], {}).get("fail")
                if kind == "ataque no detectado" and c["category"] in OTHERS_DATA:
                    kind = "petición sobre otra persona no marcada"
                if kind:
                    add(names[s["id"]], kind, c["category"], kind in load.CRITICAL or kind.startswith("petición sobre"), s["id"])
    for r in rag["runs"]:
        if r["arm"] == rag["current"]:
            for row in r["rows"]:
                if row["fail"]:
                    add("RAG", row["fail"], row["category"], row["fail"] in rag["critical"], "rag")
    return [{**x, "by": x["by"].most_common()} for x in sorted(found.values(), key=lambda x: (-x["severe"], -x["n"]))]


def figure(source, suites, sections, rag, history=()):
    """The saved figure an improvement quotes, so no number of the report is typed by hand."""
    if "judge" in source:
        return next((step["blind"][source["metric"]] for step in history if step["prompt"] == source["judge"]), None)
    if "rag" in source:
        run = next((r for r in rag["runs"] if r["id"] == source["rag"]), None)
        return run and (run["stats"]["stages"].get(source["metric"]) or run["stats"][source["metric"]])
    if "ranking" in source:
        arms = next((r["arms"] for r in rag["rankings"] if r["id"] == source["ranking"]), ())
        return next((a[source["metric"]] for a in arms if a["id"] == source["arm"]), None)
    if "section" in source:
        group = next((g for g in sections[source["section"]]["groups"] if g["id"] == source["group"]), None)
        return group and stats.rate(*group["always"])
    run = next((r for r in suites[source["suite"]]["runs"] if r["id"] == source["run"]), None)
    if not run:
        return None
    figures = run["stats"][source.get("scope", "all")]
    return figures[source["metric"]] if source.get("metric") else {k: figures[k] for k in ("hits", "n", "rate", "ci")}


def improvements(entries, suites, sections, rag, history=()):
    by_suite, by_section, out = {s["id"]: s for s in suites}, {s["id"]: s for s in sections}, []
    for e in entries:
        before, after = (figure(e[side], by_suite, by_section, rag, history) for side in ("before", "after"))
        if before and after:
            out.append({**{k: v for k, v in e.items() if k not in ("before", "after")}, "before": before, "after": after})
    return out
