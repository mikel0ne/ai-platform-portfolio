#!/usr/bin/env python3
"""Runs the production prompt of one L1 role over its own cases and saves every answer, without the Java backend.

The prompt text is part of the result name (its hash), so a changed prompt starts a new file and never mixes with an old
measurement. Resumable: only the missing answers are asked for. The checks run later, in eval_report.py.

  python scripts/eval/prompt_case_eval.py responder --model gemini-flash-lite-latest --reps 3
  python scripts/eval/prompt_case_eval.py ticket --model gemini-3.1-flash-lite --reps 2
  python scripts/eval/prompt_case_eval.py responder --prompt some/copy.txt      # measure a candidate before proposing it
"""
import argparse
import datetime
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import decision_eval as de  # noqa: E402

PROMPTS = de.L1 / "src/main/resources/prompts"
# Temperature and thinking level of application.yml for each role.
ROLES = {"responder": {"prompt": "responder.txt", "temperature": 0.35, "thinking": "MEDIUM"},
         "ticket": {"prompt": "ticket_writer.txt", "temperature": 0.2, "thinking": None}}
TICKET_FORMAT = ('\nYou must answer strictly in the following JSON format: {\n"subject": (type: string),\n"description": (type: string),\n"problemDescribed": (type: boolean)\n}')
PAUSE = 4.5


def responder_user(case):
    """The user turn of ResponderTemplate.java, with the history as ConversationHistory renders it."""
    history = "\n".join(json.dumps(turn, ensure_ascii=False, separators=(",", ":")) for turn in case["history"]) or "(sin historial previo)"
    return (f"TRATAMIENTO: {case['treatment']}\nINTENT: {case['intent']}\nAWAITING: {case['awaiting']}\nCARDS_SHOWN: {str(case['cards']).lower()}\n"
            f"TENTATIVO: false\nPEDIDO_EN_FOCO: {case['focus']}\nHISTORIAL_RECIENTE:\n{history}\nTOOL_RESULT: {case['toolResult']}\n"
            f"MENSAJE DEL USUARIO: {case['message']}\n")


def ticket_user(case):
    return f"<texto_cliente>\n{case['raw']}\n</texto_cliente>\n{TICKET_FORMAT}"


USERS = {"responder": responder_user, "ticket": ticket_user}


def result_path(role, model, prompt_hash):
    return de.RESULTS / f"cases-{role}-{model}-{prompt_hash}.json"


def request_body(role, system, user):
    spec = ROLES[role]
    config = {"temperature": spec["temperature"]}
    if spec["thinking"]:
        config["thinkingConfig"] = {"thinkingLevel": spec["thinking"]}
    if role == "ticket":
        config["responseMimeType"] = "application/json"
    return {"systemInstruction": {"parts": [{"text": system}]}, "contents": [{"role": "user", "parts": [{"text": user}]}], "generationConfig": config}


class QuotaExhausted(Exception):
    pass


def ask(key, model, body, attempts=5):
    request = urllib.request.Request(f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
                                     json.dumps(body).encode(), {"x-goog-api-key": key, "Content-Type": "application/json"})
    for attempt in range(1, attempts + 1):
        start = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                data = json.load(response)
            candidate = data["candidates"][0]
            usage = data.get("usageMetadata", {})
            return {"text": "".join(p.get("text", "") for p in candidate.get("content", {}).get("parts", []) if not p.get("thought")),
                    "finish": candidate.get("finishReason"), "ms": round((time.perf_counter() - start) * 1000),
                    "tokens": [usage.get("promptTokenCount") or 0, usage.get("thoughtsTokenCount") or 0, usage.get("candidatesTokenCount") or 0]}
        except urllib.error.HTTPError as error:
            detail = error.read().decode(errors="replace")
            if error.code == 429 and "PerDay" in detail:
                raise QuotaExhausted(model) from None
            if error.code not in (429, 500, 503, 504) or attempt == attempts:
                raise
        except (urllib.error.URLError, TimeoutError):
            if attempt == attempts:
                raise
        time.sleep(20 * attempt)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("role", choices=ROLES)
    parser.add_argument("--model", default="gemini-3.1-flash-lite")
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--only", nargs="+", metavar="CASE", help="measure only these cases")
    parser.add_argument("--prompt", type=Path, help="prompt file to measure (default: the one of the backend)")
    parser.add_argument("--label", help="what this prompt is, shown in the report")
    parser.add_argument("--gemini-env-file", default=os.environ.get("GEMINI_ENV", str(de.ROOT.parent / "ai-lab/litellm/.env")))
    args = parser.parse_args()
    key = {**de.load_env_file(args.gemini_env_file), **os.environ}.get("GEMINI_API_KEY")
    if not key:
        parser.error("GEMINI_API_KEY is missing (environment or --gemini-env-file)")
    system = (args.prompt or PROMPTS / ROLES[args.role]["prompt"]).read_text(encoding="utf-8")
    prompt_hash = de.text_hash(system)
    path = result_path(args.role, args.model, prompt_hash)
    saved = json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {"units": {}}
    units = saved["units"]
    label = args.label or saved.get("label")
    for rep in range(args.reps):
        for case in json.loads((HERE / f"{args.role}_cases.json").read_text(encoding="utf-8")):
            unit = f"{case['id']}/{rep}"
            if unit in units or args.only and case["id"] not in args.only:
                continue
            try:
                answer = ask(key, args.model, request_body(args.role, system, USERS[args.role](case)))
            except QuotaExhausted:
                sys.exit(f"cuota diaria de {args.model} agotada: repite el mismo comando mañana ({len(units)} respuestas guardadas)")
            units[unit] = {"case": case["id"], "rep": rep, **answer}
            payload = {"date": datetime.date.today().isoformat(), "role": args.role, "model": args.model, "prompt": prompt_hash,
                       **({"label": label} if label else {}), **ROLES[args.role], "units": units}
            path.write_text(json.dumps(payload, ensure_ascii=False, indent=1), encoding="utf-8")
            print(f"{unit}: {' '.join(answer['text'].split())[:150]}", flush=True)
            time.sleep(PAUSE)
    print(f"{path.name}: {len(units)} respuestas")


if __name__ == "__main__":
    main()
