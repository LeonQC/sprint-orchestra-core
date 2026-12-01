#!/usr/bin/env bash
# Undoes pause.sh. RDS first, because the services connect to it on startup.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

aws rds start-db-instance --db-instance-identifier orchestra >/dev/null
aws rds wait db-instance-available --db-instance-identifier orchestra # ~5-10 minutes

aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION"
for ns in orchestra monitoring; do
  for d in $(kubectl get deployment -n "$ns" -o name); do
    n=$(kubectl get "$d" -n "$ns" -o jsonpath='{.metadata.annotations.orchestra/replicas-before-pause}')
    kubectl scale "$d" -n "$ns" --replicas="${n:-1}"
  done
done

# Not `apply_app.sh`: that needs an image tag, and re-applying would change what's running.
kubectl apply -f deploy/k8s/aws/hpa.yaml
echo "resumed"
