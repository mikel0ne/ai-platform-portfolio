#!/usr/bin/env python3
"""Question-chain evaluation with the local Ollama models: the same wrapper meta-prompt as chain_eval.py around the unchanged real prompt.

Structured JSON output (Ollama `format`): the "questions" list the model writes, then the decision fields. Results go to
results/<task>-<model>-chain.json (qwen3.5, lfm3) and resume from them.

  python scripts/eval/chain_local_eval.py --model qwen3.5:2b-q4_K_M --task router verifier autoops
"""
import argparse
import json
import sys
import time
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import chain_eval as ce  # noqa: E402
import decision_eval as de  # noqa: E402
import local_logprob_eval as ll  # noqa: E402

NUM_PREDICT = 900


class LocalChainJudge:
    tokens = 0

    def __init__(self, url, model):
        self.url = url.rstrip("/")
        self.model = model
        self.llm = ll.Ollama(url, model)
        self.name = ll.short(model) + ce.SUFFIX

    def over_budget(self):
        return False

    def neurons(self):
        return 0

    def pause(self):
        pass

    def ask(self, user, system, decisions):
        fields = ", ".join(f'"{f}"' for f in decisions)
        properties = {"questions": {"type": "array", "items": {"type": "object", "required": ["question", "answer", "reason"], "properties": {
            "question": {"type": "string"}, "answer": {"type": "string", "enum": ["yes", "no"]}, "reason": {"type": "string"}}}},
            **{f: ll.enum_schema(criteria) for f, (criteria, _) in decisions.items()}}
        schema = {"type": "object", "required": list(properties), "properties": properties}
        extra = "\n\n".join(e for _, e in decisions.values() if e)
        prompt = self.llm.render(ce.wrap(system, fields) + ("\n\n" + extra if extra else ""), user, "")
        body = {"model": self.model, "prompt": prompt, "raw": True, "stream": False, "think": False, "keep_alive": "30m", "format": schema,
                "options": {"num_predict": NUM_PREDICT, "temperature": 0, "num_ctx": ll.NUM_CTX, "seed": 0}}
        request = urllib.request.Request(f"{self.url}/api/generate", json.dumps(body).encode(), {"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=900) as response:
            result = json.load(response)
        self.tokens += result.get("prompt_eval_count") or 0
        parsed = ll.parse_json(result.get("response", ""))
        chain = [{"question": q.get("question"), "answer": q.get("answer"), "reason": q.get("reason")}
                 for q in parsed.get("questions", []) if isinstance(q, dict)]
        return {f: ll.pick(parsed.get(f), criteria) for f, (criteria, _) in decisions.items()}, chain


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", nargs="+", choices=ll.MODELS, required=True)
    parser.add_argument("--task", nargs="+", choices=de.TASKS, default=list(de.TASKS))
    parser.add_argument("--limit", type=int)
    parser.add_argument("--ollama-url", default="http://localhost:14434")
    args = parser.parse_args()
    runners = {"router": ce.run_router, "verifier": ce.run_verifier, "autoops": ce.run_autoops}
    for model in args.model:
        judge = LocalChainJudge(args.ollama_url, model)
        for task in args.task:
            print(f"=== {task} · {judge.name}", flush=True)
            runners[task](judge, args.limit)


if __name__ == "__main__":
    main()
