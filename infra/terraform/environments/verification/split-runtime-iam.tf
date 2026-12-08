locals {
  split_runtime_dependencies_enabled = (
    var.enable_split_image_repositories && var.enable_managed_kafka &&
    var.enable_managed_search && var.enable_managed_redis && local.listing_images_enabled
  )
}

variable "split_runtime_secret_arns" {
  description = "Exact secret ARNs for auction-runtime, auction-database, catalog-runtime and catalog-database. Null leaves split IAM disabled."
  type        = map(string)
  default     = null

  validation {
    condition = var.split_runtime_secret_arns == null ? true : (
      local.split_runtime_dependencies_enabled &&
      toset(keys(var.split_runtime_secret_arns)) == toset(["auction-runtime", "auction-database", "catalog-runtime", "catalog-database"]) &&
      alltrue([for name, arn in var.split_runtime_secret_arns :
        can(regex("^arn:aws:secretsmanager:${var.region}:${var.expected_account_id}:secret:${local.verification_name}/${name}-[A-Za-z0-9]{6}$", arn))
      ])
    )
    error_message = "Split IAM requires the four service-specific verification Secret ARNs and the enabled ECR, MSK, OpenSearch, Redis and image dependencies."
  }
}

output "split_runtime_instance_profile_names" {
  description = "Prepared EC2 instance profiles for Auction, Catalog and Search. Does not activate runtimes."
  value       = module.iam.split_runtime_instance_profile_names
}
