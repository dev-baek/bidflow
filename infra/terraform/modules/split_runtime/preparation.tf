variable "placement" {
  description = "VPC and two private application subnets for held ASGs and their future internal targets."
  type = object({
    vpc_id     = string
    subnet_ids = set(string)
  })
  default = null

  validation {
    condition = var.placement == null ? true : (
      can(regex("^vpc-[0-9a-f]+$", var.placement.vpc_id)) &&
      try(length(var.placement.subnet_ids) == 2 && alltrue([
        for id in var.placement.subnet_ids : can(regex("^subnet-[0-9a-f]+$", id))
      ]), false)
    )
    error_message = "Split preparation requires a VPC and two distinct private application subnet IDs."
  }
}

variable "started_services" {
  description = "Explicitly selected services, each limited to one private instance."
  type        = set(string)
  default     = []
  nullable    = false

  validation {
    condition     = alltrue([for service in var.started_services : contains(keys(var.services), service)]) && (length(var.started_services) == 0 || var.placement != null)
    error_message = "Only prepared private services can start."
  }
}

locals {
  prepared_services = var.placement == null ? toset([]) : toset(keys(var.services))
  readiness_path    = "/actuator/health/readiness"
  desired_capacity  = { for service in local.prepared_services : service => contains(var.started_services, service) ? 1 : 0 }
}

resource "aws_autoscaling_group" "service" {
  for_each            = local.prepared_services
  name                = "bidflow-verification-${each.key}-split"
  vpc_zone_identifier = var.placement.subnet_ids
  min_size            = 0
  max_size            = local.desired_capacity[each.key]
  desired_capacity    = local.desired_capacity[each.key]
  health_check_type   = "EC2"

  launch_template {
    id      = aws_launch_template.service[each.key].id
    version = tostring(aws_launch_template.service[each.key].latest_version)
  }

  tag {
    key                 = "bidflow-image-digest"
    value               = try(split("@", var.services[each.key].image)[1], "")
    propagate_at_launch = false
  }
}

resource "aws_lb_target_group" "service" {
  for_each    = local.prepared_services
  name        = "bidflow-verification-${each.key}-int"
  target_type = "instance"
  protocol    = "HTTP"
  port        = local.service_ports[each.key]
  vpc_id      = var.placement.vpc_id

  health_check {
    port                = "traffic-port"
    protocol            = "HTTP"
    path                = local.readiness_path
    matcher             = "200"
    healthy_threshold   = 2
    unhealthy_threshold = 2
    interval            = 15
    timeout             = 5
  }
}

output "prepared_services" {
  description = "ASG names paired with private target groups and their requested capacity."
  value = { for name, group in aws_autoscaling_group.service : name => {
    asg_name         = group.name
    target_group_arn = aws_lb_target_group.service[name].arn
    desired_capacity = group.desired_capacity
    image_digest     = one([for tag in group.tag : tag.value if tag.key == "bidflow-image-digest"])
  } }
}
