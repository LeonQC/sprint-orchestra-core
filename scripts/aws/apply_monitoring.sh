#!/usr/bin/env bash
# Prometheus, Grafana, Phoenix, redis-exporter. Run by up.sh; run it again after
# changing anything in observability/ (the ConfigMap names change with the content, which restarts
# the pods that use them).
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

ACCOUNT_ID="$(account_id)"
ECR_REGISTRY="$ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com"
export ACCOUNT_ID ECR_REGISTRY # envsubst reads them from the environment

# shellcheck disable=SC2016 # envsubst gets the literal names, so it replaces only those
kubectl kustomize --load-restrictor LoadRestrictionsNone deploy/k8s/monitoring \
  | envsubst '${ECR_REGISTRY} ${ACCOUNT_ID}' \
  | kubectl apply -f -

for d in prometheus grafana phoenix redis-exporter; do
  kubectl rollout status "deployment/$d" -n monitoring --timeout=10m
done
