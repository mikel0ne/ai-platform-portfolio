#!/bin/sh
# Clean PATH avoids the Windows credential helper from /mnt/c, which breaks builds.
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
mkdir -p /tmp/dc; echo '{}' > /tmp/dc/config.json; export DOCKER_CONFIG=/tmp/dc
set -e
cd "$(dirname "$0")"
IMAGE="registry.local/weaviate-reranker-cpu:${TAG:-1.0.0}"
docker build -t "$IMAGE" .
docker image ls "$IMAGE" --format 'Built {{.Repository}}:{{.Tag}} size {{.Size}}'
if [ "${PUSH:-0}" = 1 ]; then docker push "$IMAGE"; fi
