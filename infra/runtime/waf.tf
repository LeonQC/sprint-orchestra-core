# Firewall in front of the ALB (attached by the Ingress annotation wafv2-acl-arn). In the runtime
# stack so it costs nothing while the environment is down. WAF only sees IP addresses; the real
# per-user limits are in ai-service.

locals {
  # Requests per 5 minutes per IP. "" = every path.
  rate_limits = {
    login-rate = { priority = 4, limit = 30, path = "/api/auth/" } # password guessing
    ai-rate    = { priority = 5, limit = 300, path = "/api/ai/" }  # a floor; ai-service has per-user limits
    all-rate   = { priority = 6, limit = 2000, path = "" }
  }
}

resource "aws_wafv2_web_acl" "api" {
  name  = "orchestra-api"
  scope = "REGIONAL"

  default_action {
    allow {}
  }

  rule {
    name     = "aws-common"
    priority = 1
    override_action {
      none {}
    }
    statement {
      managed_rule_group_statement {
        vendor_name = "AWS"
        name        = "AWSManagedRulesCommonRuleSet"
        # On an ALB, WAF reads only the first 8 KB of a body, and this rule blocks anything bigger:
        # every attachment upload and every long Ask AI conversation. Count it instead of blocking.
        rule_action_override {
          name = "SizeRestrictions_BODY"
          action_to_use {
            count {}
          }
        }
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "aws-common"
      sampled_requests_enabled   = true
    }
  }

  rule {
    name     = "aws-bad-inputs"
    priority = 2
    override_action {
      none {}
    }
    statement {
      managed_rule_group_statement {
        vendor_name = "AWS"
        name        = "AWSManagedRulesKnownBadInputsRuleSet"
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "aws-bad-inputs"
      sampled_requests_enabled   = true
    }
  }

  rule {
    name     = "aws-ip-reputation"
    priority = 3
    override_action {
      none {}
    }
    statement {
      managed_rule_group_statement {
        vendor_name = "AWS"
        name        = "AWSManagedRulesAmazonIpReputationList"
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "aws-ip-reputation"
      sampled_requests_enabled   = true
    }
  }

  dynamic "rule" {
    for_each = local.rate_limits
    content {
      name     = rule.key
      priority = rule.value.priority
      action {
        block {}
      }
      statement {
        rate_based_statement {
          limit              = rule.value.limit
          aggregate_key_type = "IP"

          # Only count requests under this path; the all-paths rule has no filter.
          dynamic "scope_down_statement" {
            for_each = rule.value.path == "" ? [] : [rule.value.path]
            content {
              byte_match_statement {
                search_string         = scope_down_statement.value
                positional_constraint = "STARTS_WITH"
                field_to_match {
                  uri_path {}
                }
                text_transformation {
                  priority = 0
                  type     = "NONE"
                }
              }
            }
          }
        }
      }
      visibility_config {
        cloudwatch_metrics_enabled = true
        metric_name                = rule.key
        sampled_requests_enabled   = true
      }
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "orchestra-api"
    sampled_requests_enabled   = true
  }
}
