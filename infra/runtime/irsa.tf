# IRSA: a pod trades its Kubernetes service-account token with STS for AWS keys that last an hour.
# Each role trusts exactly one service account in one namespace. (Fargate can't run the EKS Pod
# Identity agent, which is a DaemonSet, so IRSA it is.)

data "tls_certificate" "eks" {
  url = aws_eks_cluster.main.identity[0].oidc[0].issuer
}

resource "aws_iam_openid_connect_provider" "eks" {
  url             = aws_eks_cluster.main.identity[0].oidc[0].issuer
  client_id_list  = ["sts.amazonaws.com"]
  thumbprint_list = [data.tls_certificate.eks.certificates[0].sha1_fingerprint]
}

locals {
  oidc_host = replace(aws_iam_openid_connect_provider.eks.url, "https://", "")

  # Role name -> the one service account that may take it. The role names are fixed, so the
  # ServiceAccount annotations in deploy/k8s/ can be written without Terraform outputs.
  irsa = {
    "orchestra-jira-backend"          = "orchestra:jira-backend"
    "orchestra-vectorization-service" = "orchestra:vectorization-service"
    "orchestra-external-secrets"      = "external-secrets:external-secrets"
    "orchestra-lb-controller"         = "kube-system:aws-load-balancer-controller"
    # Alertmanager runs as a sidecar in the Prometheus pod, so it has Prometheus's service account.
    "orchestra-alertmanager" = "monitoring:prometheus"
  }
}

data "aws_iam_policy_document" "irsa_trust" {
  for_each = local.irsa
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.eks.arn]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.oidc_host}:sub"
      values   = ["system:serviceaccount:${each.value}"]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.oidc_host}:aud"
      values   = ["sts.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "irsa" {
  for_each           = local.irsa
  name               = each.key
  assume_role_policy = data.aws_iam_policy_document.irsa_trust[each.key].json
}

# --- What each role may do ---

data "aws_iam_policy_document" "jira_backend" {
  statement {
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
    resources = ["${data.aws_s3_bucket.attachments.arn}/*"]
  }
  statement {
    actions   = ["s3:ListBucket"]
    resources = [data.aws_s3_bucket.attachments.arn]
  }
}

resource "aws_iam_role_policy" "jira_backend" {
  role   = aws_iam_role.irsa["orchestra-jira-backend"].id
  policy = data.aws_iam_policy_document.jira_backend.json
}

data "aws_iam_policy_document" "vectorization_service" {
  statement {
    actions   = ["s3:GetObject"]
    resources = ["${data.aws_s3_bucket.attachments.arn}/*"]
  }
}

resource "aws_iam_role_policy" "vectorization_service" {
  role   = aws_iam_role.irsa["orchestra-vectorization-service"].id
  policy = data.aws_iam_policy_document.vectorization_service.json
}

data "aws_iam_policy_document" "external_secrets" {
  statement {
    actions   = ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
    resources = ["arn:aws:secretsmanager:us-east-1:${local.account_id}:secret:orchestra/*"]
  }
}

resource "aws_iam_role_policy" "external_secrets" {
  role   = aws_iam_role.irsa["orchestra-external-secrets"].id
  policy = data.aws_iam_policy_document.external_secrets.json
}

# AWS's published policy for the controller, copied from its v2.14.1 release
# (docs/install/iam_policy.json). Update the file together with the Helm chart version.
resource "aws_iam_policy" "lb_controller" {
  name   = "orchestra-lb-controller"
  policy = file("${path.module}/policies/lbc-iam-policy-v2.14.1.json")
}

resource "aws_iam_role_policy_attachment" "lb_controller" {
  role       = aws_iam_role.irsa["orchestra-lb-controller"].name
  policy_arn = aws_iam_policy.lb_controller.arn
}

# Alertmanager may publish to the alerts topic (infra/base/alerts.tf), and nothing else.
data "aws_iam_policy_document" "alertmanager" {
  statement {
    actions   = ["sns:Publish"]
    resources = ["arn:aws:sns:us-east-1:${local.account_id}:orchestra-alerts"]
  }
}

resource "aws_iam_role_policy" "alertmanager" {
  role   = aws_iam_role.irsa["orchestra-alertmanager"].id
  policy = data.aws_iam_policy_document.alertmanager.json
}
