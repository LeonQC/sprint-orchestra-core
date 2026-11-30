#!/usr/bin/env bash
# Destroys the environment. The base stack (images, secrets, attachments, logs) stays.
# The order matters: if the cluster or the controller goes first while the Ingress still exists,
# nothing is left to delete the ALB. It keeps billing, and it blocks Terraform from deleting the VPC.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

# 1. DNS first, so api.<domain> never points at a deleted load balancer.
if [ -n "${CLOUDFLARE_API_TOKEN:-}" ]; then
  scripts/aws/dns.sh delete
else
  echo "CLOUDFLARE_API_TOKEN not set: remove the api record in Cloudflare by hand" >&2
fi

if aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION" 2>/dev/null; then
  # 2. The Ingress: the controller deletes the ALB, its target groups and its security group.
  kubectl delete ingress orchestra -n orchestra --ignore-not-found --wait --timeout=10m
  if aws elbv2 describe-load-balancers --names orchestra-public >/dev/null 2>&1; then
    echo "ALB orchestra-public still exists; stopping before terraform destroy" >&2
    exit 1
  fi
  # 3. Every pod, so their network interfaces are gone before Terraform deletes the subnets.
  kubectl delete namespace orchestra monitoring --ignore-not-found --wait --timeout=10m
  # 4. The controllers last.
  helm uninstall external-secrets -n external-secrets || true
  helm uninstall aws-load-balancer-controller -n kube-system || true
fi

# 5. Everything else. RDS takes its final snapshot first (infra/runtime/data_stores.tf).
tf_init runtime
terraform -chdir=infra/runtime destroy -auto-approve -input=false

# 6. Keep the 3 newest RDS snapshots; each `down` adds one.
OLD=$(aws rds describe-db-snapshots --db-instance-identifier orchestra --snapshot-type manual \
  --query 'reverse(sort_by(DBSnapshots, &SnapshotCreateTime))[3:].DBSnapshotIdentifier' --output text)
for s in $OLD; do
  aws rds delete-db-snapshot --db-snapshot-identifier "$s" >/dev/null
  echo "deleted old snapshot $s"
done

# 7. Nothing left that bills by the hour. Each of these should print nothing.
aws elbv2 describe-load-balancers --query "LoadBalancers[?LoadBalancerName=='orchestra-public'].LoadBalancerName" --output text
aws ec2 describe-nat-gateways --filter Name=state,Values=available --query 'NatGateways[].NatGatewayId' --output text
aws ec2 describe-addresses --query 'Addresses[].PublicIp' --output text
echo "environment destroyed"
