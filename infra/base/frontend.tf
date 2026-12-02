# The frontend (sprint-orchestra-studio) on Amplify Hosting at app.<domain>. Kept in the base stack,
# so the page stays up while the backend is down.
#
# No repository: Amplify never builds anything itself. The studio repo's GitHub Actions builds the
# page and uploads it (its .github/workflows/deploy.yml), the same way core's deploy.yml ships the
# backend. That way any branch can be deployed by hand, not only the one Amplify would watch.

variable "github_frontend_repo" {
  type        = string
  default     = "sprint-orchestra-studio"
  description = "The frontend repository's name, as in its URL (same owner as github_owner)."
}

resource "aws_amplify_app" "web" {
  name     = "orchestra-web"
  platform = "WEB" # static files only, no server-side rendering

  # Reloading /spaces/5/board must serve the app, not a 404: every path without a file extension
  # (and every unknown extension) gets index.html, and React Router takes it from there.
  custom_rule {
    source = "</^[^.]+$|\\.(?!(css|gif|ico|jpg|js|png|txt|svg|woff|woff2|ttf|map|json|webp)$)([^.]+$)/>"
    target = "/index.html"
    status = "200"
  }
}

# The one Amplify branch. Its name has nothing to do with git branches: whatever git branch the
# workflow deploys ends up here, and app.<domain> points here.
resource "aws_amplify_branch" "live" {
  app_id      = aws_amplify_app.web.id
  branch_name = "live"
  stage       = "PRODUCTION"
}

# Amplify issues the certificate itself once the two CNAMEs from the outputs are in Cloudflare.
# No waiting here: the records can only be added after this exists.
resource "aws_amplify_domain_association" "web" {
  app_id                = aws_amplify_app.web.id
  domain_name           = var.domain
  wait_for_verification = false

  certificate_settings {
    type = "AMPLIFY_MANAGED"
  }

  sub_domain {
    branch_name = aws_amplify_branch.live.branch_name
    prefix      = "app"
  }
}

# --- github-frontend-deploy: uploads a build to the `live` branch, and nothing else ---

data "aws_iam_policy_document" "github_frontend_deploy_trust" {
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
      # Any branch of the studio repo: a feature branch is deployed by hand (Run workflow), which
      # only people with write access to the repo can do. Another repo, or a fork, never matches.
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["repo:${var.github_owner}/${var.github_frontend_repo}:ref:refs/heads/*"]
    }
  }
}

resource "aws_iam_role" "github_frontend_deploy" {
  name               = "github-frontend-deploy"
  assume_role_policy = data.aws_iam_policy_document.github_frontend_deploy_trust.json
}

data "aws_iam_policy_document" "github_frontend_deploy" {
  statement {
    # Create a deployment, start it, and wait for it: only on this app's `live` branch.
    actions   = ["amplify:CreateDeployment", "amplify:StartDeployment", "amplify:GetJob"]
    # CreateDeployment is checked against <branch>/deployments/*, not the branch itself.
    resources = [
      aws_amplify_branch.live.arn,
      "${aws_amplify_branch.live.arn}/jobs/*",
      "${aws_amplify_branch.live.arn}/deployments/*",
    ]
  }
}

resource "aws_iam_role_policy" "github_frontend_deploy" {
  role   = aws_iam_role.github_frontend_deploy.id
  policy = data.aws_iam_policy_document.github_frontend_deploy.json
}
