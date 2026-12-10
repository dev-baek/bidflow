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

output "split_public_auction_target_group_arn" {
  description = "The detached public Auction target group prepared at weight zero."
  value       = module.application_edge.split_public_auction_target_group_arn
}
