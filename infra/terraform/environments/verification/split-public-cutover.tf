variable "split_public_cutover_snapshot" {
  description = "Explicit public cutover request: sanitized readiness JSON collected after zero-weight registration. Null selects legacy forwarding."
  type        = string
  default     = null
}

data "aws_instances" "split_auction_before_public_cutover" {
  count = var.split_public_cutover_snapshot != null && local.register_split_public_auction ? 1 : 0

  instance_tags        = { "aws:autoscaling:groupName" = "${local.verification_name}-auction-split" }
  instance_state_names = ["pending", "running", "shutting-down", "stopping", "stopped"]
}

resource "terraform_data" "public_auction_cutover_guard" {
  count = var.split_public_cutover_snapshot == null ? 0 : 1

  lifecycle {
    precondition {
      condition     = local.public_auction_cutover_ready == true
      error_message = "Public cutover requires already registered split Auction with fresh, matching healthy-target evidence."
    }
  }
}

locals {
  public_auction_snapshot = try(jsondecode(var.split_public_cutover_snapshot), null)
  public_auction_instance = try(one(local.public_auction_snapshot.asg.Instances), null)
  public_auction_groups   = try(data.aws_autoscaling_group.before_split_start["auction"].target_group_arns, [])
  public_auction_arn_base = "arn:aws:elasticloadbalancing:${var.region}:${var.expected_account_id}:targetgroup/${local.verification_name}-auction"

  public_auction_cutover_ready = var.split_public_cutover_snapshot == null ? null : try(
    local.register_split_public_auction &&
    contains(local.split_started_services, "auction") &&
    local.public_auction_snapshot.releaseFingerprint == local.split_public_readiness_fingerprint &&
    can(regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$", local.public_auction_snapshot.observedAt)) &&
    timecmp(local.public_auction_snapshot.observedAt, plantimestamp()) <= 0 &&
    timecmp(timeadd(local.public_auction_snapshot.observedAt, "5m"), plantimestamp()) >= 0 &&
    can(regex("^${local.public_auction_arn_base}-pub/[0-9a-f]{16}$", local.public_auction_snapshot.publicTargetGroupArn)) &&
    can(regex("^${local.public_auction_arn_base}-int/[0-9a-f]{16}$", local.public_auction_snapshot.privateTargetGroupArn)) &&
    toset(local.public_auction_groups) == toset([local.public_auction_snapshot.privateTargetGroupArn, local.public_auction_snapshot.publicTargetGroupArn]) &&
    length(local.public_auction_snapshot.asg.TargetGroupARNs) == 2 &&
    toset(local.public_auction_snapshot.asg.TargetGroupARNs) == toset(local.public_auction_groups) &&
    local.public_auction_snapshot.asg.AutoScalingGroupName == "${local.verification_name}-auction-split" &&
    local.public_auction_snapshot.asg.DesiredCapacity == 1 && local.public_auction_snapshot.asg.MaxSize == 1 &&
    local.public_auction_instance.LifecycleState == "InService" && local.public_auction_instance.HealthStatus == "Healthy" &&
    can(regex("^i-[0-9a-f]{17}$", local.public_auction_instance.InstanceId)) &&
    toset(data.aws_instances.split_auction_before_public_cutover[0].ids) == toset([local.public_auction_instance.InstanceId]) &&
    alltrue([
      for targets in [local.public_auction_snapshot.publicTargets, local.public_auction_snapshot.privateTargets] : (
        length(targets) == 1 && targets[0].Target.Id == local.public_auction_instance.InstanceId &&
        targets[0].Target.Port == 8080 && targets[0].TargetHealth.State == "healthy" &&
        (can(targets[0].AdministrativeOverride) ? try(targets[0].AdministrativeOverride.State == "no_override", false) : true)
      )
    ]),
    false,
  )
}
