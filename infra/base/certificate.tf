# HTTPS certificate for api.<domain>, attached to the ALB by the Ingress. ACM issues it only after
# the validation CNAME below is added in Cloudflare (infra/README.md, step 2).
resource "aws_acm_certificate" "api" {
  domain_name       = "api.${var.domain}"
  validation_method = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}
