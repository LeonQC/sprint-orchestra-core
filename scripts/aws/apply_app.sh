#!/usr/bin/env bash
# Puts one version of the app on the running environment and waits until it's serving.
# Usage: scripts/aws/apply_app.sh <git sha whose images are in ECR>
# Called by .github/workflows/deploy.yml; works the same from a laptop.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

TAG="${1:?usage: apply_app.sh <git sha>}"

setting() {
  kubectl get configmap aws-endpoints -n orchestra -o jsonpath="{.data.$1}"
}

IMAGE_TAG="$TAG"
ACCOUNT_ID=$(account_id)
ECR_REGISTRY="$ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com"
API_DOMAIN=$(setting API_DOMAIN)
FRONTEND_ORIGIN=$(setting FRONTEND_ORIGIN)
CERTIFICATE_ARN=$(setting CERTIFICATE_ARN)
WAF_ACL_ARN=$(setting WAF_ACL_ARN)
ATTACHMENTS_BUCKET=$(setting ATTACHMENTS_BUCKET)
# envsubst reads them from the environment.
export IMAGE_TAG ACCOUNT_ID ECR_REGISTRY API_DOMAIN FRONTEND_ORIGIN CERTIFICATE_ARN WAF_ACL_ARN ATTACHMENTS_BUCKET

# Single quotes on purpose: envsubst gets the literal names and replaces only these.
# shellcheck disable=SC2016
VARS='${IMAGE_TAG} ${ACCOUNT_ID} ${ECR_REGISTRY} ${API_DOMAIN} ${FRONTEND_ORIGIN} ${CERTIFICATE_ARN} ${WAF_ACL_ARN} ${ATTACHMENTS_BUCKET}'

# An empty value would deploy silently wrong (e.g. an Ingress for host ""), so stop instead.
for name in IMAGE_TAG ACCOUNT_ID ECR_REGISTRY API_DOMAIN FRONTEND_ORIGIN CERTIFICATE_ARN WAF_ACL_ARN ATTACHMENTS_BUCKET; do
  if [ -z "${!name}" ]; then
    echo "$name is empty. Is the environment up (scripts/aws/up.sh writes the aws-endpoints ConfigMap)?" >&2
    exit 1
  fi
done

kubectl kustomize --load-restrictor LoadRestrictionsNone deploy/k8s/aws \
  | envsubst "$VARS" \
  | kubectl apply -f -

for d in zookeeper kafka litellm jira-backend ai-service vectorization-service; do
  kubectl rollout status "deployment/$d" -n orchestra --timeout=10m
done

# --- After the pods are up. None of these services has a public address, so reach each one
# through a temporary kubectl port-forward on this machine. ---

FORWARDS=()
stop_forwards() {
  for pid in "${FORWARDS[@]}"; do
    kill "$pid" 2>/dev/null || true
  done
}
trap stop_forwards EXIT

forward() {
  local service="$1" local_port="$2" remote_port="$3"
  kubectl port-forward -n orchestra "svc/$service" "$local_port:$remote_port" >/dev/null 2>&1 &
  FORWARDS+=("$!")
  for _ in $(seq 1 30); do
    if curl -s -o /dev/null "http://localhost:$local_port/"; then return 0; fi
    sleep 1
  done
  echo "port-forward to $service did not come up" >&2
  return 1
}

secret_value() {
  kubectl get secret "$1" -n orchestra -o jsonpath="{.data.$2}" | base64 -d
}

# 1. LiteLLM virtual keys. The key strings live in Secrets Manager; the gateway also needs them as
#    rows in its own database before it accepts them. Idempotent (creates or updates), so it runs on
#    every deploy: a new database, a rotated key or a changed budget in the script all just work.
forward litellm 14000 4000
LITELLM_URL=http://localhost:14000 \
LITELLM_MASTER_KEY="$(secret_value litellm LITELLM_MASTER_KEY)" \
LITELLM_AI_SERVICE_KEY="$(secret_value ai-service AI_OPENAI_API_KEY)" \
LITELLM_VEC_SERVICE_KEY="$(secret_value vectorization-service VEC_OPENAI_API_KEY)" \
  scripts/litellm_provision_keys.sh

# 2. OpenSearch is created empty by every `up` (it's rebuilt from Postgres instead of being kept).
#    Fill it once, on the first deploy after `up`: the search bar (jira-backend's indices) and the
#    keyword half of Ask AI (vectorization-service's chunk index).
if [ "$(setting OPENSEARCH_NEEDS_REINDEX)" = "true" ]; then
  forward jira-backend 18081 8081
  forward vectorization-service 18100 8100
  curl -fsS -X POST -H "X-Internal-Token: $(secret_value jira-backend INTERNAL_SERVICE_TOKEN)" \
    http://localhost:18081/internal/search/reindex
  echo
  curl -fsS -X POST http://localhost:18100/search/reindex
  echo
  kubectl patch configmap aws-endpoints -n orchestra --type merge \
    -p '{"data":{"OPENSEARCH_NEEDS_REINDEX":"false"}}'
fi

echo "deployed $TAG"
