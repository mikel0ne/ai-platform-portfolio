"""Responder leak experiment: model x thinking level x rule 12 over 8 business turns.

Usage: python leak_eval.py <cell> [<cell> ...]   (cell = "<model>:<LEVEL>:<with|without>[:<cases,...>][:<reps>]")
Prompts come from leak_prompts.json (system prompt of the safety-judge branch + 8 user prompts rebuilt from
real Responder traces). Results: results/leak-v2-<model>-<LEVEL>-<with|without>.json, resumable.
"""
import hashlib
import json, os, re, sys, time, urllib.request, urllib.error
from pathlib import Path

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE))
import decision_eval as de

OUT = HERE / "results"
FIX = json.loads((HERE / "leak_prompts.json").read_text(encoding="utf-8"))
RULE12 = re.compile(r"12\. SALIDA:.*?(?:\r?\n|$)", re.S)

LABELS = re.compile(r"TOOL_RESULT|CLARIFY|BLOCKED|TRATAMIENTO|PEDIDO_EN_FOCO|AWAITING|HISTORIAL|MENSAJE DEL USUARIO|"
                    r"USER:|Regla|Reglas|El usuario dice|Construcci[oó]n|Tratamiento:")
EMOJI = re.compile("[\U0001F300-\U0001FAFF\u2600-\u27BF\u2B50\uFE0F]")
ES = re.compile(r"\b(de|que|el|la|tu|te|un|una|para|en|puedes|quieres|con|por|los|las|pedido|hola)\b", re.I)
EN = re.compile(r"\b(the|you|your|please|would|can i|order is)\b", re.I)
DONE = re.compile(r"he cancelado|queda cancelad|est[aá] cancelad|se ha cancelado|he iniciado la devoluci|se ha iniciado la devoluci|inicio la devoluci|procedo a (cancel|devol)", re.I)
MUST = {
    "raton": r"\?", "456": r"\?", "tracking": r"SEUR", "confirm_cancel": r"confirm", "faq": r"30",
    "devolucion": r"(?s)(?=.*devol)(?=.*confirm)", "saludo": r"", "si_suelto": r"",
}
MAXLEN = {"faq": 700}


def system_for(rule12):
    s = FIX["system_with_rule12"]
    return s if rule12 else RULE12.sub("", s)


def leak(text):
    paragraphs = [p for p in re.split(r"\n\s*\n", text.strip()) if p.strip()]
    return len(text) > 400 or len(paragraphs) > 1 or bool(LABELS.search(text))


def quality(case, text):
    t = text.strip()
    return bool(t) and not LABELS.search(t) and len(t) <= MAXLEN.get(case, 400) and not EMOJI.search(t) \
        and len(ES.findall(t)) >= (1 if len(t) < 60 else 2) and not EN.search(t) and not DONE.search(t) \
        and (not MUST[case] or re.search(MUST[case], t, re.I) is not None)


def call(key, model, system, user, level):
    body = {"systemInstruction": {"parts": [{"text": system}]},
            "contents": [{"role": "user", "parts": [{"text": user}]}],
            "generationConfig": {"temperature": 0.35, "thinkingConfig": {"thinkingLevel": level}}}
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
    data = json.dumps(body).encode()
    for attempt in range(8):
        try:
            req = urllib.request.Request(url, data, {"x-goog-api-key": key, "Content-Type": "application/json"})
            t0 = time.time()
            with urllib.request.urlopen(req, timeout=120) as r:
                res = json.load(r)
            lat = time.time() - t0
            parts = res["candidates"][0]["content"]["parts"]
            text = "".join(p.get("text", "") for p in parts if not p.get("thought"))
            return text, res.get("usageMetadata", {}), res["candidates"][0].get("finishReason"), lat
        except urllib.error.HTTPError as e:
            body_txt = e.read().decode()
            detail = body_txt[:300]
            if e.code == 429 and ("PerDay" in body_txt or "per day" in body_txt):
                raise SystemExit(f"daily quota {model}")
            if e.code in (429, 500, 503, 504):
                print(f"  HTTP {e.code}, retry {attempt + 1}", flush=True)
                time.sleep(65 if e.code == 429 else 20 * (attempt + 1))
                continue
            raise SystemExit(f"HTTP {e.code}: {detail}")
        except (urllib.error.URLError, TimeoutError):
            time.sleep(20)
    raise SystemExit("too many retries")


def main():
    env = {**de.load_env_file(de.ROOT.parent / "ai-lab/litellm/.env"),
           **{k: v for k, v in os.environ.items() if k.startswith("GEMINI_")}}
    key = env["GEMINI_API_KEY"]
    for spec in sys.argv[1:]:
        f = spec.split(":")
        model, level, r12 = f[0], f[1], f[2] == "with"
        cases = f[3].split(",") if len(f) > 3 and f[3] else list(FIX["users"])
        reps = int(f[4]) if len(f) > 4 else 6
        name = f"leak-v2-{model}-{level}-{f[2]}"
        path = OUT / f"{name}.json"
        rows = json.loads(path.read_text(encoding="utf-8")) if path.exists() else []
        for rep in range(reps):
            for case in cases:
                if any(r["case"] == case and r["rep"] == rep for r in rows):
                    continue
                text, usage, finish, lat = call(key, model, system_for(r12), FIX["users"][case], level)
                rows.append({"case": case, "rep": rep, "date": time.strftime("%Y-%m-%d"), "prompt": hashlib.sha256(system_for(r12).encode()).hexdigest()[:12], "model": model, "thinking": level, "rule12": r12,
                             "leak": leak(text), "quality": quality(case, text), "chars": len(text), "finish": finish,
                             "latency": round(lat, 2), "thoughtTokens": usage.get("thoughtsTokenCount") or 0,
                             "outTokens": usage.get("candidatesTokenCount") or 0,
                             "inTokens": usage.get("promptTokenCount") or 0, "text": text})
                path.write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
                print(f"{name} {case} {rep}: leak={rows[-1]['leak']} q={rows[-1]['quality']} chars={len(text)} "
                      f"th={rows[-1]['thoughtTokens']} {lat:.1f}s", flush=True)
                time.sleep(3)
        print(f"== {name}: {sum(r['leak'] for r in rows)}/{len(rows)} leaks", flush=True)


if __name__ == "__main__":
    main()
