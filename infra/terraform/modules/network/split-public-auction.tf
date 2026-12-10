variable "enable_split_public_auction" {
  description = "Allow the public ALB to reach only the split Auction instance port."
  type        = bool
  default     = false
  nullable    = false

  validation {
    condition     = !var.enable_split_public_auction || var.enable_split_network
    error_message = "The public Auction path needs the private split network."
  }
}

resource "aws_vpc_security_group_ingress_rule" "auction_from_public_alb" {
  count                        = var.enable_split_public_auction && var.enable_split_network ? 1 : 0
  security_group_id            = aws_security_group.split["auction"].id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = local.split_service_ports.auction
  to_port                      = local.split_service_ports.auction
}

resource "aws_vpc_security_group_egress_rule" "public_alb_to_auction" {
  count                        = var.enable_split_public_auction && var.enable_split_network ? 1 : 0
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.split["auction"].id
  ip_protocol                  = "tcp"
  from_port                    = local.split_service_ports.auction
  to_port                      = local.split_service_ports.auction
}
