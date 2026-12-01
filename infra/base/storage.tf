# Issue attachments. Only jira-backend (read/write) and vectorization-service (read) reach it, through
# their IRSA roles; browsers never get a direct S3 link.
resource "aws_s3_bucket" "attachments" {
  bucket        = "orchestra-attachments-${local.account_id}"
  force_destroy = true # destroying the base stack is only for removing everything
}

resource "aws_s3_bucket_public_access_block" "attachments" {
  bucket                  = aws_s3_bucket.attachments.id
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
}

# One log group for every pod, kept after `down` so the last session's logs can still be read.
resource "aws_cloudwatch_log_group" "pods" {
  name              = "/eks/orchestra/pods"
  retention_in_days = 14
}

# The secrets themselves, without values. Values are put in with the AWS CLI (infra/README.md,
# step 3), so no password ever ends up in Terraform's state file.
resource "aws_secretsmanager_secret" "app" {
  name                    = "orchestra/app"
  recovery_window_in_days = 7
}

resource "aws_secretsmanager_secret" "llm_providers" {
  name                    = "orchestra/llm-providers"
  recovery_window_in_days = 7
}

# OpenSearch in a VPC needs this role, and an account has it only after the first VPC domain.
# Here so the runtime stack's first apply doesn't fail on a fresh account.
resource "aws_iam_service_linked_role" "opensearch" {
  aws_service_name = "opensearchservice.amazonaws.com"
}

resource "aws_budgets_budget" "monthly" {
  name         = "orchestra-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.monthly_budget_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  # A budget subtracts credits by default: while credits cover the bill it would stay at $0 and never
  # alert. Count the cost before credits, so the alerts follow actual usage.
  cost_types {
    include_credit = false
  }

  # Early warning: about what one forgotten night of a running environment costs.
  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 20
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.budget_email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 50
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.budget_email]
  }

  # AWS needs about 5 weeks of history before it forecasts, so this one stays quiet at first.
  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.budget_email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.budget_email]
  }
}
