"""Serves a Cloudflare reranker with the API of the local one, so the retrieval comparison can try another model.

  python scripts/eval/rerank_proxy.py --env-file ../ai-lab/.env      # then RAG_ALT_RERANKER=bge-reranker-base=http://127.0.0.1:8090
"""
import argparse
import json
import os
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

import decision_eval as de


def scores(url, token, query, documents):
    body = json.dumps({"query": query, "contexts": [{"text": d} for d in documents]}).encode()
    request = urllib.request.Request(url, body, {"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        by_id = {r["id"]: r["score"] for r in json.load(response)["result"]["response"]}
    return [{"document": d, "score": by_id[i]} for i, d in enumerate(documents)]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", default="@cf/baai/bge-reranker-base")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--env-file", default=os.environ.get("AI_LAB_ENV", str(de.ROOT.parent / "ai-lab/.env")))
    args = parser.parse_args()
    env = {**de.load_env_file(args.env_file), **os.environ}
    url = f"https://api.cloudflare.com/client/v4/accounts/{env['CLOUDFLARE_ACCOUNT_ID']}/ai/run/{args.model}"

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            asked = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            try:
                status, answer = 200, {"scores": scores(url, env["CLOUDFLARE_API_TOKEN"], asked["query"], asked["documents"])}
            except OSError as error:
                status, answer = 502, {"error": str(error)}
            payload = json.dumps(answer).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_):
            pass

    HTTPServer(("127.0.0.1", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
