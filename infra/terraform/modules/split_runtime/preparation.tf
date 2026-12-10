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

locals {
  prepared_services = var.placement == null ? toset([]) : toset(keys(var.services))
  readiness_path    = "/actuator/health/readiness"
}

resource "aws_autoscaling_group" "service" {
  for_each            = local.prepared_services
  name                = "bidflow-verification-${each.key}-split"
  vpc_zone_identifier = var.placement.subnet_ids
  min_size            = 0
  max_size            = 0
  desired_capacity    = 0
  health_check_type   = "EC2"

  launch_template {
    id      = aws_launch_template.service[each.key].id
    version = tostring(aws_launch_template.service[each.key].latest_version)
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
  description = "Held ASG names paired with target groups for later internal listener association and attachment."
  value = { for name, group in aws_autoscaling_group.service : name => {
    asg_name         = group.name
    target_group_arn = aws_lb_target_group.service[name].arn
    desired_capacity = group.desired_capacity
  } }
}
