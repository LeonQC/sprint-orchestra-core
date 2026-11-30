# Each data store lets in only the pods. All Fargate pods share the EKS cluster security group, so
# "from the pods" = "from that group". The ALB's group and its rule into the pods are made by the
# Load Balancer Controller from the Ingress, not here.

locals {
  pods_sg = aws_eks_cluster.main.vpc_config[0].cluster_security_group_id
}

resource "aws_security_group" "rds" {
  name   = "orchestra-rds"
  vpc_id = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "rds_from_pods" {
  security_group_id            = aws_security_group.rds.id
  referenced_security_group_id = local.pods_sg
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_security_group" "cache" {
  name   = "orchestra-cache"
  vpc_id = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "cache_from_pods" {
  security_group_id            = aws_security_group.cache.id
  referenced_security_group_id = local.pods_sg
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
}

resource "aws_security_group" "opensearch" {
  name   = "orchestra-opensearch"
  vpc_id = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "opensearch_from_pods" {
  security_group_id            = aws_security_group.opensearch.id
  referenced_security_group_id = local.pods_sg
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
}
