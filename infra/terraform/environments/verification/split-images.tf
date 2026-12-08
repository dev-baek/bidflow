locals {
  split_image_repository_names = {
    catalog = "${local.verification_name}-catalog"
    search  = "${local.verification_name}-search"
  }
  split_image_repository_uris = {
    for service, name in local.split_image_repository_names :
    service => "${var.expected_account_id}.dkr.ecr.${var.region}.amazonaws.com/${name}"
  }
}

variable "enable_split_image_repositories" {
  description = "Opt in to the Catalog and Search repositories; does not activate any runtime."
  type        = bool
  default     = false
  nullable    = false
}

variable "split_service_images" {
  description = "Optional Catalog and Search image URIs, each pinned to its own approved ECR repository and sha256 digest."
  type        = map(string)
  default     = {}
  nullable    = false

  validation {
    condition = length(var.split_service_images) == 0 || (
      var.enable_split_image_repositories && alltrue([
        for service, image in var.split_service_images :
        try(split("@", image)[0] == local.split_image_repository_uris[service], false) &&
        can(regex("^[^@]+@sha256:[0-9a-f]{64}$", image))
      ])
    )
    error_message = "Catalog and Search images require enabled split repositories and their own approved ECR URI with a sha256 digest."
  }
}

resource "aws_ecr_repository" "split_service" {
  for_each = var.enable_split_image_repositories ? local.split_image_repository_names : {}

  name                 = each.value
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "AES256"
  }

  depends_on = [terraform_data.verification_guard]
}

output "split_ecr_repository_urls" {
  description = "Private repository URLs for Catalog and Search; empty while their repositories are disabled."
  value       = { for service, repository in aws_ecr_repository.split_service : service => repository.repository_url }
}
