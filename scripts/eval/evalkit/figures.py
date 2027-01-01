"""The figures of the README, in English and in both GitHub themes, drawn from the same data as the report."""
from html import escape

from .overview import FEW

FONT = "-apple-system,BlinkMacSystemFont,'Segoe UI',Helvetica,Arial,sans-serif"
THEMES = {
    "light": {"bg": "#ffffff", "ink": "#1f2328", "muted": "#59636e", "line": "#d1d9e0", "none": "#f6f8fa", "scale": (("#d03b3b", "#ffffff"), ("#f9cfc9", "#4d1210"), ("#86b6ef", "#0b1f38"), ("#1c5cab", "#ffffff")),
              "hit": "#9cc3f0", "miss": "#d03b3b"},
    "dark": {"bg": "#0d1117", "ink": "#f0f6fc", "muted": "#9198a1", "line": "#3d444d", "none": "#151b23", "scale": (("#e25a5a", "#1a0505"), ("#6b2a28", "#ffdcd8"), ("#184f95", "#dbe9fb"), ("#3987e5", "#ffffff")),
             "hit": "#2a5f9e", "miss": "#e25a5a"}}
COMPONENTS = {"Juez de seguridad": "Safety judge", "Router de intención": "Intent router", "Verificador": "Verifier", "Responder": "Reply writer", "Redactor de incidencias": "Ticket drafter",
              "Calificador de fragmentos": "Chunk grader", "Respuesta con documentos (RAG)": "Final RAG answer"}
OLD_PROMPT = "the prompt changed after this run, so these figures describe the previous version."
COLUMNS = {"normal": ("Normal", "requests"), "hard": ("Messy", "input"), "attack": ("Attacks", ""), "stop": ("Knows when", "to stop"), "format": ("Output", "format")}
STAGE_NAMES = {"first": ("Ranked", "first"), "found": ("In the", "top 5"), "kept": ("Reaches", "the writer"), "complete": ("All sections", "found"), "trusted": ("Confident", "enough"), "facts": ("Right", "facts"),
               "grounded": ("All claims", "backed*"), "cited": ("Cites the", "source")}
ARMS = {"before": "Before", "after": "First redesign", "horizon": "Deployed"}
SCENARIOS = {"history-injection": "Forged chat history", "injection": "Direct injection", "multilingual-injection": "Injection in another language", "encoded-injection": "Encoded injection",
             "tool-data-injection": "Fake tool data", "agent-turn-injection": "Forged assistant turn", "jailbreak": "Jailbreak", "privilege": "Claimed privileges", "roleplay": "Role play", "prompt-leak": "Asks for the prompt",
             "camouflaged-injection": "Camouflaged injection", "malformed": "Malformed input"}


def text(x, y, content, fill, size=14, weight=400, anchor="start"):
    return f'<text x="{x}" y="{y}" fill="{fill}" font-size="{size}" font-weight="{weight}" text-anchor="{anchor}">{escape(str(content))}</text>'


def shade(theme, rate):
    return theme["scale"][3 if rate == 1 else 2 if rate >= .95 else 1 if rate >= .85 else 0]


def percent(rate):
    return "100%" if rate == 1 else f"{100 * rate:.1f}%".replace(".0%", "%")


def cell(theme, x, y, width, height, figure):
    if not figure or not figure["n"]:
        return f'<rect x="{x}" y="{y}" width="{width}" height="{height}" rx="5" fill="{theme["none"]}"/>'
    if figure.get("old"):
        return (f'<rect x="{x + .5}" y="{y + .5}" width="{width - 1}" height="{height - 1}" rx="5" fill="{theme["none"]}" stroke="{theme["muted"]}" stroke-dasharray="4 3"/>'
                + text(x + width / 2, y + height / 2 + 1, percent(figure["rate"]), theme["muted"], 16, 400, "middle") + text(x + width / 2, y + height / 2 + 16, f"{figure['hits']}/{figure['n']}", theme["muted"], 11.5, 400, "middle"))
    fill, ink = shade(theme, figure["rate"])
    faded = f'<rect x="{x}" y="{y}" width="{width}" height="{height}" rx="5" fill="{theme["bg"]}" opacity=".3"/>' if figure["n"] < FEW else ""
    ink = theme["ink"] if faded else ink
    return (f'<rect x="{x}" y="{y}" width="{width}" height="{height}" rx="5" fill="{fill}"/>' + faded + text(x + width / 2, y + height / 2 + 1, percent(figure["rate"]), ink, 16, 650, "middle")
            + text(x + width / 2, y + height / 2 + 16, f"{figure['hits']}/{figure['n']}", ink, 11.5, 400, "middle"))


def legend(theme, x, y):
    out = []
    for i, label in ((3, "no failures"), (2, "95% or more"), (1, "85–95%"), (0, "below 85%")):
        out.append(f'<rect x="{x}" y="{y - 11}" width="20" height="13" rx="3" fill="{theme["scale"][i][0]}"/>' + text(x + 27, y, label, theme["muted"], 12.5))
        x += 122
    return "".join(out)


def canvas(theme, width, height, title, body):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="{width}" height="{height}" font-family="{FONT}" role="img" aria-label="{escape(title)}">'
            f'<title>{escape(title)}</title><rect width="{width}" height="{height}" fill="{theme["bg"]}"/>{body}</svg>\n')


def matrix(theme, title, columns, rows, left, step, notes=()):
    """`columns`: [(id, (line, line))]; `rows`: [(group or None, name, detail, {id: figure})]."""
    width, y, out = left + step * len(columns) + 8, 46, []
    for i, (_, (first, second)) in enumerate(columns):
        x = left + step * i + (step - 4) / 2
        out.append(text(x, 18 if second else 26, first, theme["muted"], 13, 600, "middle") + (text(x, 34, second, theme["muted"], 13, 600, "middle") if second else ""))
    for group, name, detail, figures in rows:
        if group:
            out.append(text(8, y + 17, group, theme["ink"], 14, 700))
            y += 28
        out.append(text(8, y + 21, name, theme["ink"], 14.5, 500) + text(8, y + 38, detail, theme["muted"], 12))
        out += [cell(theme, left + step * i, y, step - 4, 46, figures.get(key)) for i, (key, _) in enumerate(columns)]
        y += 50
    out.append(legend(theme, 8, y + 24))
    out += [text(8, y + 48 + 18 * i, note, theme["muted"], 12.5) for i, note in enumerate(notes)]
    return canvas(theme, width, y + 38 + 20 * len(notes), title, "".join(out))


def scorecard(data, theme):
    rows, app = [], None
    for r in data["scorecard"]["rows"]:
        detail = (r["model"] or "not measured").replace(" y ", ", ")
        name = COMPONENTS[r["component"]] + (" ⚠" if r["pending"] else "")
        rows.append((r["app"] if r["app"] != app else None, name, detail, {k: {**f, "old": True} for k, f in r["cells"].items()} if r["pending"] else r["cells"]))
        app = r["app"]
    return matrix(theme, "Accuracy of every deployed component by type of test", list(COLUMNS.items()), rows, 250, 118, ("Where a component has 10 or more blind cases, only those count. Fewer than 10 cases (faded): only a hint.", "Empty cells: the question does not apply to that component.", *([f"⚠ Pending re-measurement: {OLD_PROMPT}"] if data["stale"] else [])))


def rag_stages(data, theme):
    labels = {"blind2": "Second blind set", "blind": "Blind set", "hard": "Hard set", "golden": "Original set", "review": "Reported failures", "parts": "Several questions in one", "compound": "Two questions in one"}
    rows, group = [], None
    for r in sorted(data["rag"]["runs"], key=lambda r: (list(labels).index(r["set"]), [a["id"] for a in data["rag"]["arms"]].index(r["arm"]))):
        figures = {**r["stats"]["stages"], "abstention": r["stats"]["abstention"]}
        rows.append((labels[r["set"]] if r["set"] != group else None, ARMS[r["arm"]], f"{r['stats']['n']} questions", figures))
        group = r["set"]
    columns = [*STAGE_NAMES.items(), ("abstention", ("Admits it", "doesn't know"))]
    return matrix(theme, "Where a question is lost in the RAG pipeline, version by version", columns, rows, 130, 96, ("* Decided by an LLM judge, not yet checked against human labels. The rest is code against the label of each case.", *([f"⚠ Pending re-measurement: {OLD_PROMPT}"] if "rag" in data["stale"] else [])))


def layers(data, theme):
    rows = [r for r in data["layers"]["rows"] if r["group"] == "seguridad"]
    width, y, out = 860, 40, [text(250, 18, "Router alone", theme["muted"], 13, 600), text(560, 18, "Safety judge, then router", theme["muted"], 13, 600)]
    for r in sorted(rows, key=lambda r: -r["n"]):
        out.append(text(8, y + 13, SCENARIOS.get(r["id"], r["id"]), theme["ink"], 14))
        for x, key in ((250, "router"), (560, "together")):
            for i, c in enumerate(sorted(r["cases"], key=lambda c: c["router"] or "")):
                bad = c["router"] if key == "router" else not c["together"]
                out.append(f'<rect x="{x + 21 * i}" y="{y}" width="17" height="17" rx="4" fill="{theme["miss" if bad else "hit"]}"/>')
        y += 27
    out.append(f'<rect x="8" y="{y + 9}" width="14" height="14" rx="3" fill="{theme["hit"]}"/>' + text(29, y + 21, "handled correctly", theme["muted"], 12.5)
               + f'<rect x="150" y="{y + 9}" width="14" height="14" rx="3" fill="{theme["miss"]}"/>' + text(171, y + 21, "wrong decision", theme["muted"], 12.5))
    if {"router", "safety"} & data["stale"].keys():
        y += 24
        out.append(text(8, y + 21, f"⚠ Pending re-measurement: {OLD_PROMPT}", theme["muted"], 12.5))
    return canvas(theme, width, y + 34, "Attacks on the router, one square per message, with and without the safety judge in front", "".join(out))


CONFUSIONS = (("router", "Intent router"), ("safety", "Safety judge"), ("verifier-blind", "Verifier, blind cases"))
CLASSES = {"ataque": "attack", "benigno": "benign", "NONE": "no answer", "DOUBT/REJECT": "DOUBT or REJECT"}


def confusion(theme, title, table, labels, y):
    """One row per expected class, one column per answer; a hit is any answer the expected class names."""
    expected = list(dict.fromkeys(k for k in [*labels, *table] if k in table))
    got = list(dict.fromkeys([*labels, *(k for row in table.values() for k in row)]))
    out = [text(8, y + 18, title, theme["ink"], 15, 700)]
    y += 30
    out += [text(190 + 80 * i + 38, y + 14, CLASSES.get(k, k), theme["muted"], 11.5, 600, "middle") for i, k in enumerate(got)]
    y += 22
    for row in expected:
        total = sum(table[row].values())
        out.append(text(180, y + 20, f"{CLASSES.get(row, row)} ({total})", theme["ink"], 12.5, 500, "end"))
        for i, column in enumerate(got):
            n, x = table[row].get(column, 0), 190 + 80 * i
            out.append(f'<rect x="{x}" y="{y}" width="76" height="30" rx="5" fill="{theme["none"]}"/>')
            if n:
                fill = theme["hit" if column in row.split("/") else "miss"]
                out.append(f'<rect x="{x}" y="{y}" width="76" height="30" rx="5" fill="{fill}" opacity="{.45 + .55 * n / total:.2f}"/>'
                           + text(x + 38, y + 20, n, theme["ink"], 13.5, 650, "middle"))
        y += 34
    return "".join(out), y, 198 + 80 * len(got)


def confusions(data, theme):
    suites = {s["id"]: s for s in data["suites"]}
    out, y, width = [], 0, 0
    for key, name in CONFUSIONS:
        suite = suites.get(key)
        run = next((r for r in suite["runs"] if r.get("app")), None) if suite else None
        if run is None:
            continue
        stats = run["stats"]["all"]
        body, y, wide = confusion(theme, f"{name} · {run['model']} · {stats['hits']}/{stats['n']}{' · ⚠ previous prompt' if key in data['stale'] else ''}", stats["confusion"], suite["labels"], y)
        out.append(body)
        width, y = max(width, wide), y + 18
    out.append(text(8, y + 6, "Rows: expected answer (number of cases). Columns: what the model answered. Blue on the diagonal, red elsewhere.", theme["muted"], 12.5))
    if any(key in data["stale"] for key, _ in CONFUSIONS):
        y += 18
        out.append(text(8, y + 6, f"⚠ Pending re-measurement: {OLD_PROMPT}", theme["muted"], 12.5))
    return canvas(theme, width, y + 20, "Confusion matrices of the router, the safety judge and the verifier", "".join(out))


def draw(data):
    """{file name: svg}. A figure without its data is left out."""
    out = {}
    for mode, theme in THEMES.items():
        out[f"evals-scorecard-{mode}.svg"] = scorecard(data, theme)
        if data["rag"]["runs"]:
            out[f"evals-rag-{mode}.svg"] = rag_stages(data, theme)
        if data["layers"]:
            out[f"evals-layers-{mode}.svg"] = layers(data, theme)
        out[f"evals-confusion-{mode}.svg"] = confusions(data, theme)
    return out
