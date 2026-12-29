#!/usr/bin/env bash
# Invoked from ./lab. Never use the user's current kubectl context.
set -euo pipefail
export PATH="$PWD/.lab/bin:$PATH"
export KUBECONFIG="$PWD/.lab/kubeconfig"
export KIND_EXPERIMENTAL_PROVIDER=docker
cluster=beach-infra-lab
namespace=beach-lab
action=${1:-status}
mkdir -p .lab
chmod 700 .lab

for tool in kind kubectl; do
  command -v "$tool" >/dev/null || { echo "Install $tool first (see deploy/lab/README.md)." >&2; exit 1; }
done

node_id() {
  docker inspect --type container --format '{{.Id}}' "$cluster-control-plane"
}

# Even a same-named cluster is off limits unless this checkout created the node.
if kind get clusters 2>/dev/null | grep -Fxq "$cluster"; then
  if [[ ! -s .lab/node-id || "$(cat .lab/node-id)" != "$(node_id)" ]]; then
    echo "Another checkout owns kind cluster $cluster. Leaving it untouched." >&2
    exit 1
  fi
elif [[ $action == up ]]; then
  kind create cluster --name "$cluster" --image kindest/node:v1.34.0 \
    --wait 120s --kubeconfig "$KUBECONFIG"
  node_id > .lab/node-id
else
  echo "No lab cluster. Run ./lab kube up first." >&2
  exit 1
fi
# Concurrent status/check commands must never expose an empty or partial config.
(
  config=$(mktemp .lab/kubeconfig.XXXXXX)
  trap 'rm -f "$config"' EXIT
  kind get kubeconfig --name "$cluster" > "$config"
  mv "$config" "$KUBECONFIG"
)

k() {
  kubectl --context "kind-$cluster" --namespace "$namespace" "$@"
}

load_images() (
  set -e
  ./lab compose build app
  ./lab compose pull --ignore-buildable --policy missing
  images=()
  while IFS= read -r image; do images+=("$image"); done < <(./lab compose config --images)
  # Docker's containerd image store can export an incomplete multi-arch index.
  # Import only the node's platform, including the locally built app.
  if docker image save --help | grep -q -- '--platform'; then
    platform="linux/$(k get node "$cluster-control-plane" -o jsonpath='{.status.nodeInfo.architecture}')"
    archive=$(mktemp)
    trap 'rm -f "$archive"' EXIT
    docker image save --platform "$platform" --output "$archive" "${images[@]}"
    kind load image-archive "$archive" --name "$cluster"
  else
    kind load docker-image --name "$cluster" "${images[@]}"
  fi
)

deploy() {
  load_images
  k create namespace "$namespace" --dry-run=client -o yaml | k apply -f -
  k create secret generic lab-secrets --from-env-file=deploy/lab/.env.lab.local \
    --dry-run=client -o yaml | k apply --server-side -f -
  existing=$(k get deploy/app --ignore-not-found -o name)
  k apply -k deploy/lab
  if [[ -n "$existing" ]]; then k rollout restart deployment/app; fi
  k rollout status statefulset --timeout=180s
  k rollout status deployment --timeout=180s
  k get pods
}

forward() {
  local service=$1
  shift
  local log_file="$port_logs/${service##*/}"
  if [[ "$service" != pod/* ]]; then service="service/$service"; fi
  kubectl --context "kind-$cluster" -n "$namespace" port-forward --address 127.0.0.1 \
    "$service" "$@" > "$log_file" 2>&1 &
  local pid=$!
  pids+=("$pid")
  for ((i=0; i<100; i++)); do
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    if [[ $(grep -c '^Forwarding from' "$log_file") == "$#" ]]; then return; fi
    sleep 0.1
  done
  cat "$log_file" >&2
  echo "Could not port-forward $service. Check the local ports." >&2
  exit 1
}

stop_forwarding() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  wait || true
  rm -rf "$port_logs"
}

case "$action" in
  up) deploy ;;
  status) k get pods,svc,pvc ;;
  down)
    kind delete cluster --name "$cluster" --kubeconfig "$KUBECONFIG"
    rm -f .lab/node-id "$KUBECONFIG" ;;
  scale)
    [[ ${2:-} =~ ^[1-3]$ ]] || { echo 'Usage: ./lab kube scale 1|2|3' >&2; exit 2; }
    k scale deployment/app --replicas="$2"
    k rollout status deployment/app --timeout=180s ;;
  check|burst|stress|forward)
    port_logs=$(mktemp -d)
    pids=()
    trap stop_forwarding EXIT
    trap 'exit 130' INT TERM
    export LAB_API_PORT=28080 LAB_MANAGEMENT_PORT=28081 LAB_MAIL_PORT=28025
    export LAB_PROM_PORT=29090 LAB_GRAFANA_PORT=23000
    if [[ $action == stress ]]; then
      # A Service port-forward pins every connection to one pod. Forward each replica instead.
      k rollout status deploy/app --timeout=120s
      pod_names=$(k get pods -l app=beach-api --field-selector=status.phase=Running \
        -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}pod/{{.metadata.name}}{{"\n"}}{{end}}{{end}}')
      export LAB_KIND_PODS=0
      for pod in $pod_names; do
        port=$((28080 + 2 * LAB_KIND_PODS))
        forward "$pod" "$port:8080" "$((port + 1)):8081"
        LAB_KIND_PODS=$((LAB_KIND_PODS + 1))
      done
      [[ $LAB_KIND_PODS -ge 1 ]] || { echo "No running API pods" >&2; exit 1; }
      forward mailpit 28025:8025
      python3 -Bu deploy/lab/scripts/stress.py "${@:2}"
      exit
    fi
    forward app 28080:8080 28081:8081
    forward mailpit 28025:8025
    forward prometheus 29090:9090
    forward grafana 23000:3000
    if [[ $action == check || $action == burst ]]; then
      python3 -Bu "deploy/lab/scripts/$action.py"
    else
      forward rabbitmq 25673:15672
      echo 'API http://127.0.0.1:28080/swagger-ui.html | Health http://127.0.0.1:28081/actuator/health'
      echo 'Mailpit :28025 | Grafana :23000 | Prometheus :29090 | RabbitMQ :25673 (Ctrl+C to stop)'
      wait
    fi ;;
  *) echo "Usage: ./lab kube up|status|check|burst|stress|scale|forward|down" >&2; exit 2 ;;
esac
