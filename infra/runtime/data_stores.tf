# --- RDS PostgreSQL: business data (pocdb.public), chunks and vectors (pocdb.rag), LiteLLM, Phoenix ---

resource "aws_db_subnet_group" "main" {
  name       = "orchestra"
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "main" {
  identifier     = "orchestra"
  engine         = "postgres"
  engine_version = "15" # newest 15.x (15.19 on 2026-11-24) ships pgvector 0.8.2, which has HNSW
  instance_class = "db.t4g.micro"

  allocated_storage = 20
  storage_type      = "gp3"

  # Empty on the very first `up`; after that, the newest snapshot (passed in by up.sh), which already
  # holds every database, role and row.
  snapshot_identifier = var.rds_snapshot_id == "" ? null : var.rds_snapshot_id

  # Only used for the one-time setup (scripts/aws/db_setup.sh). RDS keeps its password in its own
  # Secrets Manager secret, so the password is never in Terraform's state. The services log in as
  # their own roles, whose passwords are in orchestra/app.
  username                    = "orchestra_admin"
  manage_master_user_password = true

  db_subnet_group_name   = aws_db_subnet_group.main.name
  vpc_security_group_ids = [aws_security_group.rds.id]
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period = 1
  apply_immediately       = true
  deletion_protection     = false

  # `down` destroys the instance; this snapshot is what the next `up` restores.
  skip_final_snapshot       = false
  final_snapshot_identifier = "orchestra-final-${formatdate("YYYYMMDD-hhmmss", timestamp())}"

  lifecycle {
    # timestamp() changes on every plan; without this every plan would want to replace the database.
    ignore_changes = [final_snapshot_identifier, snapshot_identifier]
  }
}

# --- Amazon OpenSearch: the keyword half of hybrid search, rebuilt from Postgres after each `up` ---

resource "aws_opensearch_domain" "main" {
  domain_name    = "orchestra"
  engine_version = "OpenSearch_2.19" # locally opensearchproject/opensearch:2.19.6

  cluster_config {
    instance_type  = "t3.small.search"
    instance_count = 1
  }

  ebs_options {
    ebs_enabled = true
    volume_size = 10
    volume_type = "gp3"
  }

  vpc_options {
    subnet_ids         = [aws_subnet.private[0].id] # one node = one subnet
    security_group_ids = [aws_security_group.opensearch.id]
  }

  domain_endpoint_options {
    enforce_https       = true
    tls_security_policy = "Policy-Min-TLS-1-2-2019-07"
  }

  # The services don't sign their requests, so the policy allows anyone who can reach the domain;
  # only the pods' security group can (security_groups.tf).
  access_policies = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { AWS = "*" }
      Action    = "es:ESHttp*"
      Resource  = "arn:aws:es:us-east-1:${local.account_id}:domain/orchestra/*"
    }]
  })
}

# --- ElastiCache for Valkey: Ask AI cache, per-user AI limits, sessions, LiteLLM's response cache ---

resource "aws_elasticache_subnet_group" "main" {
  name       = "orchestra"
  subnet_ids = aws_subnet.private[*].id
}

# Node-based, one node, cluster mode off. Serverless is always cluster mode, where multi-key commands
# across slots fail (CROSSSLOT); the local stack was tested as one node without cluster mode.
resource "aws_elasticache_replication_group" "cache" {
  replication_group_id       = "orchestra"
  description                = "Ask AI cache, per-user AI limits, sessions"
  engine                     = "valkey"
  engine_version             = "9.0" # node-based Valkey 9.0, as tested locally (valkey-bundle 9.0)
  node_type                  = "cache.t4g.small"
  num_cache_clusters         = 1
  automatic_failover_enabled = false
  subnet_group_name          = aws_elasticache_subnet_group.main.name
  security_group_ids         = [aws_security_group.cache.id]
  parameter_group_name       = aws_elasticache_parameter_group.cache.name
  apply_immediately          = true
  transit_encryption_enabled = true # clients connect with TLS (rediss://)
  at_rest_encryption_enabled = true
}

# Vector search (the Ask AI semantic cache's FT.CREATE) is refused on a t4g node until this much
# memory is held back: "please configure memory reserve to 50% on a micro instance or 30% on a small".
resource "aws_elasticache_parameter_group" "cache" {
  name   = "orchestra-valkey9"
  family = "valkey9"
  parameter {
    name  = "reserved-memory-percent"
    value = "30"
  }
}
