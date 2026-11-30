#!/usr/bin/env bash
# Creates the environment (~20-30 minutes): the runtime stack, the controllers, monitoring.
# The app itself comes after, from .github/workflows/deploy.yml or `scripts/aws/apply_app.sh <sha>`.
#
# Needs API_DOMAIN (api.<domain>) and FRONTEND_ORIGIN (https://app.<domain>).
# Runs the same from your laptop (after `aws sso login`) and from .github/workflows/infra.yml.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

: "${API_DOMAIN:?set API_DOMAIN, e.g. api.orchestra-demo.dev}"
: "${FRONTEND_ORIGIN:?set FRONTEND_ORIGIN, e.g. https://app.orchestra-demo.dev}"

tf_init base
tf_init runtime

# Restore RDS from the newest snapshot (the one the last `down` took). None yet = a new database,
# set up further down by db_setup.sh.
SNAPSHOT=$(aws rds describe-db-snapshots --db-instance-identifier orchestra --snapshot-type manual \
  --query 'reverse(sort_by(DBSnapshots, &SnapshotCreateTime))[0].DBSnapshotIdentifier' --output text)
if [ "$SNAPSHOT" = "None" ]; then
  SNAPSHOT=""
  echo "no RDS snapshot yet: starting with an empty database"
else
  echo "restoring RDS from $SNAPSHOT"
fi

terraform -chdir=infra/runtime apply -auto-approve -input=false -var "rds_snapshot_id=$SNAPSHOT"

aws eks update-kubeconfig --name "$CLUSTER" --region "$AWS_REGION"

# Before any pod starts: pods only pick up the logging config when they start.
kubectl apply -f deploy/k8s/aws/fargate-logging.yaml

scripts/aws/cluster_addons.sh

# Addresses that change with every environment, plus the deploy settings apply_app.sh needs.
# OPENSEARCH_NEEDS_REINDEX: the OpenSearch domain is new and empty; the next deploy fills it from
# Postgres and sets this to false.
# Both namespaces get a copy, because a pod can only read ConfigMaps in its own namespace.
kubectl apply -f deploy/k8s/aws/namespace.yaml -f deploy/k8s/monitoring/namespace.yaml
for ns in orchestra monitoring; do
  kubectl -n "$ns" create configmap aws-endpoints \
    --from-literal=RDS_HOST="$(tf_output runtime rds_host)" \
    --from-literal=REDIS_HOST="$(tf_output runtime redis_host)" \
    --from-literal=OPENSEARCH_URL="https://$(tf_output runtime opensearch_endpoint):443" \
    --from-literal=WAF_ACL_ARN="$(tf_output runtime waf_acl_arn)" \
    --from-literal=CERTIFICATE_ARN="$(tf_output base certificate_arn)" \
    --from-literal=ATTACHMENTS_BUCKET="$(tf_output base attachments_bucket)" \
    --from-literal=API_DOMAIN="$API_DOMAIN" \
    --from-literal=FRONTEND_ORIGIN="$FRONTEND_ORIGIN" \
    --from-literal=OPENSEARCH_NEEDS_REINDEX=true \
    --dry-run=client -o yaml | kubectl apply -f -
done

# A new database needs its roles and databases before Phoenix or any app pod can log in.
if [ -z "$SNAPSHOT" ]; then
  scripts/aws/db_setup.sh
fi

scripts/aws/apply_monitoring.sh

echo "environment is up. Next: deploy the app (deploy workflow, or scripts/aws/apply_app.sh <git sha>)."
