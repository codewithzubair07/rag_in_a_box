#!/usr/bin/env bash
# Installs the server image of this checkout on a throwaway Kubernetes cluster (k3s in a container) with a fake
# model provider: first with the Helm chart and its bundled PostgreSQL, then with the manifests in
# deploy/kubernetes. Each time it signs in, and does the steps of the quickstart. Needs Docker, kubectl,
# helm, curl and jq.
#
# It uses its own cluster and its own kubeconfig, so it does not touch yours, and it removes what it created.
#
# Usage: scripts/kubernetes-check.sh [image]   (builds the image unless you name a local one)
set -euo pipefail
cd "$(dirname "$0")/.."

k3s=rancher/k3s:v1.37.4-k3s1
cluster="ragbox-kubernetes-$$"
built="ragbox-kubernetes-check:$$"
image=${1:-$built}
password="kubernetes-check-$$"
tmp=$(mktemp -d)
forward=""

# Never the kubeconfig of whoever runs this
kube() { kubectl --kubeconfig "$tmp/kubeconfig" "$@"; }

stop_forward() {
  [ -z "$forward" ] || { kill "$forward" && wait "$forward"; } 2>/dev/null || true
  forward=""
}

finish() {
  status=$?
  stop_forward
  if [ "$status" -ne 0 ]; then
    echo "Kubernetes check FAILED. Pods, events and logs:"
    kube get pods -A -o wide || true
    kube get events -A --sort-by=.lastTimestamp | tail -n 50 || true
    for namespace in default ragbox; do
      kube logs -n "$namespace" -l app.kubernetes.io/name=ragbox --all-containers --prefix --tail 100 || true
    done
  fi
  docker rm -fv "$cluster" >/dev/null 2>&1 || true
  docker rmi "$built" >/dev/null 2>&1 || true
  rm -rf "$tmp"
  exit "$status"
}
trap finish EXIT

fail() { echo "$1"; exit 1; }

# Signs in and does the steps of the quickstart, through a port-forward: check <namespace> <service>
check() {
  kube port-forward -n "$1" "svc/$2" :80 > "$tmp/forward.log" 2>&1 &
  forward=$!
  SECONDS=0
  until url=$(sed -n 's|^Forwarding from \(127.0.0.1:[0-9]*\).*|http://\1|p' "$tmp/forward.log") && [ -n "$url" ]; do
    [ "$SECONDS" -lt 30 ] || fail "No port-forward: $(cat "$tmp/forward.log")"
    sleep 1
  done
  token=$(curl -fsS -m 30 "$url/api/v1/auth/login" -H "Content-Type: application/json" \
    -d "{\"username\": \"admin\", \"password\": \"$password\"}" | jq -er .token)
  # For the documented curl calls, which know no sign-in
  printf 'silent\nshow-error\nheader = "Authorization: Bearer %s"\n' "$token" > "$tmp/.curlrc"
  CURL_HOME="$tmp" scripts/quickstart-steps.sh "$url"
  stop_forward
}

[ "$image" != "$built" ] || docker buildx build --load -t "$image" .

docker run -d --name "$cluster" --privileged --tmpfs /run -p 127.0.0.1::6443 "$k3s" \
  server --disable traefik,metrics-server,servicelb >/dev/null
SECONDS=0
until docker exec "$cluster" cat /etc/rancher/k3s/k3s.yaml > "$tmp/k3s.yaml" 2>/dev/null &&
  sed "s|127.0.0.1:6443|$(docker port "$cluster" 6443)|" "$tmp/k3s.yaml" > "$tmp/kubeconfig" &&
  kube wait --for=condition=Ready node --all --timeout=10s >/dev/null 2>&1; do
  [ "$SECONDS" -lt 120 ] || { docker logs --tail 50 "$cluster"; fail "The cluster did not start"; }
  sleep 1
done
echo "Cluster ready after $SECONDS s"
docker save "$image" | docker exec -i "$cluster" ctr -n k8s.io images import - >/dev/null

# The name is the same in every namespace: the chart goes to `default`, the manifests to `ragbox`
kube create configmap stub-llm --from-file=admin-ui/e2e/support/stub-llm.mjs
kube create deployment provider --image=node:26-alpine --port=18081 --dry-run=client -o json -- node /stub/stub-llm.mjs |
  jq '.spec.template.spec |= (.volumes = [{name: "stub", configMap: {name: "stub-llm"}}]
    | .containers[0] += {env: [{name: "STUB_LLM_HOST", value: "0.0.0.0"}], volumeMounts: [{name: "stub", mountPath: "/stub"}]})' |
  kube apply -f -
kube expose deployment provider
provider=http://provider.default.svc.cluster.local:18081/v1

SECONDS=0
helm --kubeconfig "$tmp/kubeconfig" install ragbox deploy/helm/ragbox --namespace default --wait --timeout 5m \
  --set "image.repository=${image%:*},image.tag=${image##*:},image.pullPolicy=Never" \
  --set "secrets.security.adminPassword=$password,secrets.apiKeys.openai=fake-key" \
  --set "extraEnv[0].name=LLM_BASE_URL,extraEnv[0].value=$provider" \
  --set "extraEnv[1].name=EMBEDDING_BASE_URL,extraEnv[1].value=$provider" >/dev/null
echo "Helm chart: ready after $SECONDS s"
check default ragbox
helm --kubeconfig "$tmp/kubeconfig" uninstall ragbox --namespace default --wait

# As in deploy/kubernetes/README.md
SECONDS=0
kube apply -f deploy/kubernetes/namespace.yaml
kube create secret generic ragbox-secrets --namespace ragbox \
  --from-literal=pg-user=rag --from-literal=pg-password=rag --from-literal=jwt-secret="$(openssl rand -base64 32)" \
  --from-literal=admin-password="$password" --from-literal=openai-api-key=fake-key
kube apply -f deploy/kubernetes/configmap.yaml
kube patch configmap ragbox-config -n ragbox -p "{\"data\": {\"LLM_BASE_URL\": \"$provider\", \"EMBEDDING_BASE_URL\": \"$provider\"}}"
kube apply -f deploy/kubernetes/postgres.yaml
sed "s|image: ghcr.io/llm4s/rag_in_a_box:.*|image: $image|" deploy/kubernetes/api.yaml > "$tmp/api.yaml"
grep -q "image: $image" "$tmp/api.yaml" || fail "No server image in deploy/kubernetes/api.yaml"
kube apply -f "$tmp/api.yaml"
kube rollout status -n ragbox deployment/ragbox-api --timeout=5m
echo "Manifests: ready after $SECONDS s"
check ragbox ragbox-api
echo "Kubernetes check passed"
