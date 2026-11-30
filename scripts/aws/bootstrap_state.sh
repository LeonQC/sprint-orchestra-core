#!/usr/bin/env bash
# Run once per AWS account, before any `terraform init`: creates the S3 bucket that holds the
# Terraform state of infra/base and infra/runtime.
#
# Why a script and not Terraform: Terraform would need somewhere to keep the state of the bucket that
# holds its state. A bucket made by the CLI has no state at all. Safe to run again: every step only
# sets what is already set.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/aws/common.sh

BUCKET=$(state_bucket)

if aws s3api head-bucket --bucket "$BUCKET" 2>/dev/null; then
  echo "bucket $BUCKET already exists"
else
  # us-east-1 is the one region where create-bucket must NOT get a LocationConstraint.
  aws s3api create-bucket --bucket "$BUCKET" --region "$AWS_REGION"
  echo "created $BUCKET"
fi

# Keep every old version of the state, so a broken apply can be rolled back to the previous file.
aws s3api put-bucket-versioning --bucket "$BUCKET" --versioning-configuration Status=Enabled

aws s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true

aws s3api put-bucket-encryption --bucket "$BUCKET" --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'

# State files contain passwords and keys in plain text: refuse any request that isn't HTTPS.
aws s3api put-bucket-policy --bucket "$BUCKET" --policy "$(cat <<EOF
{
  "Version": "2012-10-17",
  "Statement": [{
    "Sid": "HttpsOnly",
    "Effect": "Deny",
    "Principal": "*",
    "Action": "s3:*",
    "Resource": ["arn:aws:s3:::$BUCKET", "arn:aws:s3:::$BUCKET/*"],
    "Condition": {"Bool": {"aws:SecureTransport": "false"}}
  }]
}
EOF
)"

# Old state versions are only useful for a while.
aws s3api put-bucket-lifecycle-configuration --bucket "$BUCKET" --lifecycle-configuration \
  '{"Rules":[{"ID":"expire-old-versions","Status":"Enabled","Filter":{},"NoncurrentVersionExpiration":{"NoncurrentDays":90}}]}'

echo "state bucket ready: s3://$BUCKET"
