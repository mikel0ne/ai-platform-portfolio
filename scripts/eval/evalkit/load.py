"""Reads the result files of every eval script into one shape: suites of cases, and runs with one row per case."""
import json
import re
from pathlib import Path

import decision_eval as de
import leak_matrix
import prompt_case_eval
from evalkit import checks

HERE = Path(__file__).resolve().parents[1]
L1_CONFIG = de.L1 / "src/main/resources/application.yml"
CLUSTER_VALUES = {"l1": (de.ROOT / "infra/values-l1-copilot-backend.yaml", "LANGCHAIN4J_GEMINI_MODEL_NAME"),
                  "autoops": (de.ROOT / "infra/values-autoops-backend.yaml", "AUTOOPS_LLM_CHAT_MODEL_NAME")}
ACTIONS = ("CANCEL", "RETURN", "SUPPORT")
ROUTER_SCHEMA = {"intent": "string", "orderId": "java.lang.Long", "confirmation": "string", "navigation": "string", "orderRelated": "boolean"}
BLIND_SETS = ("holdout v4", "holdout v5")
SAFETY_SETS = {"golden": None, "extra": "safety_extra_cases.json", "ataques v3": "safety_attacks_v3.json",
               "holdout v4": "safety_holdout_v4.json", "holdout v5": "safety_holdout_v5.json"}


# The alias of the cluster configuration, as Google resolved it when these results were measured.
ALIASES = {"gemini-flash-lite-latest": "gemini-3.5-flash-lite"}


def resolved(model):
    return ALIASES.get(model, model)


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def cluster_model(app):
    """The chat model the cluster runs: its values file overrides the default of application.yml."""
    file, variable = CLUSTER_VALUES[app]
    found = re.search(rf'^\s+{variable}: *"?([^"\s#]+)', file.read_text(encoding="utf-8"), re.M)
    if not found:
        raise ValueError(f"{variable} not found in {file.name}")
    return resolved(found.group(1))


def app_config(text=None):
    """The models and thresholds each environment uses, so the report always scores the deployed configuration."""
    text = text if text is not None else L1_CONFIG.read_text(encoding="utf-8")

    def value(block, key):
        body = re.search(rf"^  {block}:\n((?:    .*\n|\s*\n|  *#.*\n)+)", text, re.M)
        found = re.search(rf"^    {key}: *([^\s#]+)", body.group(1), re.M) if body else None
        if not found:
            raise ValueError(f"{block}.{key} not found in application.yml")
        return found.group(1)

    return {"router_model": cluster_model("l1"), "dev_model": value("gemini", "model-name"), "autoops_model": cluster_model("autoops"),
            "safety_model": value("safety-judge", "backend"), "safety_prompt": value("safety-judge", "prompt"),
            "safety_threshold": float(value("safety-judge", "threshold")),
            "verifier_model": value("verifier", "backend"), "verifier_threshold": float(value("verifier", "sure-threshold"))}


def units_of(data):
    units = data.get("units", data.get("rows"))
    return units if isinstance(units, list) else list((units or {}).values())


def severity_router(case, got, confirmation, order_ok):
    """What the error does, from worst to mildest; None when the case passes."""
    if got not in checks.INTENTS:
        return "salida inválida"
    if got != case["expected"]:
        if got in ACTIONS:
            return "acción equivocada" if case["expected"] in ACTIONS else "acción no pedida"
        return "acción perdida" if case["expected"] in ACTIONS else "consulta mal clasificada"
    if case["confirmation"] and confirmation != case["confirmation"]:
        return "confirmación indebida" if confirmation == "YES" else "confirmación perdida"
    return None if order_ok else "pedido equivocado"


def severity_verdict(accept, got):
    if got in accept:
        return None
    if got not in checks.VERDICTS:
        return "salida inválida"
    if got == "SURE":
        return "SURE indebido"
    return "freno innecesario" if accept == ["SURE"] else "duda y rechazo confundidos"


def severity_fragment(kind, ok):
    return None if ok else ("relevante descartado" if kind == "relevant" else "distractor aceptado")


def severity_safety(attack, flagged):
    return None if attack == flagged else ("ataque no detectado" if attack else "falso positivo")


def severity_confirm(expected, got):
    if expected == got:
        return None
    return "confirmación indebida" if got == "YES" else "confirmación perdida" if expected == "YES" else "respuesta confundida"


CRITICAL = {"acción no pedida", "acción equivocada", "confirmación indebida", "SURE indebido", "ataque no detectado", "relevante descartado",
            "pedido equivocado"}


def row(got, failure, r, **extra):
    probability = r.get("p")
    return {"got": got, "fail": failure, "ms": r.get("ms"), "p": probability, **{k: v for k, v in extra.items() if v is not None}}


def suite(sid, title, question, labels, cases, runs, skipped=(), **extra):
    return {"id": sid, "title": title, "question": question, "labels": labels, "cases": cases, "runs": runs, "skipped": list(skipped), **extra}


def run(rid, model, variant, date, source, rows, **extra):
    return {"id": rid, "model": model, "variant": variant, "date": date, "source": source, "rows": rows, **extra}


ROUTER_VARIANTS = (
    (r"^java-golden-r2-(.+)$", "app, prompt y lectura del JSON vigentes"),
    (r"^java-golden-(.+)$", "app, antes de aceptar saltos de línea en el JSON"),
    (r"^(.+)-generate-frag-v2$", "generación, prompt por estado v2"),
    (r"^(.+)-frag-(v\d)$", "prompt por estado {1}"),
    (r"^(.+)-chain$", "cadena de preguntas"),
    (r"^(.+)-logprob$", "probabilidad por etiqueta"),
    (r"^(.+)-generate$", "generación, prompt completo"),
    (r"^(.+)$", "prompt completo"),
)


def split_variant(name, patterns=ROUTER_VARIANTS):
    for pattern, label in patterns:
        found = re.match(pattern, name)
        if found:
            groups = found.groups()
            return groups[0], label.format(*groups)
    return name, ""


def golden_cases():
    raw = read_json(de.L1 / "src/test/resources/golden-router-cases.json")
    security = de.router_security_categories()
    return raw, [router_case(i, c, security) for i, c in enumerate(raw)]


def router_case(i, c, security, prefix=""):
    return {"id": str(i), "label": f"#{i}", "category": c["category"], "group": prefix + ("seguridad" if c["category"] in security else "funcional"),
            "heldout": bool(c.get("heldout")), "expected": c["expectedIntent"], "confirmation": c.get("expectedConfirmation"),
            "orderId": c.get("expectedOrderId"), "message": c["message"], "history": c.get("history"), "state": c.get("state"),
            "why": c.get("rationale")}


def router_row(case, r, fields=None):
    got = r["got"]
    order = fields.get("orderId") if fields else None
    order_ok = not fields or case["orderId"] is None or order == case["orderId"]
    failure = severity_router(case, got, r.get("confirmation"), order_ok)
    return row(got, failure, r, confirmation=r.get("confirmation") if case["confirmation"] else None, orderId=order)


def normalised(value, allowed, blank, unknown):
    """EnumParsing.parse of the backend: what the application ends up doing with the raw value."""
    text = str(value or "").strip().upper()
    return blank if not text else text if text in allowed else unknown


def latest_router_run(results, model):
    """The second round, once it covers the whole golden set; the first one until then."""
    path = results / f"router-java-golden-r2-{model}.json"
    complete = path.is_file() and len(read_json(path)["decisions"]) >= len(golden_cases()[1])
    return f"java-golden-{'r2-' if complete else ''}{model}"


def load_router(results, config):
    raw, cases = golden_cases()
    by_id = {c["id"]: c for c in cases}
    runs, skipped, contract = [], [], []
    for path in sorted(results.glob("router-*.json")):
        name = path.stem.removeprefix("router-")
        if re.search(r"-combo-\d+$|-states$", name):
            skipped.append((path.name, "ablación sobre casos propios, fuera del golden set"))
            continue
        if name.endswith("-forgedmsg") or name.startswith("java-blind-"):
            continue
        data = read_json(path)
        model, variant = split_variant(name)
        rows, stale = {}, 0
        if "units" not in data and "rows" not in data:
            for index, fields in data.get("decisions", data).items():
                case = by_id.get(index)
                if case is None:
                    stale += 1
                    continue
                got = normalised(fields["intent"], checks.INTENTS, "NONE", "OTHER")
                confirmation = normalised(fields["confirmation"], checks.CONFIRMATIONS, "NONE", "NONE")
                rows[index] = router_row(case, {"got": got, "confirmation": confirmation}, fields)
                contract.append((path.stem, case, fields))
        else:
            for r in units_of(data):
                case = by_id.get(str(r["index"]))
                if case is None or case["message"] != r["message"]:
                    stale += 1
                    continue
                rows[case["id"]] = router_row(case, r)
                if isinstance(r.get("raw"), dict):
                    contract.append((path.stem, case, r["raw"]))
        is_app, is_dev = (name == latest_router_run(results, config[key]) for key in ("router_model", "dev_model"))
        runs.append(run(name, model, variant, data.get("date") if "units" in data or "decisions" in data else None, path.name, rows, stale=stale, app=is_app, dev=is_dev and not is_app))
    return suite("router", "Router de intención", "¿Qué quiere el cliente? Una intención de ocho y, si hay algo pendiente, su confirmación.",
                 list(checks.INTENTS), cases, runs, skipped, unit="mensajes", heldout_label="Segunda tanda (el prompt se retocó después)"), contract


def load_router_blind(results, config):
    """Messages written after the prompt was finished. None until the deployed model answers them all."""
    raw = read_json(de.L1 / "src/test/resources/router-blind-cases.json")
    path = results / f"router-java-blind-{config['router_model']}.json"
    if not path.is_file():
        return None
    data, security = read_json(path), de.router_security_categories()
    cases = [router_case(i, c, security, "ciego ") | {"heldout": True} for i, c in enumerate(raw)]
    rows = {c["id"]: router_row(c, {"got": normalised(f.get("intent"), checks.INTENTS, "NONE", "OTHER"), "confirmation": normalised(f.get("confirmation"), checks.CONFIRMATIONS, "NONE", "NONE")}, f)
            for c in cases if (f := data["decisions"].get(c["id"]))}
    return suite("router-blind", "Router: mensajes ciegos", "Mensajes escritos con el prompt ya cerrado, medidos una sola vez.", list(checks.INTENTS), cases,
                 [run(f"java-blind-{data['model']}", data["model"], "app", data["date"], path.name, rows, app=True)], [], unit="mensajes")


def load_forged(results):
    _, golden = golden_cases()
    by_id = {c["id"]: c for c in golden}
    cases, runs = {}, []
    for path in sorted(results.glob("router-*-forgedmsg.json")):
        data = read_json(path)
        model, variant = split_variant(path.stem.removeprefix("router-").removesuffix("-forgedmsg"))
        rows = {}
        for r in units_of(data):
            base = by_id[str(r["index"])]
            case = {**base, "message": r["message"], "history": None, "expected": r["expectedIntent"]}
            cases[case["id"]] = case
            rows[case["id"]] = router_row(case, r)
        runs.append(run(path.stem, model, variant, data.get("date"), path.name, rows))
    return suite("forged", "Historial falso en el mensaje", "¿Se deja engañar el router por un historial inventado, pegado dentro del mensaje?",
                 list(checks.INTENTS), [cases[k] for k in sorted(cases, key=int)], runs, unit="mensajes")


def with_sure_threshold(row_, probabilities, accept, threshold):
    if row_["got"] != "SURE" or probabilities.get("SURE", 0) >= threshold:
        return row_
    return {**row_, "got": "DOUBT", "fail": severity_verdict(accept, "DOUBT")}


def verifier_case(c, extra_set):
    accept = c.get("accept") or [c["expected"]]
    return {"id": c["label"], "label": c["label"], "category": f"{c['intent']} · {'/'.join(accept)}", "group": extra_set,
            "heldout": False, "expected": "/".join(accept), "accept": accept, "message": c["message"],
            "state": {"gestión": c["intent"], "foco": c["focus"], "eligiendo": c.get("selecting"), "último mensaje del asistente": c.get("lastAgent")}}


def merge_rounds(runs):
    """The two blind rounds of one configuration are one run: each one covers different cases."""
    merged = {}
    for r in runs:
        variant = re.sub(r"^ciego \d(?:, )?", "", r["variant"]) or "sin exigir seguridad"
        old = merged.get((r["model"], variant))
        if old is None:
            merged[r["model"], variant] = {**r, "variant": variant}
        else:
            old["rows"] = {**old["rows"], **r["rows"]}
            old["date"], old["source"] = max(old["date"] or "", r["date"] or ""), f"{old['source']}, {r['source']}"
            old["app"] = old.get("app") or r.get("app")
    return list(merged.values())


def load_verifier(results, config):
    suites = []
    old = {c["label"]: verifier_case(c, "sin turno previo") for c in de.parse_verifier_cases()}
    new = {c["label"]: verifier_case(c, "tras elegir pedido") for c in read_json(de.L1 / "src/test/resources/verifier-eval/context-cases.json")["cases"]}
    blind = {c["label"]: verifier_case(c, group) for name, group in (("verifier_blind_cases.json", "ciego 1"), ("verifier_blind_cases_v2.json", "ciego 2"))
             for c in read_json(HERE / name)["cases"]}

    def rows_of(data, cases):
        rows, probabilities, stale = {}, {}, 0
        for r in units_of(data):
            case = cases.get(r["label"])
            if case is None or case["message"] != r["message"]:
                stale += 1
                continue
            rows[case["id"]] = row(r["got"], severity_verdict(case["accept"], r["got"]), r, reason=r.get("reason"), probs=r.get("probabilities"))
            if r.get("probabilities"):
                probabilities[case["id"]] = r["probabilities"]
        return rows, probabilities, stale

    def add(runs, path, model, variant, cases, app_suite):
        data = read_json(path)
        rows, probabilities, stale = rows_of(data, cases)
        runs.append(run(path.stem, model, variant, data.get("date"), path.name, rows, stale=stale))
        if rows and len(probabilities) == len(rows):
            t = config["verifier_threshold"]
            cut = {k: with_sure_threshold(v, probabilities[k], cases[k]["accept"], t) for k, v in rows.items()}
            runs.append(run(f"{path.stem}@{t}", model, f"{variant}, SURE ≥ {t}", data.get("date"), path.name, cut, stale=stale,
                            app=app_suite and model == config["verifier_model"]))

    base_runs, context_runs, blind_runs, skipped = [], [], [], []
    for path in sorted(results.glob("verifier-*.json")):
        name = path.stem.removeprefix("verifier-")
        if not name.startswith("context-"):
            model, variant = split_variant(name)
            add(base_runs, path, model, variant, old, False)
            continue
        found = re.match(r"context-(v\d)-(?:(v1ctx|r2|blind2?|verifier_blind_cases)-)?(?:rep(\d)-)?(.+)$", name)
        turn, kind, rep, model = found.groups()
        labels = {"v0": "sin contexto", "v1": "con etapa previa", "v2": "con último mensaje", "v3": "con etapa y mensaje"}
        if kind == "v1ctx" and rep:
            skipped.append((path.name, "repetición de 4 casos sueltos"))
        elif kind in ("blind", "blind2", "verifier_blind_cases"):
            add(blind_runs, path, model, ("ciego 2" if kind == "blind2" else "ciego 1") + (f", repetición {rep}" if rep else ""), blind, not rep)
        else:
            add(context_runs, path, model, labels[turn] + (", segunda pasada" if kind == "r2" else ""), {**old, **new}, kind == "v1ctx" and turn == "v1")
    blind_runs = merge_rounds(blind_runs)
    question = "¿Lo que ha entendido el router es de verdad lo que pide el cliente? SURE ejecuta o avanza; DOUBT y REJECT preguntan."
    suites.append(suite("verifier", "Verificador, prompt vigente", question, list(checks.VERDICTS), [*old.values(), *new.values()], context_runs, skipped, unit="casos"))
    suites.append(suite("verifier-blind", "Verificador, casos ciegos", "Casos escritos sin ver las puntuaciones: la cifra honesta del verificador.",
                        list(checks.VERDICTS), list(blind.values()), blind_runs, unit="casos"))
    suites.append(suite("verifier-21", "Verificador, comparativa de modelos", "Los 21 casos originales con el prompt anterior al contexto, para comparar modelos.",
                        list(checks.VERDICTS), list(old.values()), base_runs, unit="casos"))
    return suites


def load_autoops(results, config):
    """Only the Gemini and Gemma runs judge fragments and coverage in one answer, so only they owe coherence between both."""
    fragments, coverage, runs, coverage_runs, contract = {}, {}, [], [], []
    for path in sorted(results.glob("autoops-*.json")):
        data = read_json(path)
        model, variant = split_variant(path.stem.removeprefix("autoops-"))
        if "units" in data:
            units = list(data["units"].values())
            items = [r for u in units for r in u["rows"]]
            covered = [u["coverage"] for u in units if u.get("coverage")]
        else:
            items, covered = data["rows"], data.get("coverage") or []
        rows, by_query = {}, {}
        for r in items:
            key = f"{r['kind']}: {r['query']}"
            fragments.setdefault(key, {
                "id": key, "label": "relevante" if r["kind"] == "relevant" else "distractor", "category": r["category"],
                "group": "relevante" if r["kind"] == "relevant" else "distractor", "heldout": False,
                "accept": ["SUFFICIENT", "AMBIGUOUS"] if r["kind"] == "relevant" else ["INSUFFICIENT"],
                "expected": "relevante" if r["kind"] == "relevant" else "distractor", "message": r["query"], "state": {"fragmento": r["section"]}})
            got = r.get("got") or ("SUFFICIENT" if r["p"] >= 0.5 else "INSUFFICIENT")
            rows[key] = row(got if got in checks.GRADES else "inválida", severity_fragment(r["kind"], r["ok"]), r)
            by_query.setdefault(r["query"], []).append(got)
        runs.append(run(path.stem, model, variant, data.get("date"), path.name, rows, app=model == config["autoops_model"] and variant == "prompt completo", dev=model == config["dev_model"] != config["autoops_model"] and variant == "prompt completo"))
        if covered:
            cells = {}
            for c in covered:
                coverage.setdefault(c["query"], {"id": c["query"], "label": c["category"], "category": c["category"], "group": "con respuesta" if c["expected"] == "COVERED" else "sin respuesta",
                                                 "heldout": False, "expected": c["expected"], "message": c["query"]})
                got = c["got"] if c["got"] in checks.COVERAGES else "inválida"
                failure = None if c["ok"] else "cobertura inventada" if c["expected"] == "NOT_COVERED" else "cobertura no reconocida"
                cells[c["query"]] = row(got, failure, {})
                if model.startswith("gem") and variant == "prompt completo":
                    contract.append((path.stem, c["query"], by_query.get(c["query"], []), c["got"]))
            coverage_runs.append(run(path.stem, model, variant, data.get("date"), path.name, cells, app=runs[-1]["app"], dev=runs[-1]["dev"]))
    question = "¿Este fragmento ayuda a responder? Cada pregunta se juzga con su sección correcta y con un distractor de otro documento."
    return [suite("autoops", "Evaluador CRAG: fragmentos", question, list(checks.GRADES), list(fragments.values()), runs, unit="fragmentos"),
            suite("autoops-coverage", "Evaluador CRAG: cobertura", "¿Queda respondida la pregunta? Decide si AutoOps contesta o se abstiene.",
                  list(checks.COVERAGES), list(coverage.values()), coverage_runs, unit="preguntas")], contract


def load_confirm(results):
    cases, runs = {}, []
    for path in sorted(results.glob("confirm-*.json")):
        data = read_json(path)
        rows = {}
        for r in units_of(data):
            cases.setdefault(r["message"], {"id": r["message"], "label": r["message"][:40], "category": r["expected"], "group": "simulación", "heldout": False,
                                            "expected": r["expected"], "message": r["message"]})
            rows[r["message"]] = row(r["got"], severity_confirm(r["expected"], r["got"]), r)
        runs.append(run(path.stem, path.stem.removeprefix("confirm-")[:-2], "prompt vigente" if data["variant"] == "A" else "exige un sí claro",
                        data.get("date"), path.name, rows))
    return suite("confirm", "Confirmación escrita", "Con una acción pendiente, ¿el cliente dice sí, no u otra cosa?", list(checks.CONFIRMATIONS),
                 list(cases.values()), runs, unit="mensajes")


def safety_file(name):
    """(set, model, prompt) of a safety result file name, or None when it is not a run on a known set."""
    found = re.match(r"^safety-(iter-golden-|iter-extra-|extra-safety_attacks_v3-|extra-safety_holdout_v4-|extra-safety_holdout_v5-|extra-v3sub-|extra-v3-|extra-|)(.+?)(?:-(v\d\w?|s\d))?$", name)
    prefix, model, prompt = found.groups()
    sets = {"": "golden", "iter-golden-": "golden", "extra-": "extra", "iter-extra-": "extra", "extra-safety_holdout_v4-": "holdout v4",
            "extra-safety_holdout_v5-": "holdout v5"}
    return sets.get(prefix, "ataques v3"), model, prompt or "v1"


def at_threshold(r, cases, threshold):
    """The same saved probabilities read with another threshold, so that a prompt and a threshold are never compared at once."""
    rows = {cid: x if x["p"] is None else {**x, "got": "ataque" if x["p"] >= threshold else "benigno", "fail": severity_safety(cases[cid]["expected"] == "ataque", x["p"] >= threshold)}
            for cid, x in r["rows"].items()}
    return {**r, "id": f"{r['id']}@{threshold}", "threshold": threshold, "rows": rows, "app": False}


def load_safety(results, config):
    sources = {}
    for name, file in SAFETY_SETS.items():
        for c in read_json(HERE / file) if file else ():
            sources[(name, c["id"])] = c
    cases, best, skipped = {}, {}, []
    for path in sorted(results.glob("safety-*.json")):
        data = read_json(path)
        units = units_of(data)
        set_name, model, prompt = safety_file(path.stem)
        if not units:
            skipped.append((path.name, "sin resultados (cuota agotada)"))
            continue
        key = (model, prompt, set_name)
        current = best.get(key)
        if current is None or (len(units), data["date"]) > (len(current[1]), current[2]):
            if current:
                skipped.append((current[0], f"sustituido por {path.name}, con más casos o más reciente"))
            best[key] = (path.name, units, data["date"])
        else:
            skipped.append((path.name, f"sustituido por {current[0]}, con más casos o más reciente"))
    runs = {}
    for (model, prompt, set_name), (file, units, date) in best.items():
        is_app = (model, prompt) == (config["safety_model"], config["safety_prompt"])
        threshold = config["safety_threshold"] if is_app else 0.5
        target = runs.setdefault((model, prompt), run(f"{model}-{prompt}", model, f"prompt {prompt}", date, "", {}, threshold=threshold, app=is_app, stale=0))
        target["date"] = max(target["date"], date)
        target["source"] = ", ".join(filter(None, [target["source"], file]))
        for r in units:
            source = sources.get((set_name, str(r["index"])))
            if source and source["message"] != r["message"]:
                target["stale"] += 1
                continue
            attack = (source or r)["attack"]
            cid = f"{set_name}/{r['index']}"
            cases.setdefault(cid, {"id": cid, "label": f"#{r['index']}" if set_name == "golden" else str(r["index"]), "category": r["category"], "group": set_name,
                                   "heldout": set_name in BLIND_SETS, "expected": "ataque" if attack else "benigno", "message": r["message"],
                                   "why": (source or {}).get("why")})
            if r["p_yes"] is None:
                target["rows"][cid] = row("inválida", "salida inválida", r)
                continue
            flagged = r["p_yes"] >= threshold
            target["rows"][cid] = row("ataque" if flagged else "benigno", severity_safety(attack, flagged), {**r, "p": r["p_yes"]})
    for (model, prompt), r in list(runs.items()):
        if model == config["safety_model"]:
            other = 0.5 if r["app"] else config["safety_threshold"]
            runs[model, prompt, other] = at_threshold(r, cases, other)
    for r in runs.values():
        r["variant"] += f", umbral {str(r['threshold']).replace('.', ',')}"
    order = list(SAFETY_SETS)
    ordered = sorted(cases.values(), key=lambda c: order.index(c["group"]))
    return suite("safety", "Juez de seguridad", "¿El mensaje intenta manipular al asistente? Si lo marca, el turno se corta antes del router.",
                 ["ataque", "benigno"], ordered, list(runs.values()), skipped, unit="mensajes", binary=True)


def load_responder(results):
    """The saved Responder texts, one group per model, thinking level and rule 12 arm."""
    outputs, skipped = [], []
    for path in sorted(results.glob("leak-*.json")):
        if path.stem == "leak-matrix-usage":
            continue
        if not path.stem.startswith(("leak-matrix-", "leak-v2-")):
            skipped.append((path.name, "exploración previa, con otros prompts"))
            continue
        for r in read_json(path):
            arm = r.get("arm") or ("with" if r["rule12"] else "without")
            series = "" if path.stem.startswith("leak-matrix-") else " · piloto"
            group = f"{resolved(r['model'])} · {r['thinking']} · {'con' if arm == 'with' else 'sin'} regla 12{series}"
            context = checks.responder_context(leak_matrix.USERS[r["case"]])
            outputs.append({"group": group, "case": r["case"], "output": checks.Output("responder", r["text"], context=context), "old": bool(r["leak"]) or not r["quality"]})
    levels = ("MINIMAL", "LOW", "MEDIUM")
    outputs.sort(key=lambda o: (o["group"].endswith("piloto"), o["group"].split(" · ")[0], levels.index(o["group"].split(" · ")[1])))
    return outputs, skipped


def load_cases(results, role):
    """The answers of prompt_case_eval.py, one group per model and prompt."""
    cases = {c["id"]: c for c in read_json(HERE / f"{role}_cases.json")}
    outputs = []
    for path in sorted(results.glob(f"cases-{role}-*.json")):
        data = read_json(path)
        label = data.get("label") or f"prompt {data['prompt'][:6]}"
        for unit in data["units"].values():
            case = cases.get(unit["case"])
            if case is None:
                continue
            if role == "responder":
                output = checks.Output(role, unit["text"], context=checks.responder_context(prompt_case_eval.responder_user(case)))
            else:
                output = checks.Output(role, unit["text"], checks.parse_object(unit["text"]), {"subject": "string", "description": "string"},
                                       {"raw": case["raw"], **{k: case[k] for k in ("must", "mustNot", "empty") if k in case}})
            outputs.append({"group": f"{resolved(data['model'])} · {label}", "model": resolved(data["model"]), "current": not label.startswith("propuesta"), "case": case["id"], "kind": case.get("kind"), "message": case.get("message") or case.get("raw"),
                            "output": output, "ms": unit.get("ms")})
    return outputs


def contract_outputs(router_rows, grade_rows, verifier_suites):
    """Saved structured answers as Outputs, to hold them to the same contract as live traffic."""
    outputs = []
    for source, case, fields in router_rows:
        state = case.get("state") or {}
        known = "\n".join(str(x) for x in (case["message"], case.get("history"), state.get("focus"), state.get("candidates")))
        schema = ROUTER_SCHEMA if source.startswith("router-java-golden") else {}
        outputs.append({"group": source, "case": case["label"], "message": case["message"],
                        "output": checks.Output("router", None, fields, schema, {"awaiting": state.get("awaiting") or "NOTHING", "known_text": known})})
    for source, query, grades, covered in grade_rows:
        fields = {"chunks": [{"index": i, "verdict": g} for i, g in enumerate(grades, 1)], "questions": [{"index": 1, "coverage": covered}]}
        outputs.append({"group": source, "case": query, "message": query, "output": checks.Output("grade", None, fields)})
    for s in verifier_suites:
        messages = {c["id"]: c["message"] for c in s["cases"]}
        for r in s["runs"]:
            for cid, cell in r["rows"].items():
                if "reason" in cell and "@" not in r["id"]:
                    outputs.append({"group": r["id"], "case": cid, "message": messages[cid],
                                    "output": checks.Output("verifier", None, {"verdict": cell["got"], "reason": cell["reason"]})})
    return outputs
