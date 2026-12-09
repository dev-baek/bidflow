variable "registration" {
  description = "Approved private zone and held ASG names. Null keeps the listener detached."
  type = object({
    vpc_id         = string
    hosted_zone_id = string
    asg_names      = map(string)
  })
  default = null

  validation {
    condition = var.registration == null ? true : try(
      var.routing != null &&
      can(regex("^vpc-[0-9a-f]+$", var.registration.vpc_id)) &&
      can(regex("^Z[A-Z0-9]+$", var.registration.hosted_zone_id)) &&
      toset(keys(var.registration.asg_names)) == toset(["auction", "catalog", "search"]) &&
      alltrue([for service, name in var.registration.asg_names :
        name == "bidflow-verification-${service}-split"
      ]),
      false,
    )
    error_message = "Private registration requires routing, the approved hosted zone and the matching three split ASGs."
  }
}

data "aws_route53_zone" "approved" {
  count        = var.registration == null || var.routing == null ? 0 : 1
  name         = var.routing.dns_suffix
  private_zone = true
  vpc_id       = var.registration.vpc_id

  lifecycle {
    postcondition {
      condition     = self.zone_id == var.registration.hosted_zone_id
      error_message = "The private hosted zone associated with the verification VPC must match the approved hosted zone ID."
    }
  }
}

resource "aws_autoscaling_attachment" "service" {
  for_each = var.registration == null ? {} : local.hosts

  autoscaling_group_name = var.registration.asg_names[each.key]
  lb_target_group_arn    = var.routing.targets[each.key]

  # Attach only after the listener has associated each target group with the ALB.
  depends_on = [aws_lb_listener_rule.route]
}

resource "aws_route53_record" "service" {
  for_each = var.registration == null ? {} : local.hosts

  zone_id         = data.aws_route53_zone.approved[0].zone_id
  name            = each.value
  type            = "A"
  allow_overwrite = false

  alias {
    name                   = aws_lb.internal[0].dns_name
    zone_id                = aws_lb.internal[0].zone_id
    evaluate_target_health = false
  }

  depends_on = [aws_autoscaling_attachment.service]
}
