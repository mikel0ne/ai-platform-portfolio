#!/usr/bin/env bash
# =============================================================================
# 02-setup-registry.sh
# Deploys a local registry in k3s, reachable at localhost:30500.
# Image data lives in the PVC `registry-data` (k3s local-path, under
# /var/lib/rancher/k3s/storage on the Rancher Desktop data disk).
# Requires Rancher Desktop with k3s running.
# =============================================================================

set -euo pipefail

REGISTRY_NAMESPACE="registry"
REGISTRY_PORT="30500"
REGISTRY_STORAGE="10Gi"

step()  { echo -e "\n==> $*"; }
ok()    { echo "    [ok] $*"; }
warn()  { echo "    [!]  $*"; }
fail()  { echo "    [x]  $*"; exit 1; }

# -----------------------------------------------------------------------------
# 1. Requirements
# -----------------------------------------------------------------------------
step "Checking requirements..."

command -v kubectl &>/dev/null || fail "kubectl not found on PATH."
ok "kubectl available"

kubectl cluster-info &>/dev/null || fail "k3s is not responding. Open Rancher Desktop and wait for the cluster to turn green."
ok "k3s up"

# -----------------------------------------------------------------------------
# 2. Namespace
# -----------------------------------------------------------------------------
step "Creating namespace '$REGISTRY_NAMESPACE'..."

if kubectl get namespace "$REGISTRY_NAMESPACE" &>/dev/null; then
  warn "Namespace '$REGISTRY_NAMESPACE' already exists, skipping."
else
  kubectl create namespace "$REGISTRY_NAMESPACE"
  ok "Namespace created"
fi

# -----------------------------------------------------------------------------
# 3. Manifest
# -----------------------------------------------------------------------------
step "Deploying the registry to k3s..."

kubectl apply -f - <<EOF
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: registry-data
  namespace: ${REGISTRY_NAMESPACE}
spec:
  accessModes: [ReadWriteOnce]
  storageClassName: local-path
  resources:
    requests:
      storage: ${REGISTRY_STORAGE}
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: registry
  namespace: ${REGISTRY_NAMESPACE}
spec:
  replicas: 1
  # RWO volume: the old pod must release it before the new one mounts it.
  strategy:
    type: Recreate
    rollingUpdate: null
  selector:
    matchLabels:
      app: registry
  template:
    metadata:
      labels:
        app: registry
    spec:
      containers:
        - name: registry
          image: registry:2
          ports:
            - containerPort: 5000
          env:
            - name: REGISTRY_STORAGE_DELETE_ENABLED
              value: "true"
          volumeMounts:
            - name: data
              mountPath: /var/lib/registry
      volumes:
        - name: data
          persistentVolumeClaim:
            claimName: registry-data
---
apiVersion: v1
kind: Service
metadata:
  name: registry
  namespace: ${REGISTRY_NAMESPACE}
spec:
  selector:
    app: registry
  type: NodePort
  ports:
    - protocol: TCP
      port: 5000
      targetPort: 5000
      nodePort: ${REGISTRY_PORT}
EOF

ok "Manifest applied"

# -----------------------------------------------------------------------------
# 4. Wait and verify
# -----------------------------------------------------------------------------
step "Waiting for the registry to be ready..."

kubectl rollout status deployment/registry -n "$REGISTRY_NAMESPACE" --timeout=120s
ok "Registry ready"

sleep 2

if curl -sf "http://localhost:${REGISTRY_PORT}/v2/" &>/dev/null; then
  ok "Registry answers at http://localhost:${REGISTRY_PORT}/v2/"
else
  warn "The registry does not answer over HTTP yet. Retry in a few seconds: curl http://localhost:${REGISTRY_PORT}/v2/"
fi

# -----------------------------------------------------------------------------
# 5. Summary
# -----------------------------------------------------------------------------
cat <<EOF

  Local registry deployed.

  Plain HTTP on the NodePort; Docker treats 127.0.0.0/8 as insecure by default,
  so no daemon.json change is needed for this address:
    docker tag  my-image:tag  localhost:${REGISTRY_PORT}/my-image:tag
    docker push localhost:${REGISTRY_PORT}/my-image:tag

  Next: 05-setup-registry-ingress.sh for the registry.local name that the
  values files and infra/projects/*.env use.

EOF
