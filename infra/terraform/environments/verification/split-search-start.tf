variable "start_split_search" {
  description = "Explicitly request one private Search instance after the held release is prepared and reviewed."
  type        = bool
  default     = false
  nullable    = false

  validation {
    condition     = !var.start_split_search || local.split_search_start_prerequisites
    error_message = "Starting private Search requires the held split release, its activation review, and NAT for the existing private boot path."
  }
}

locals {
  split_search_start_prerequisites = local.split_private_enabled && var.split_activation_review != null && var.enable_nat_gateway
  split_search_start_requested     = var.start_split_search && local.split_search_start_prerequisites
  split_configured_services = toset(
    local.split_transaction_start_requested ? ["auction", "catalog", "search"] :
    local.split_search_start_requested ? ["search"] : []
  )
  split_started_services = setsubtract(local.split_configured_services, local.split_recovery_held ? [local.split_recovery_service] : [])
}

data "aws_autoscaling_group" "before_split_start" {
  for_each = local.split_configured_services
  name     = "bidflow-verification-${each.key}-split"

  lifecycle {
    postcondition {
      condition = (
        length([for arn in self.target_group_arns : arn if can(regex(
          "^arn:aws:elasticloadbalancing:${var.region}:${var.expected_account_id}:targetgroup/bidflow-verification-${each.key}-int/[0-9a-f]{16}$", arn
        ))]) == 1 &&
        (
          length(self.target_group_arns) == 1 ||
          (each.key == "auction" && local.prepare_split_public_auction && length(self.target_group_arns) == 2 &&
            length([for arn in self.target_group_arns : arn if can(regex(
              "^arn:aws:elasticloadbalancing:${var.region}:${var.expected_account_id}:targetgroup/bidflow-verification-auction-pub/[0-9a-f]{16}$", arn
          ))]) == 1)
        )
      )
      error_message = "Split ASGs must keep their own private target; only Auction may additionally use its prepared public target."
    }
    postcondition {
      condition = (
        [for tag in self.tag : tag.value if tag.key == "bidflow-image-digest"] == [split("@", local.split_effective_images[each.key])[1]] ||
        (local.split_recovery_held && each.key == local.split_recovery_service &&
        self.desired_capacity == 0 && self.max_size == 0 && try(length(data.aws_instances.split_recovery_service[0].ids) == 0, false))
      )
      error_message = "The digest must already match when starting. Recovery may replace it only after the selected group is held and all its instances have terminated."
    }
    postcondition {
      condition     = each.key != "search" || !local.split_transaction_start_requested || self.desired_capacity == 1
      error_message = "Start private Search separately before requesting Auction and Catalog."
    }
    postcondition {
      condition = (
        each.key != "auction" || !local.register_split_public_auction || self.desired_capacity == 1 ||
        (local.split_recovery_service == "auction" && length(self.target_group_arns) == 2)
      )
      error_message = "Start split Auction in a separate private step before registering its public readiness target."
    }
  }
}
