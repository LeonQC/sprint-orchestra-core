# Firewall in front of the ALB (attached by the Ingress annotation wafv2-acl-arn). In the runtime
# stack so it costs nothing while the environment is down. WAF only sees IP addresses; the real
# per-user limits are in ai-service.

locals {
  # Requests per 5 minutes per IP. "" = every path. ai-rate is written out as its own rule below.
  rate_limits = {
    login-rate = { priority = 4, limit = 30, path = "/api/auth/" } # password guessing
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
        # Ask AI follow-ups resend earlier answers, and an answer about XSS quotes code like
        # <script>. This rule blocked those, and the browser showed "Cannot reach the server".
        # Only count it here; the xss-body rule below still blocks it outside ai-service.
        rule_action_override {
          name = "CrossSiteScripting_BODY"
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

  # Blocks what CrossSiteScripting_BODY (counted above) matched, except on ai-service.
  # ai-service requests skip the block: the ALB rewrites /api/ai/ask to /ask before WAF sees it,
  # so they don't start with /api/; "not /api/ai/" covers the path before the rewrite too.
  rule {
    name     = "xss-body"
    priority = 7
    action {
      block {}
    }
    statement {
      and_statement {
        statement {
          label_match_statement {
            scope = "LABEL"
            key   = "awswaf:managed:aws:core-rule-set:CrossSiteScripting_Body"
          }
        }
        statement {
          byte_match_statement {
            search_string         = "/api/"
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
        statement {
          not_statement {
            statement {
              byte_match_statement {
                search_string         = "/api/ai/"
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
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "xss-body"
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

  # 300 requests per 5 minutes per IP to ai-service: a floor, ai-service has per-user limits.
  # WAF sees the path after the ALB rewrite (/api/ai/ask becomes /ask, as the WAF's sampled
  # requests show), so matching "/api/ai/" alone never counted anything. ai-service paths are
  # the ones that don't start with /api/; "/api/ai/" is kept in case WAF sees the original path.
  # (/oauth2 and /login/oauth2 also don't start with /api/; the few login redirects don't matter.)
  rule {
    name     = "ai-rate"
    priority = 5
    action {
      block {}
    }
    statement {
      rate_based_statement {
        limit              = 300
        aggregate_key_type = "IP"
        scope_down_statement {
          or_statement {
            statement {
              byte_match_statement {
                search_string         = "/api/ai/"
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
            statement {
              not_statement {
                statement {
                  byte_match_statement {
                    search_string         = "/api/"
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
        }
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "ai-rate"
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
