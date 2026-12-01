# Read by scripts/aws/up.sh and cluster_addons.sh.

output "vpc_id" {
  value = aws_vpc.main.id
}

output "rds_host" {
  value = aws_db_instance.main.address
}

# The RDS-managed secret with orchestra_admin's password (scripts/aws/db_setup.sh).
output "rds_master_secret_arn" {
  value = aws_db_instance.main.master_user_secret[0].secret_arn
}

output "redis_host" {
  value = aws_elasticache_replication_group.cache.primary_endpoint_address
}

output "opensearch_endpoint" {
  value = aws_opensearch_domain.main.endpoint
}

output "waf_acl_arn" {
  value = aws_wafv2_web_acl.api.arn
}

output "lbc_role_arn" {
  value = aws_iam_role.irsa["orchestra-lb-controller"].arn
}

output "eso_role_arn" {
  value = aws_iam_role.irsa["orchestra-external-secrets"].arn
}
