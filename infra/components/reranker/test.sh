#!/bin/sh
# Clean PATH avoids the Windows credential helper from /mnt/c, which breaks docker.
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
mkdir -p /tmp/dc; echo '{}' > /tmp/dc/config.json; export DOCKER_CONFIG=/tmp/dc
cd "$(dirname "$0")"
DEPLOYED="$(sed -n 's/^ *image: *//p' reranker.yaml | tr -d '\r')"
IMAGE="${IMAGE:-${DEPLOYED%:*}:${TAG:-${DEPLOYED##*:}}}"
NAME="rr-test-$$"
trap 'docker rm -f "$NAME" >/dev/null 2>&1' EXIT
docker run -d --name "$NAME" "$IMAGE" >/dev/null || exit 1
docker cp cases.json "$NAME":/tmp/cases.json >/dev/null || exit 1

ready=0
for i in $(seq 1 60); do
  if docker exec "$NAME" python -c "import urllib.request; urllib.request.urlopen('http://localhost:8080/ready')" >/dev/null 2>&1; then
    ready=1; break
  fi
  sleep 2
done
if [ "$ready" != 1 ]; then
  echo "FAIL $IMAGE did not become ready"; docker logs "$NAME" 2>&1 | tail -20
  exit 1
fi
echo "Ready: $IMAGE"

docker exec -i "$NAME" python - <<'EOF'
import json, sys, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor


def rerank(query, documents):
    body = json.dumps({"query": query, "documents": documents}).encode()
    request = urllib.request.Request("http://localhost:8080/rerank", data=body, headers={"Content-Type": "application/json"})
    try:
        return 200, json.load(urllib.request.urlopen(request))["scores"]
    except urllib.error.HTTPError as error:
        return error.code, []


spec = json.load(open("/tmp/cases.json", encoding="utf-8"))
failed = 0
for case in spec["cases"]:
    _, scores = rerank(case["query"], [d["text"] for d in case["documents"]])
    for document, score in zip(case["documents"], scores, strict=True):
        ok = abs(score - document["expected"]) <= spec["tolerance"]
        failed += not ok
        print(f"{'OK  ' if ok else 'FAIL'} expected={document['expected']:8.3f} got={score:8.3f}  {document['text']}")

with ThreadPoolExecutor(8) as pool:
    codes = sorted(code for code, _ in pool.map(lambda n: rerank(f"question {n}", ["word " * 400] * 5 + [str(n)]), range(8)))
ok = set(codes) == {200, 503}
failed += not ok
print(f"{'OK  ' if ok else 'FAIL'} eight requests at once: {codes.count(200)} answered in turn, {codes.count(503)} refused")
sys.exit(1 if failed else 0)
EOF
