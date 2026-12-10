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
}

data "aws_autoscaling_group" "search_before_start" {
  count = local.split_search_start_requested ? 1 : 0
  name  = "bidflow-verification-search-split"

  lifecycle {
    postcondition {
      condition = length(self.target_group_arns) == 1 && alltrue([
        for arn in self.target_group_arns : can(regex(
          "^arn:aws:elasticloadbalancing:${var.region}:${var.expected_account_id}:targetgroup/bidflow-verification-search-int/[0-9a-f]{16}$", arn
        ))
      ])
      error_message = "Prepare Search first: its existing ASG must already be attached only to its approved private target group."
    }
    postcondition {
      condition = [
        for tag in self.tag : tag.value if tag.key == "bidflow-image-digest"
      ] == [split("@", local.split_private_images.search)[1]]
      error_message = "Stop and prepare the reviewed Search digest before starting; the existing ASG digest marker must match."
    }
  }
}
