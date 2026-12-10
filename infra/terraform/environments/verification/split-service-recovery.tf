variable "split_service_recovery" {
  description = "One approved Auction or Catalog image recovery after retirement. Keep the original cutover inputs unchanged."
  type = object({
    service              = string
    image                = string
    held                 = bool
    release_fingerprint  = string
    compatibility_sha256 = string
    phase                = string
    catalog_writes_held  = bool
  })
  default = null
}

locals {
  split_recovery_valid = try(
    local.split_transaction_start_requested &&
    contains(["auction", "catalog"], var.split_service_recovery.service) &&
    var.split_service_recovery.release_fingerprint == local.split_release_fingerprint &&
    var.split_service_recovery.phase == "RETIRED" && var.split_service_recovery.catalog_writes_held &&
    var.split_service_recovery.held != null &&
    can(regex("^[0-9a-f]{64}$", var.split_service_recovery.compatibility_sha256)) &&
    split("@", var.split_service_recovery.image)[0] == (
      var.split_service_recovery.service == "auction" ? local.application_repository_uri : local.split_image_repository_uris.catalog
    ) &&
    can(regex("^[^@]+@sha256:[0-9a-f]{64}$", var.split_service_recovery.image)),
    false,
  )
  split_recovery_service = local.split_recovery_valid ? var.split_service_recovery.service : null
  split_recovery_held    = local.split_recovery_valid ? var.split_service_recovery.held : false
  split_effective_images = local.split_recovery_valid ? merge(
    local.split_private_images, { (local.split_recovery_service) = var.split_service_recovery.image }
  ) : local.split_private_images
  split_public_readiness_fingerprint = local.split_recovery_service == "auction" && local.split_effective_images.auction != local.split_private_images.auction ? sha256(jsonencode({
    release = local.split_release_fingerprint
    auction = local.split_effective_images.auction
  })) : local.split_release_fingerprint
}

data "aws_instances" "split_recovery_service" {
  count = local.split_recovery_held ? 1 : 0

  instance_tags        = { "aws:autoscaling:groupName" = "${local.verification_name}-${local.split_recovery_service}-split" }
  instance_state_names = ["pending", "running", "shutting-down", "stopping", "stopped"]
}

output "split_public_readiness_fingerprint" {
  description = "Release identity to use for public health evidence; changes when the recovered Auction image changes."
  value       = local.split_public_readiness_fingerprint
}
