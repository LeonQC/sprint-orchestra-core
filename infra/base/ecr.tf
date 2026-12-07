# Our three images. The tag is always a git commit sha, so a tag never changes once pushed.
resource "aws_ecr_repository" "app" {
  for_each             = toset(["jira-backend", "ai-service", "vectorization-service"])
  name                 = each.key
  image_tag_mutability = "IMMUTABLE"
  force_delete         = true # destroying the base stack is only for removing everything

  image_scanning_configuration {
    scan_on_push = true
  }
}

resource "aws_ecr_lifecycle_policy" "app" {
  for_each   = aws_ecr_repository.app
  repository = each.value.name
  policy = jsonencode({
    rules = [{
      rulePriority = 1
      # Each deploy stores 3 entries per image (an index, the image, a build attestation) and ECR
      # counts each one, so 15 keeps the last 5 deploys whole.
      description  = "Keep the 15 newest images (the last 5 deploys)"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 15 }
      action       = { type = "expire" }
    }]
  })
}

# Third-party images (Kafka, LiteLLM, Prometheus, ...) through ECR: ECR fetches each one from Docker
# Hub or ghcr.io once and serves it from then on. Every Fargate pod start pulls its image again, and
# Docker Hub limits anonymous pulls per IP, which a day of restarts behind one NAT IP can hit.
#
# Both upstreams need a login stored in a secret whose name starts with ecr-pullthroughcache/.
# Terraform creates the empty secrets; put the values in once (infra/README.md, step 3).
resource "aws_secretsmanager_secret" "pull_through" {
  for_each                = toset(["docker-hub", "ghcr"])
  name                    = "ecr-pullthroughcache/${each.key}"
  recovery_window_in_days = 7
}

resource "aws_ecr_pull_through_cache_rule" "docker_hub" {
  ecr_repository_prefix = "docker-hub"
  upstream_registry_url = "registry-1.docker.io"
  credential_arn        = aws_secretsmanager_secret.pull_through["docker-hub"].arn
}

resource "aws_ecr_pull_through_cache_rule" "ghcr" {
  ecr_repository_prefix = "ghcr"
  upstream_registry_url = "ghcr.io"
  credential_arn        = aws_secretsmanager_secret.pull_through["ghcr"].arn
}
