variable "split_transaction_start_snapshot" {
  description = "Opt-in sanitized JSON from the PAUSED legacy drain review, bound to the current split release. Null keeps Auction and Catalog held."
  type        = string
  default     = null

}

locals {
  legacy_auction_asg = "${local.verification_name}-application"
  cutover_snapshot   = try(jsondecode(var.split_transaction_start_snapshot), null)
  split_transaction_start_requested = try(
    local.split_search_start_requested && !var.enable_application_runtime &&
    local.cutover_snapshot.releaseFingerprint == local.split_release_fingerprint &&
    local.cutover_snapshot.database.database == "bidflow" &&
    local.cutover_snapshot.database.phase == "PAUSED" &&
    local.cutover_snapshot.database.pendingOutbox == 0 &&
    local.cutover_snapshot.database.pendingLegacyListing == 0 &&
    local.cutover_snapshot.legacyRuntime.asgName == local.legacy_auction_asg &&
    local.cutover_snapshot.legacyRuntime.desiredCapacity == 0 &&
    local.cutover_snapshot.legacyRuntime.maxSize == 0 &&
    local.cutover_snapshot.legacyRuntime.instances == 0 &&
    alltrue([
      for group in ["bid-settlement", "realtime-projection", "auction-finalization", "auction-notifications", "search-projection"] :
      local.cutover_snapshot.groups[group].members == 0 && local.cutover_snapshot.groups[group].lag == 0
    ]),
    false,
  )
}

data "aws_autoscaling_groups" "legacy_before_split_start" {
  count = local.split_transaction_start_requested ? 1 : 0
  names = [local.legacy_auction_asg]

  lifecycle {
    postcondition {
      condition     = length(self.arns) == 0
      error_message = "Stop and remove the legacy Auction ASG in a separate reviewed step before starting split services."
    }
  }
}

data "aws_instances" "legacy_before_split_start" {
  count = local.split_transaction_start_requested ? 1 : 0

  instance_tags        = { "aws:autoscaling:groupName" = local.legacy_auction_asg }
  instance_state_names = ["pending", "running", "shutting-down", "stopping", "stopped"]

  lifecycle {
    postcondition {
      condition     = length(self.ids) == 0
      error_message = "All instances tagged for the legacy Auction ASG must be terminated before starting split services."
    }
  }
}
