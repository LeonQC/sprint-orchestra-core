#!/usr/bin/env bash
# The two controllers that run inside the cluster, installed with Helm after `terraform apply`:
# - AWS Load Balancer Controller: creates the ALB from deploy/k8s/aws/ingress.yaml.
# - External Secrets Operator: copies Secrets Manager values into Kubernetes Secrets.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

# Chart 1.14.1 = controller v2.14.1, the first with ALB URL rewrite (the /api/ai prefix strip).
# Its IAM policy is infra/runtime/policies/lbc-iam-policy-v2.14.1.json: update both together.
LBC_CHART_VERSION=1.14.1
ESO_CHART_VERSION=2.14.0

tf_init runtime >/dev/null

helm repo add eks https://aws.github.io/eks-charts --force-update >/dev/null
helm repo add external-secrets https://charts.external-secrets.io --force-update >/dev/null

# On Fargate there is no instance metadata to discover these, so they are passed in. The service
# account names must match the IRSA roles' trust (infra/runtime/irsa.tf).
helm upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller \
  --version "$LBC_CHART_VERSION" -n kube-system \
  --set clusterName="$CLUSTER" \
  --set region="$AWS_REGION" \
  --set vpcId="$(tf_output runtime vpc_id)" \
  --set serviceAccount.name=aws-load-balancer-controller \
  --set serviceAccount.annotations."eks\.amazonaws\.com/role-arn"="$(tf_output runtime lbc_role_arn)" \
  --wait --timeout 10m

# --wait matters: until its webhook answers, creating an ExternalSecret fails.
# webhook.port: the chart's default 10250 is the kubelet's port, and on Fargate every pod has its own
# kubelet on its own IP, so the API server reached the kubelet instead ("certificate is valid for
# fargate-ip-..., not external-secrets-webhook.external-secrets.svc").
helm upgrade --install external-secrets external-secrets/external-secrets \
  --version "$ESO_CHART_VERSION" -n external-secrets --create-namespace \
  --set webhook.port=9443 \
  --set serviceAccount.name=external-secrets \
  --set serviceAccount.annotations."eks\.amazonaws\.com/role-arn"="$(tf_output runtime eso_role_arn)" \
  --wait --timeout 10m

kubectl apply -f deploy/k8s/secret-store.yaml

echo "controllers ready"
