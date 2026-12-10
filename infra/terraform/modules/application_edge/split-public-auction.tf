variable "prepare_split_public_target" {
  description = "Associate the split Auction target with weight zero for later readiness checks."
  type        = bool
  default     = false
  nullable    = false

  validation {
    condition     = !var.prepare_split_public_target || var.deny_internal_paths
    error_message = "Preparing the split public target requires blocking public internal paths."
  }
}

variable "split_public_cutover_ready" {
  description = "Switch public traffic only after the caller has verified readiness."
  type        = bool
  default     = false
  nullable    = false
}

resource "aws_lb_target_group" "split_public_auction" {
  count       = var.prepare_split_public_target ? 1 : 0
  name        = "${var.name}-auction-pub"
  port        = 8080
  protocol    = "HTTP"
  target_type = "instance"
  vpc_id      = var.vpc_id

  health_check {
    enabled             = true
    healthy_threshold   = 2
    unhealthy_threshold = 2
    interval            = 15
    timeout             = 5
    matcher             = "200"
    path                = "/actuator/health/readiness"
    protocol            = "HTTP"
  }
}

output "split_public_auction_target_group_arn" {
  value = one(aws_lb_target_group.split_public_auction[*].arn)
}
