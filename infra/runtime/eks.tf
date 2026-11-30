# EKS with every pod on Fargate: no EC2 nodes to size or patch. Terraform stops at an empty cluster;
# scripts/aws/cluster_addons.sh installs the two controllers with Helm, and deploy/k8s/ the pods.

# --- The control plane ---

data "aws_iam_policy_document" "eks_cluster_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "eks_cluster" {
  name               = "orchestra-eks-cluster"
  assume_role_policy = data.aws_iam_policy_document.eks_cluster_trust.json
}

resource "aws_iam_role_policy_attachment" "eks_cluster" {
  role       = aws_iam_role.eks_cluster.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonEKSClusterPolicy"
}

resource "aws_eks_cluster" "main" {
  name     = "orchestra"
  role_arn = aws_iam_role.eks_cluster.arn
  version  = var.eks_version

  access_config {
    authentication_mode = "API" # who may use kubectl = the access entries in access.tf
    # Off: otherwise whoever runs `terraform apply` silently becomes admin. access.tf names every
    # admin instead, so the result is the same whether you or GitHub Actions created the cluster.
    bootstrap_cluster_creator_admin_permissions = false
  }

  vpc_config {
    subnet_ids              = aws_subnet.private[*].id
    endpoint_private_access = true
    # Public so kubectl works from a laptop and from GitHub Actions, whose IPs change all the time.
    # Every call still needs IAM credentials and an access entry.
    endpoint_public_access = true
  }

  depends_on = [aws_iam_role_policy_attachment.eks_cluster]
}

# --- Fargate: which namespaces run where, and the role Fargate itself uses ---

data "aws_iam_policy_document" "fargate_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["eks-fargate-pods.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:aws:eks:us-east-1:${local.account_id}:fargateprofile/orchestra/*"]
    }
  }
}

resource "aws_iam_role" "fargate_pod_execution" {
  name               = "orchestra-fargate-pod-execution"
  assume_role_policy = data.aws_iam_policy_document.fargate_trust.json
}

# Pull images from ECR.
resource "aws_iam_role_policy_attachment" "fargate_pod_execution" {
  role       = aws_iam_role.fargate_pod_execution.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonEKSFargatePodExecutionRolePolicy"
}

data "aws_iam_policy_document" "fargate_extra" {
  # Fargate's built-in Fluent Bit writes each pod's stdout here (deploy/k8s/aws/fargate-logging.yaml).
  statement {
    actions   = ["logs:CreateLogStream", "logs:DescribeLogStreams", "logs:PutLogEvents"]
    resources = [data.aws_cloudwatch_log_group.pods.arn, "${data.aws_cloudwatch_log_group.pods.arn}:*"]
  }
  # The first pull of a third-party image makes ECR create the cache repository and import it.
  statement {
    actions = ["ecr:CreateRepository", "ecr:BatchImportUpstreamImage"]
    resources = [
      "arn:aws:ecr:us-east-1:${local.account_id}:repository/docker-hub/*",
      "arn:aws:ecr:us-east-1:${local.account_id}:repository/ghcr/*",
    ]
  }
}

resource "aws_iam_role_policy" "fargate_extra" {
  role   = aws_iam_role.fargate_pod_execution.id
  policy = data.aws_iam_policy_document.fargate_extra.json
}

resource "aws_eks_fargate_profile" "main" {
  for_each               = toset(["orchestra", "monitoring", "kube-system", "external-secrets"])
  cluster_name           = aws_eks_cluster.main.name
  fargate_profile_name   = each.key
  pod_execution_role_arn = aws_iam_role.fargate_pod_execution.arn
  subnet_ids             = aws_subnet.private[*].id

  selector {
    namespace = each.key
  }
}

# --- Add-ons ---

# CoreDNS turns `jira-backend` into an address. By default it waits for EC2 nodes, so on a
# Fargate-only cluster it would stay Pending and no service could find another.
resource "aws_eks_addon" "coredns" {
  cluster_name         = aws_eks_cluster.main.name
  addon_name           = "coredns"
  configuration_values = jsonencode({ computeType = "Fargate" })
  # A new cluster already runs a self-managed CoreDNS; take it over instead of failing on the conflict.
  resolve_conflicts_on_create = "OVERWRITE"
  depends_on                  = [aws_eks_fargate_profile.main]
}

# Reports pod CPU, which the HPAs scale on. [check] on the first apply that it reaches Running on
# Fargate; if not, install it with Helm in cluster_addons.sh instead.
resource "aws_eks_addon" "metrics_server" {
  cluster_name = aws_eks_cluster.main.name
  addon_name   = "metrics-server"
  depends_on   = [aws_eks_fargate_profile.main]
}
