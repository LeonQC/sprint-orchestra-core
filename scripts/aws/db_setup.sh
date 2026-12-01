#!/usr/bin/env bash
# Once ever, on a new, empty RDS instance: roles, databases, pgvector, the rag schema. up.sh runs it
# by itself when there was no snapshot to restore. Every later `up` restores a snapshot that already
# has all of it. jira-backend creates its own tables (Flyway) when it starts.
#
# RDS has no public address, so psql runs in a throwaway pod inside the cluster. The admin password
# is passed to that pod as an env var: visible to cluster admins only, while the pod exists (seconds).
# On Fargate the pod needs a new VM first (~1 minute), hence the longer --pod-running-timeout.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

tf_init runtime >/dev/null
RDS_HOST=$(tf_output runtime rds_host)
MASTER_SECRET=$(tf_output runtime rds_master_secret_arn)
ECR_REGISTRY="$(account_id).dkr.ecr.$AWS_REGION.amazonaws.com"

secret() {
  aws secretsmanager get-secret-value --secret-id "$1" --query SecretString --output text | jq -r ".$2"
}

# One psql session reads the three files in order; setup.sql ends connected to pocdb.
cat infra/db/setup.sql vectorization-service/schema/rag_schema.sql infra/db/rag_role.sql \
  | kubectl run db-setup -n orchestra -i --rm --restart=Never --pod-running-timeout=5m \
      --image="$ECR_REGISTRY/docker-hub/library/postgres:15" \
      --env="PGPASSWORD=$(secret "$MASTER_SECRET" password)" \
      -- psql "host=$RDS_HOST user=orchestra_admin dbname=postgres sslmode=require" -v ON_ERROR_STOP=1 \
         -v app_pw="$(secret orchestra/app DB_APP_PASSWORD)" \
         -v rag_pw="$(secret orchestra/app DB_RAG_PASSWORD)" \
         -v litellm_pw="$(secret orchestra/app DB_LITELLM_PASSWORD)"

echo "database ready"
