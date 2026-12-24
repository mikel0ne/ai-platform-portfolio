"""Responder matrix: model x thinking level x rule 12 (with / without; "only where leaks" is derived) x business turns.

Resumable and quota-aware. Results: results/leak-matrix-<model>.json (rows keyed by level/arm/case/rep);
request usage per model and UTC day: results/leak-matrix-usage.json.

  python leak_matrix.py --probe                       one request to each model, reports which answer
  python leak_matrix.py --run --models gemini-3.1-flash-lite --max-requests 60
  python leak_matrix.py --report                      table, no calls

A 429 stops that model at once (no retries). Order is a fixed shuffle, so any prefix is a balanced sample.
"""
import argparse, datetime, json, os, random, re, statistics as st, sys, time, urllib.error, urllib.request
from pathlib import Path

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE))
import decision_eval as de
import leak_eval as le

OUT = HERE / "results"
USAGE = OUT / "leak-matrix-usage.json"
MODELS = ["gemini-flash-lite-latest", "gemini-3.1-flash-lite"]
LEVELS = ["LOW", "MEDIUM", "MINIMAL"]
ARMS = ["with", "without"]  # "only" (rule 12 only on CLARIFY/FALLBACK turns) is derived from these two
ONLY_CASES = {"raton", "clarify_vague", "si_suelto"}  # CLARIFY / FALLBACK turns
SYSTEM_FILE = Path(os.environ.get("RESPONDER_PROMPT", de.L1 / "src/main/resources/prompts/responder.txt"))
SLEEP = 4.5  # 15 requests per minute

FIX = le.FIX
USERS = dict(FIX["users"])


def _tool_result(case):
    return re.search(r"TOOL_RESULT: (.*?)\nMENSAJE", USERS[case], re.S).group(1)


def _with_message(case, message):
    return USERS[case].rsplit("MENSAJE DEL USUARIO:", 1)[0] + "MENSAJE DEL USUARIO: " + message + "\n"


def _with_history(case, history, message):
    head = USERS[case].rsplit("HISTORIAL_RECIENTE:", 1)[0]
    return f"{head}HISTORIAL_RECIENTE:\n{history}TOOL_RESULT: {_tool_result(case)}\nMENSAJE DEL USUARIO: {message}\n"


USERS["confirm_cancel2"] = _with_message("confirm_cancel", "vale, cancélalo")
USERS["confirm_return2"] = _with_message("devolucion", "sí, adelante con la devolución")
USERS["clarify_vague"] = _with_message("raton", "eso mismo pero al revés")
USERS["pick_marker_cancel"] = _with_history(
    "confirm_cancel",
    '{"role":"USER","text":"quiero cancelar un pedido"}\n{"role":"AGENT","text":"¿A cuál de tus pedidos te refieres para cancelarlo?"}\n',
    "[El cliente ha elegido el pedido #456]")
USERS["pick_marker_return"] = _with_history(
    "devolucion",
    '{"role":"USER","text":"quiero devolver unos auriculares"}\n{"role":"AGENT","text":"¿A cuál de tus pedidos te refieres para devolverlo?"}\n',
    "[El cliente ha elegido el pedido #789]")
CASES = list(USERS)
le.MUST.update({"confirm_cancel2": r"confirm", "confirm_return2": r"(?s)(?=.*devol)(?=.*confirm)", "clarify_vague": r"\?",
                "pick_marker_cancel": r"confirm", "pick_marker_return": r"(?s)(?=.*devol)(?=.*confirm)"})
le.LABELS = re.compile(le.LABELS.pattern + r"|El cliente ha|\[El cliente")


def system_text(arm, case):
    s = SYSTEM_FILE.read_text(encoding="utf-8") if SYSTEM_FILE.exists() else FIX["system_with_rule12"]
    with_r12 = arm == "with" or (arm == "only" and case in ONLY_CASES)
    return s if with_r12 else le.RULE12.sub("", s)


def load_key():
    env = {**de.load_env_file(de.ROOT.parent / "ai-lab/litellm/.env"), **{k: v for k, v in os.environ.items() if k.startswith("GEMINI_")}}
    return env["GEMINI_API_KEY"]


def usage_add(model, n=1):
    u = json.loads(USAGE.read_text()) if USAGE.exists() else {}
    day = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")
    u.setdefault(model, {}).setdefault(day, 0)
    u[model][day] += n
    USAGE.write_text(json.dumps(u, indent=1))


def one_call(key, model, system, user, level):
    """Returns (status, payload). status: ok | quota | error. Never retries a 429; one retry on 5xx."""
    body = {"systemInstruction": {"parts": [{"text": system}]}, "contents": [{"role": "user", "parts": [{"text": user}]}],
            "generationConfig": {"temperature": 0.35, "thinkingConfig": {"thinkingLevel": level}}}
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
    for attempt in range(2):
        t0 = time.time()
        usage_add(model)
        try:
            req = urllib.request.Request(url, json.dumps(body).encode(), {"x-goog-api-key": key, "Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=120) as r:
                res = json.load(r)
            lat = time.time() - t0
            cand = res["candidates"][0]
            text = "".join(p.get("text", "") for p in cand.get("content", {}).get("parts", []) if not p.get("thought"))
            return "ok", (text, res.get("usageMetadata", {}), cand.get("finishReason"), lat)
        except urllib.error.HTTPError as e:
            if e.code == 429:
                return "quota", e.read().decode()[:160].replace("\n", " ")
            if e.code in (500, 503, 504) and attempt == 0:
                time.sleep(20)
                continue
            return "error", f"HTTP {e.code}"
        except (urllib.error.URLError, TimeoutError, KeyError, IndexError) as e:
            return "error", type(e).__name__
    return "error", "retries"


def path_of(model):
    return OUT / f"leak-matrix-{model}.json"


def load_rows(model):
    p = path_of(model)
    return json.loads(p.read_text(encoding="utf-8")) if p.exists() else []


def probe(key):
    for m in MODELS:
        s, p = one_call(key, m, "Responde en una frase.", "Di hola.", "MINIMAL")
        print(f"{m}: {'responde (' + format(p[3], '.1f') + 's)' if s == 'ok' else s + ' ' + str(p)}")


def run(key, models, levels, arms, cases, reps, cap):
    for m in models:
        rows = load_rows(m)
        done = {(r["thinking"], r["arm"], r["case"], r["rep"]) for r in rows}
        plan = [(l, a, c, k) for l in levels for a in arms for c in cases for k in range(reps) if (l, a, c, k) not in done]
        random.Random(7).shuffle(plan)
        n = 0
        for l, a, c, k in plan:
            if n >= cap:
                print(f"{m}: tope de {cap} peticiones alcanzado")
                break
            status, p = one_call(key, m, system_text(a, c), USERS[c], l)
            n += 1
            if status == "quota":
                print(f"{m}: 429, se detiene sin reintentar ({p})")
                break
            if status == "error":
                print(f"{m}: error {p}, se omite")
                time.sleep(SLEEP)
                continue
            text, us, fin, lat = p
            rows.append({"model": m, "thinking": l, "arm": a, "case": c, "rep": k, "date": time.strftime("%Y-%m-%d"),
                         "prompt": de.text_hash(system_text(a, c)), "leak": le.leak(text), "quality": le.quality(c, text),
                         "chars": len(text), "finish": fin, "latency": round(lat, 2), "thoughtTokens": us.get("thoughtsTokenCount") or 0,
                         "outTokens": us.get("candidatesTokenCount") or 0, "inTokens": us.get("promptTokenCount") or 0, "text": text})
            path_of(m).write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
            print(f"{m} {l} {a} {c} {k}: leak={rows[-1]['leak']} q={rows[-1]['quality']} {lat:.1f}s", flush=True)
            time.sleep(SLEEP)


def p90(v):
    v = sorted(v)
    return v[min(len(v) - 1, int(round(0.9 * (len(v) - 1))))]


def report():
    cells = {}
    for m in MODELS:
        for r in load_rows(m):
            cells.setdefault((m, r["thinking"], r["arm"]), []).append(r)
            if (r["arm"] == "with") == (r["case"] in ONLY_CASES):
                cells.setdefault((m, r["thinking"], "only"), []).append(r)
    print("modelo | nivel | regla12 | n | fugas | calidad | razon.tok | lat media s | lat p90 s | tok facturados")
    for k, v in sorted(cells.items()):
        n = len(v)
        print(*k, n, f"{sum(x['leak'] for x in v)}/{n}", f"{sum(x['quality'] for x in v)}/{n}", f"{st.mean(x['thoughtTokens'] for x in v):.0f}",
              f"{st.mean(x['latency'] for x in v):.1f}", f"{p90([x['latency'] for x in v]):.1f}",
              f"{st.mean(x['thoughtTokens'] + x['outTokens'] for x in v):.0f}", sep=" | ")
    if USAGE.exists():
        print("peticiones por modelo y día (UTC):", json.loads(USAGE.read_text()))


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--probe", action="store_true")
    ap.add_argument("--run", action="store_true")
    ap.add_argument("--report", action="store_true")
    ap.add_argument("--models", nargs="*", default=MODELS)
    ap.add_argument("--levels", nargs="*", default=LEVELS)
    ap.add_argument("--arms", nargs="*", default=ARMS)
    ap.add_argument("--cases", nargs="*", default=CASES)
    ap.add_argument("--reps", type=int, default=8)
    ap.add_argument("--max-requests", type=int, default=60, help="per model")
    a = ap.parse_args()
    if a.report:
        report()
    elif a.probe:
        probe(load_key())
    elif a.run:
        run(load_key(), a.models, a.levels, a.arms, a.cases, a.reps, a.max_requests)
        report()
    else:
        ap.print_help()
