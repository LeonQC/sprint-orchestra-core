# Two public and two private subnets in two AZs. What makes a subnet public or private is only its
# route table: public sends 0.0.0.0/0 to the internet gateway, private sends it to the NAT gateway.

resource "aws_vpc" "main" {
  cidr_block           = "10.0.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true # needed for the interface endpoints' private DNS
  tags                 = { Name = "orchestra" }
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
}

resource "aws_subnet" "public" {
  count                = 2
  vpc_id               = aws_vpc.main.id
  cidr_block           = "10.0.${count.index + 1}.0/24" # 10.0.1.0/24, 10.0.2.0/24
  availability_zone_id = local.az_ids[count.index]
  tags = {
    Name                     = "orchestra-public-${count.index}"
    "kubernetes.io/role/elb" = "1" # the Load Balancer Controller puts the internet-facing ALB here
  }
}

resource "aws_subnet" "private" {
  count                = 2
  vpc_id               = aws_vpc.main.id
  cidr_block           = "10.0.${count.index + 11}.0/24" # 10.0.11.0/24, 10.0.12.0/24
  availability_zone_id = local.az_ids[count.index]
  tags = {
    Name                              = "orchestra-private-${count.index}"
    "kubernetes.io/role/internal-elb" = "1"
  }
}

# One NAT gateway, not one per AZ, to save money: if its AZ goes down, pods lose outbound access.
resource "aws_eip" "nat" {
  domain = "vpc"
}

resource "aws_nat_gateway" "main" {
  allocation_id = aws_eip.nat.id
  subnet_id     = aws_subnet.public[0].id
  depends_on    = [aws_internet_gateway.main]
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }
}

resource "aws_route_table" "private" {
  vpc_id = aws_vpc.main.id
  route {
    cidr_block     = "0.0.0.0/0"
    nat_gateway_id = aws_nat_gateway.main.id
  }
}

resource "aws_route_table_association" "public" {
  count          = 2
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

resource "aws_route_table_association" "private" {
  count          = 2
  subnet_id      = aws_subnet.private[count.index].id
  route_table_id = aws_route_table.private.id
}

# --- VPC endpoints ---

# Gateway endpoint: one more route in the private route table, so S3 traffic (attachments and the
# image layers behind every ECR pull) skips the NAT gateway and its per-GB charge. Free.
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.us-east-1.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.private.id]
}

# Interface endpoints: a network interface with a private IP in each private subnet. With private
# DNS on, the normal ECR names resolve to those IPs inside the VPC, so no config changes.
resource "aws_security_group" "endpoints" {
  name   = "orchestra-endpoints"
  vpc_id = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "endpoints_https" {
  security_group_id = aws_security_group.endpoints.id
  cidr_ipv4         = aws_vpc.main.cidr_block
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_endpoint" "ecr" {
  for_each            = toset(["ecr.api", "ecr.dkr"])
  vpc_id              = aws_vpc.main.id
  service_name        = "com.amazonaws.us-east-1.${each.key}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = aws_subnet.private[*].id
  security_group_ids  = [aws_security_group.endpoints.id]
  private_dns_enabled = true
}

# No NACL resource: every VPC has a default NACL that allows everything. Security groups filter.
