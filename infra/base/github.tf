# GitHub Actions signs in to AWS with a short-lived OIDC token, so no AWS key is stored in GitHub.
# Two roles, so a feature-branch push can deploy code but can't create or delete infrastructure.

resource "aws_iam_openid_connect_provider" "github" {
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
}

locals {
  repo = "repo:${var.github_owner}/${var.github_repo}"
}

# --- github-deploy: pushes images and runs kubectl. Any push to master or feat/* may take it. ---

data "aws_iam_policy_document" "github_deploy_trust" {
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github.arn]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringLike" # StringLike because of the feat/* wildcard
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["${local.repo}:ref:refs/heads/master", "${local.repo}:ref:refs/heads/feat/*"]
    }
  }
}

resource "aws_iam_role" "github_deploy" {
  name               = "github-deploy"
  assume_role_policy = data.aws_iam_policy_document.github_deploy_trust.json
}

data "aws_iam_policy_document" "github_deploy" {
  statement {
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }
  statement {
    actions = [
      "ecr:BatchCheckLayerAvailability", "ecr:InitiateLayerUpload", "ecr:UploadLayerPart",
      "ecr:CompleteLayerUpload", "ecr:PutImage", "ecr:BatchGetImage",
      "ecr:DescribeImages", # skip the build when this commit's image is already there
    ]
    resources = [for repo in aws_ecr_repository.app : repo.arn]
  }
  statement {
    # Kubernetes permissions come from the role's EKS access entry (infra/runtime/access.tf).
    actions   = ["eks:DescribeCluster"]
    resources = ["arn:aws:eks:us-east-1:${local.account_id}:cluster/orchestra"]
  }
  statement {
    # Don't deploy into a paused environment (RDS stopped).
    actions   = ["rds:DescribeDBInstances"]
    resources = ["arn:aws:rds:us-east-1:${local.account_id}:db:orchestra"]
  }
  statement {
    # scripts/aws/dns.sh looks up the ALB's name.
    actions   = ["elasticloadbalancing:DescribeLoadBalancers"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "github_deploy" {
  role   = aws_iam_role.github_deploy.id
  policy = data.aws_iam_policy_document.github_deploy.json
}

# --- github-infra: runs Terraform. Only a job in the `aws-infra` environment, which needs your approval. ---

data "aws_iam_policy_document" "github_infra_trust" {
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github.arn]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["${local.repo}:environment:aws-infra"]
    }
  }
}

resource "aws_iam_role" "github_infra" {
  name                 = "github-infra"
  assume_role_policy   = data.aws_iam_policy_document.github_infra_trust.json
  max_session_duration = 7200 # `up` can take longer than the default hour
}

# What `up`, `down`, `pause` and `resume` need, and nothing for the base stack or other accounts'
# resources. Per service rather than per action: the runtime stack touches ~300 EC2/EKS/RDS/...
# actions, and a missed one would only show up halfway through an `up`.
data "aws_iam_policy_document" "github_infra" {
  # --- Terraform state: read base (for its outputs), read/write runtime, nothing else ---
  statement {
    sid       = "StateList"
    actions   = ["s3:ListBucket"]
    resources = ["arn:aws:s3:::orchestra-tfstate-${local.account_id}"]
  }
  statement {
    sid       = "StateRead"
    actions   = ["s3:GetObject"]
    resources = ["arn:aws:s3:::orchestra-tfstate-${local.account_id}/base/*", "arn:aws:s3:::orchestra-tfstate-${local.account_id}/runtime/*"]
  }
  statement {
    sid       = "StateWriteRuntime" # the state file and its .tflock lock file
    actions   = ["s3:PutObject", "s3:DeleteObject"]
    resources = ["arn:aws:s3:::orchestra-tfstate-${local.account_id}/runtime/*"]
  }

  # --- The services the runtime stack is made of, in this region only ---
  statement {
    sid = "RuntimeServices"
    actions = [
      "ec2:*", "eks:*", "rds:*", "es:*", "elasticache:*", "wafv2:*",
      "elasticloadbalancing:Describe*", # down.sh checks the ALB is gone
    ]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "aws:RequestedRegion"
      values   = ["us-east-1"]
    }
  }
  statement {
    sid       = "PrivateDnsForInterfaceEndpoints" # ecr.api / ecr.dkr with private DNS on
    actions   = ["route53:AssociateVPCWithHostedZone", "route53:DisassociateVPCFromHostedZone"]
    resources = ["*"]
  }

  # --- Base-stack resources the runtime stack only reads ---
  statement {
    sid       = "ReadAttachmentsBucket" # data "aws_s3_bucket" in infra/runtime/main.tf
    actions   = ["s3:GetBucket*", "s3:ListBucket"]
    resources = [aws_s3_bucket.attachments.arn]
  }
  statement {
    sid       = "ReadLogGroup" # data "aws_cloudwatch_log_group"; DescribeLogGroups has no resource-level scoping
    actions   = ["logs:DescribeLogGroups", "logs:ListTagsForResource", "logs:ListTagsLogGroup"]
    resources = ["*"]
  }

  # --- IAM: only roles and policies named orchestra-*, and only the EKS OIDC provider ---
  statement {
    sid = "OrchestraRoles"
    actions = [
      "iam:CreateRole", "iam:DeleteRole", "iam:GetRole", "iam:UpdateRole", "iam:UpdateAssumeRolePolicy",
      "iam:TagRole", "iam:UntagRole", "iam:ListRoleTags", "iam:PassRole",
      "iam:PutRolePolicy", "iam:GetRolePolicy", "iam:DeleteRolePolicy", "iam:ListRolePolicies",
      "iam:ListAttachedRolePolicies", "iam:ListInstanceProfilesForRole",
    ]
    resources = ["arn:aws:iam::${local.account_id}:role/orchestra-*"]
  }
  statement {
    # Only these three policies may be attached, so this role can't hand AdministratorAccess to a role it creates.
    sid       = "AttachKnownPolicies"
    actions   = ["iam:AttachRolePolicy", "iam:DetachRolePolicy"]
    resources = ["arn:aws:iam::${local.account_id}:role/orchestra-*"]
    condition {
      test     = "ArnEquals"
      variable = "iam:PolicyARN"
      values = [
        "arn:aws:iam::aws:policy/AmazonEKSClusterPolicy",
        "arn:aws:iam::aws:policy/AmazonEKSFargatePodExecutionRolePolicy",
        "arn:aws:iam::${local.account_id}:policy/orchestra-lb-controller",
      ]
    }
  }
  statement {
    sid = "OrchestraPolicies"
    actions = [
      "iam:CreatePolicy", "iam:DeletePolicy", "iam:GetPolicy", "iam:GetPolicyVersion", "iam:ListPolicyVersions",
      "iam:CreatePolicyVersion", "iam:DeletePolicyVersion", "iam:TagPolicy", "iam:UntagPolicy",
    ]
    resources = ["arn:aws:iam::${local.account_id}:policy/orchestra-*"]
  }
  statement {
    sid       = "ReadAwsManagedPolicies"
    actions   = ["iam:GetPolicy", "iam:GetPolicyVersion"]
    resources = ["arn:aws:iam::aws:policy/*"]
  }
  statement {
    sid       = "ListRoles" # read-only; has no resource-level scoping
    actions   = ["iam:ListRoles"]
    resources = ["*"]
  }
  statement {
    sid = "EksOidcProvider" # for IRSA
    actions = [
      "iam:CreateOpenIDConnectProvider", "iam:DeleteOpenIDConnectProvider", "iam:GetOpenIDConnectProvider",
      "iam:TagOpenIDConnectProvider", "iam:UntagOpenIDConnectProvider", "iam:UpdateOpenIDConnectProviderThumbprint",
      "iam:AddClientIDToOpenIDConnectProvider", "iam:RemoveClientIDFromOpenIDConnectProvider",
      "iam:ListOpenIDConnectProviderTags",
    ]
    resources = ["arn:aws:iam::${local.account_id}:oidc-provider/oidc.eks.us-east-1.amazonaws.com/*"]
  }
  statement {
    sid       = "ServiceLinkedRoles" # EKS, Fargate, RDS, ElastiCache and ELB create theirs on first use
    actions   = ["iam:CreateServiceLinkedRole"]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "iam:AWSServiceName"
      values = [
        "eks.amazonaws.com", "eks-fargate.amazonaws.com", "rds.amazonaws.com",
        "elasticache.amazonaws.com", "elasticloadbalancing.amazonaws.com",
      ]
    }
  }
  statement {
    # Before creating one, EKS checks whether the service-linked role already exists as the caller
    # (CreateFargateProfile fails with "missing permissions for 'iam:GetRole'" without this). While
    # the role doesn't exist yet, IAM checks the name without its path, hence the second ARN.
    sid     = "ReadServiceLinkedRoles"
    actions = ["iam:GetRole"]
    resources = [
      "arn:aws:iam::${local.account_id}:role/aws-service-role/*",
      "arn:aws:iam::${local.account_id}:role/AWSServiceRoleFor*",
    ]
  }

  # --- Secrets ---
  statement {
    # RDS keeps the admin password in its own secret (manage_master_user_password), created as this role.
    sid = "RdsManagedSecret"
    actions = [
      "secretsmanager:CreateSecret", "secretsmanager:DeleteSecret", "secretsmanager:DescribeSecret",
      "secretsmanager:TagResource", "secretsmanager:PutSecretValue", "secretsmanager:RotateSecret",
    ]
    resources = ["arn:aws:secretsmanager:us-east-1:${local.account_id}:secret:rds!*"]
  }
  statement {
    sid       = "KmsForRdsManagedSecret" # the AWS-managed key Secrets Manager encrypts it with
    actions   = ["kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt"]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["secretsmanager.us-east-1.amazonaws.com", "rds.us-east-1.amazonaws.com"]
    }
  }
  statement {
    sid       = "ReadSecretsForDbSetup" # scripts/aws/db_setup.sh: the role passwords and the RDS admin password
    actions   = ["secretsmanager:GetSecretValue"]
    resources = ["arn:aws:secretsmanager:us-east-1:${local.account_id}:secret:orchestra/*", "arn:aws:secretsmanager:us-east-1:${local.account_id}:secret:rds!*"]
  }
}

resource "aws_iam_role_policy" "github_infra" {
  role   = aws_iam_role.github_infra.id
  policy = data.aws_iam_policy_document.github_infra.json
}
