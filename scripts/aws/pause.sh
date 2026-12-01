#!/usr/bin/env bash
# Overnight between two test days: pods to 0, RDS stopped (~$7 a day instead of ~$14). The control
# plane, NAT, ALB, OpenSearch and ElastiCache can't be paused; for longer breaks use down.sh.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION"

# The HPAs would scale jira-backend and ai-service straight back up.
kubectl delete hpa --all -n orchestra

# Remember each Deployment's count, so resume.sh restores it. The Deployments stay, and with them
# the image each one was running.
for ns in orchestra monitoring; do
  for d in $(kubectl get deployment -n "$ns" -o name); do
    n=$(kubectl get "$d" -n "$ns" -o jsonpath='{.spec.replicas}')
    kubectl annotate "$d" -n "$ns" orchestra/replicas-before-pause="$n" --overwrite
    kubectl scale "$d" -n "$ns" --replicas=0
  done
done

# AWS starts a stopped RDS again by itself after 7 days, so don't pause longer than that.
aws rds stop-db-instance --db-instance-identifier orchestra >/dev/null
echo "paused. Resume with scripts/aws/resume.sh"
