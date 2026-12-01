#!/usr/bin/env bash
# Shared by the other scripts in scripts/aws/. Source it, don't run it.

export AWS_REGION="${AWS_REGION:-us-east-1}"
export CLUSTER=orchestra

account_id() {
  aws sts get-caller-identity --query Account --output text
}

# The bucket name has the account id in it because S3 bucket names are global across all AWS users.
state_bucket() {
  echo "orchestra-tfstate-$(account_id)"
}

# A backend block can't use variables, so the bucket name is passed at init time instead.
tf_init() {
  local stack="$1"
  terraform -chdir="infra/$stack" init -input=false -reconfigure \
    -backend-config="bucket=$(state_bucket)" \
    -backend-config="region=$AWS_REGION"
}

tf_output() {
  local stack="$1" name="$2"
  terraform -chdir="infra/$stack" output -raw "$name"
}
