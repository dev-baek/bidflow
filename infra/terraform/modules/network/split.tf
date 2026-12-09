variable "enable_split_network" {
  description = "Prepares private security groups for the split runtimes without changing legacy rules."
  type        = bool
  default     = false
}

locals {
  split_service_ports = { auction = 8080, catalog = 8082, search = 8080 }
  split_callers       = toset(["auction", "catalog"])
  split_connections = var.enable_split_network ? merge(
    { for service in local.split_callers : "${service}-alb" => { from = service, to = "alb", port = 443 } },
    { for service, port in local.split_service_ports : "alb-${service}" => { from = "alb", to = service, port = port } },
    {
      auction-postgres  = { from = "auction", to = "postgres", port = 5432 }
      catalog-postgres  = { from = "catalog", to = "postgres", port = 5432 }
      auction-redis     = { from = "auction", to = "redis", port = 6379 }
      auction-kafka     = { from = "auction", to = "kafka", port = 9098 }
      catalog-kafka     = { from = "catalog", to = "kafka", port = 9098 }
      search-kafka      = { from = "search", to = "kafka", port = 9098 }
      search-opensearch = { from = "search", to = "opensearch", port = 443 }
    },
  ) : {}
  split_security_group_ids = { for name, group in aws_security_group.split : name => group.id }
  split_destination_ids = merge(local.split_security_group_ids, {
    postgres   = aws_security_group.postgres.id
    redis      = aws_security_group.redis.id
    kafka      = aws_security_group.kafka.id
    opensearch = aws_security_group.opensearch.id
  })
}

resource "aws_security_group" "split" {
  for_each = var.enable_split_network ? toset(concat(["alb"], keys(local.split_service_ports))) : toset([])

  name        = "bidflow-verification-${each.key}-split"
  description = "Private split ${each.key} network boundary."
  vpc_id      = aws_vpc.this.id
}

resource "aws_vpc_security_group_ingress_rule" "split" {
  for_each = local.split_connections

  security_group_id            = local.split_destination_ids[each.value.to]
  referenced_security_group_id = local.split_security_group_ids[each.value.from]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_egress_rule" "split" {
  for_each = local.split_connections

  security_group_id            = local.split_security_group_ids[each.value.from]
  referenced_security_group_id = local.split_destination_ids[each.value.to]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_egress_rule" "split_bootstrap_https" {
  for_each = var.enable_split_network ? local.split_service_ports : {}

  security_group_id = local.split_security_group_ids[each.key]
  description       = "AWS HTTPS endpoints through the existing private subnet routing."
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

output "split_security_group_ids" {
  value = local.split_security_group_ids
}
