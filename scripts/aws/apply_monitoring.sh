#!/usr/bin/env bash
# Prometheus, Grafana, Phoenix, redis-exporter. Run by up.sh; run it again after
# changing anything in observability/ (the ConfigMap names change with the content, which restarts
# the pods that use them).
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

ECR_REGISTRY="$(account_id).dkr.ecr.$AWS_REGION.amazonaws.com"
export ECR_REGISTRY # envsubst reads it from the environment

# shellcheck disable=SC2016 # envsubst gets the literal name, so it replaces only that one
kubectl kustomize --load-restrictor LoadRestrictionsNone deploy/k8s/monitoring \
  | envsubst '${ECR_REGISTRY}' \
  | kubectl apply -f -

for d in prometheus grafana phoenix redis-exporter; do
  kubectl rollout status "deployment/$d" -n monitoring --timeout=10m
done
