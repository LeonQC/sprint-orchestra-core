# Add these as CNAME records in Cloudflare (DNS only, grey cloud), once. Keep them: ACM renews with them.
output "acm_validation" {
  value = [for o in aws_acm_certificate.api.domain_validation_options :
  { name = o.resource_record_name, value = o.resource_record_value }]
}

output "certificate_arn" {
  value = aws_acm_certificate.api.arn
}

output "alerts_topic_arn" {
  value = aws_sns_topic.alerts.arn
}

output "attachments_bucket" {
  value = aws_s3_bucket.attachments.bucket
}

output "ecr_registry" {
  value = "${local.account_id}.dkr.ecr.us-east-1.amazonaws.com"
}

# GitHub repository variables AWS_DEPLOY_ROLE_ARN and AWS_INFRA_ROLE_ARN, and infra/runtime/terraform.tfvars.
output "github_deploy_role_arn" {
  value = aws_iam_role.github_deploy.arn
}

output "github_infra_role_arn" {
  value = aws_iam_role.github_infra.arn
}

# --- Frontend (infra/base/frontend.tf) ---

# Studio repo variables AWS_DEPLOY_ROLE_ARN and AMPLIFY_APP_ID.
output "github_frontend_deploy_role_arn" {
  value = aws_iam_role.github_frontend_deploy.arn
}

output "amplify_app_id" {
  value = aws_amplify_app.web.id
}

# Add both as CNAME records in Cloudflare (DNS only, grey cloud), once. Each is "<name> CNAME <target>",
# with the name relative to the domain.
output "amplify_dns_records" {
  value = {
    certificate = aws_amplify_domain_association.web.certificate_verification_dns_record
    app         = [for s in aws_amplify_domain_association.web.sub_domain : s.dns_record]
  }
}
