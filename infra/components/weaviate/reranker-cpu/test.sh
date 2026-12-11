#!/bin/sh
# Clean PATH avoids the Windows credential helper from /mnt/c, which breaks docker.
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
mkdir -p /tmp/dc; echo '{}' > /tmp/dc/config.json; export DOCKER_CONFIG=/tmp/dc
cd "$(dirname "$0")"
IMAGE="${IMAGE:-registry.local/weaviate-reranker-cpu:${TAG:-1.0.0}}"
NAME="rr-test-$$"
trap 'docker rm -f "$NAME" >/dev/null 2>&1' EXIT
docker run -d --name "$NAME" -e ENABLE_CUDA=0 "$IMAGE" >/dev/null || exit 1
docker cp cases.json "$NAME":/tmp/cases.json >/dev/null || exit 1

ready=0
for i in $(seq 1 60); do
  if docker exec "$NAME" python -c "import urllib.request; urllib.request.urlopen('http://localhost:8080/.well-known/ready')" >/dev/null 2>&1; then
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
import json, sys, urllib.request

spec = json.load(open("/tmp/cases.json"))
failed = 0
for case in spec["cases"]:
    body = json.dumps({"query": case["query"], "documents": [case["document"]]}).encode()
    request = urllib.request.Request("http://localhost:8080/rerank", data=body, headers={"Content-Type": "application/json"})
    score = json.load(urllib.request.urlopen(request))["scores"][0]["score"]
    ok = abs(score - case["expected"]) <= spec["tolerance"]
    failed += not ok
    print(f"{'OK  ' if ok else 'FAIL'} expected={case['expected']:8.3f} got={score:8.3f}  {case['document']}")
sys.exit(1 if failed else 0)
EOF
