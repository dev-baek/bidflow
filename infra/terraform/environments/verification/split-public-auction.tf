variable "prepare_split_public_auction" {
  description = "Prepare a zero-weight public target for an already configured split release. It cannot direct public traffic."
  type        = bool
  default     = false
  nullable    = false

  validation {
    condition     = !var.prepare_split_public_auction || local.split_private_enabled
    error_message = "Public target preparation requires the held split deployment and internal path protection."
  }
}

locals {
  prepare_split_public_auction = var.prepare_split_public_auction && local.split_private_enabled
}

variable "register_split_public_auction" {
  description = "Attach an already started split Auction ASG to its zero-weight public readiness target."
  type        = bool
  default     = false
  nullable    = false

  validation {
    condition     = !var.register_split_public_auction || (local.prepare_split_public_auction && local.split_transaction_start_requested)
    error_message = "Public readiness registration requires the zero-weight public target and an approved private Auction start."
  }
}

locals {
  register_split_public_auction = var.register_split_public_auction && local.prepare_split_public_auction && local.split_transaction_start_requested
}

resource "aws_autoscaling_attachment" "split_public_auction" {
  count = local.register_split_public_auction ? 1 : 0

  autoscaling_group_name = module.split_runtime[0].prepared_services["auction"].asg_name
  lb_target_group_arn    = module.application_edge.split_public_auction_target_group_arn

  # The target must already be associated with the zero-weight listener before ASG registration.
  depends_on = [module.application_edge, module.network, module.private_edge]
}

output "split_public_auction_target_group_arn" {
  description = "The public Auction target group prepared at weight zero."
  value       = module.application_edge.split_public_auction_target_group_arn
}
