# Runtime stack: created by `scripts/aws/up.sh` before a demo and destroyed by `down.sh` after it
# (~$0.60 an hour while it exists). VPC, NAT, endpoints, EKS on Fargate, RDS, OpenSearch,
# ElastiCache, WAF. It reads what it needs from the base stack by name, not through remote state.

terraform {
  required_version = ">= 1.10"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    tls = {
      source  = "hashicorp/tls"
      version = "~> 4.0"
    }
  }

  backend "s3" {
    key          = "runtime/terraform.tfstate"
    use_lockfile = true
    encrypt      = true
  }
}

provider "aws" {
  region = "us-east-1"
  default_tags {
    tags = { Project = "orchestra", Stack = "runtime" }
  }
}

variable "eks_version" {
  type        = string
  default     = "1.36"
  description = "A Kubernetes version in EKS standard support (1.34 leaves it on 2026-12-02), 1.30+ for preStop.sleep."
}

variable "admin_principal_arn" {
  type        = string
  description = "Your IAM user (arn:aws:iam::<account>:user/<you>), so your kubectl works (infra/README.md)."
}

variable "github_infra_role_arn" {
  type        = string
  description = "infra/base output github_infra_role_arn."
}

variable "github_deploy_role_arn" {
  type        = string
  description = "infra/base output github_deploy_role_arn."
}

variable "rds_snapshot_id" {
  type        = string
  default     = ""
  description = "Snapshot to restore RDS from. up.sh passes the newest one; empty = a new, empty database."
}

data "aws_caller_identity" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  # Pinned by AZ ID, not name: us-east-1a is a different physical AZ in each account.
  az_ids = ["use1-az1", "use1-az2"]
}

# From the base stack, found by their fixed names.
data "aws_s3_bucket" "attachments" {
  bucket = "orchestra-attachments-${local.account_id}"
}

data "aws_cloudwatch_log_group" "pods" {
  name = "/eks/orchestra/pods"
}
