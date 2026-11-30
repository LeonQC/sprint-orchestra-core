# Base stack: created once, never destroyed by `down`. Everything here is cheap or free while
# nothing runs (~$5 a month): image repositories, secrets, the attachments bucket, the certificate,
# the log group, GitHub's AWS roles, the budget alert, and the frontend on Amplify (frontend.tf).

terraform {
  required_version = ">= 1.10" # S3 state locking with use_lockfile (no DynamoDB table)

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }

  # The bucket name is passed by scripts/aws/common.sh (tf_init); scripts/aws/bootstrap_state.sh creates it.
  backend "s3" {
    key          = "base/terraform.tfstate"
    use_lockfile = true
    encrypt      = true
  }
}

provider "aws" {
  region = "us-east-1"
  default_tags {
    tags = { Project = "orchestra", Stack = "base" }
  }
}

variable "domain" {
  type        = string
  description = "Your Cloudflare domain, e.g. orchestra-demo.dev. The API is served at api.<domain>."
}

variable "github_owner" {
  type        = string
  description = "The GitHub account that owns your fork, spelled exactly as in its URL (GitHub's token is case-sensitive)."
}

variable "github_repo" {
  type        = string
  default     = "sprint-orchestra-core"
  description = "Your fork's repository name, as in its URL."
}

variable "budget_email" {
  type        = string
  description = "Where AWS Budgets sends the 50% and 100% alerts."
}

variable "monthly_budget_usd" {
  type    = number
  default = 50
}

data "aws_caller_identity" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
}
