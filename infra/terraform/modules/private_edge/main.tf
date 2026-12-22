variable "account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "Private routing requires the approved verification account."
  }
}

variable "subnet_ids" {
  description = "Two private application subnets from the verification network."
  type        = set(string)
  validation {
    condition     = length(var.subnet_ids) == 2 && alltrue([for id in var.subnet_ids : can(regex("^subnet-[0-9a-f]+$", id))])
    error_message = "Private routing requires two distinct application subnet IDs."
  }
}

variable "alb_sg_id" {
  description = "The dedicated internal ALB security group."
  type        = string
  validation {
    condition     = can(regex("^sg-[0-9a-f]+$", var.alb_sg_id))
    error_message = "Private routing requires a dedicated security group ID."
  }
}

variable "routing" {
  type = object({
    dns_suffix      = string
    certificate_arn = string
    targets         = map(string)
  })
  default = null

  validation {
    condition = var.routing == null ? true : try(
      length(var.routing.dns_suffix) <= 120 &&
      can(regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$", var.routing.dns_suffix)) &&
      can(regex("^arn:aws:acm:ap-northeast-1:${var.account_id}:certificate/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", var.routing.certificate_arn)) &&
      toset(keys(var.routing.targets)) == toset(["auction", "catalog", "search"]) &&
      alltrue([for service, arn in var.routing.targets :
      can(regex("^arn:aws:elasticloadbalancing:ap-northeast-1:${var.account_id}:targetgroup/bidflow-verification-${service}-int/[0-9a-f]{16}$", arn))]),
      false,
    )
    error_message = "Private routes need a fixed DNS suffix, approved certificate and the three exact internal target group ARNs."
  }
}

locals {
  hosts = var.routing == null ? {} : {
    for service in ["auction", "catalog", "search"] : service => "${service}.${var.routing.dns_suffix}"
  }
  routes = {
    retirement      = { priority = 10, service = "auction", method = "GET", paths = ["/internal/v1/listing-cutover/retirement"] }
    catalog_write   = { priority = 20, service = "catalog", method = "POST", paths = ["/api/v1/uploads/presign", "/api/v1/listings"] }
    catalog_receipt = { priority = 21, service = "catalog", method = "GET", paths = ["/api/v1/me/listing-registration"] }
    catalog_images  = { priority = 22, service = "catalog", method = "GET", regex = "^/internal/v1/auctions/[0-9a-f-]{36}/images(/(thumbnail|[0-9a-f-]{36}))?$" }
    catalog_member_withdrawal = { priority = 23, service = "catalog", method = "POST", paths = [
      "/internal/v1/member-withdrawal/freeze", "/internal/v1/member-withdrawal/thaw"
    ] }
    catalog_product = { priority = 24, service = "catalog", method = "GET", regex = "^/internal/v1/auctions/[0-9a-f-]{36}/product$" }
    catalog_product_write = { priority = 25, service = "catalog", method = "POST", regex = "^/internal/v1/auctions/[0-9a-f-]{36}/(product-revisions|image-copies)$" }
    search          = { priority = 30, service = "search", method = "GET", paths = ["/api/v1/listings/search"] }
  }
}

resource "aws_lb" "internal" {
  count                      = var.routing == null ? 0 : 1
  name                       = "bidflow-verification-internal"
  internal                   = true
  load_balancer_type         = "application"
  security_groups            = [var.alb_sg_id]
  subnets                    = var.subnet_ids
  drop_invalid_header_fields = true

  depends_on = [data.aws_route53_zone.approved]
}

resource "aws_lb_listener" "internal" {
  count             = var.routing == null ? 0 : 1
  load_balancer_arn = aws_lb.internal[0].arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = var.routing.certificate_arn

  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}

resource "aws_lb_listener_rule" "route" {
  for_each     = var.routing == null ? toset([]) : toset(keys(local.routes))
  listener_arn = aws_lb_listener.internal[0].arn
  priority     = local.routes[each.key].priority

  action {
    type             = "forward"
    target_group_arn = var.routing.targets[local.routes[each.key].service]
  }
  condition {
    host_header { values = [local.hosts[local.routes[each.key].service]] }
  }
  condition {
    http_request_method { values = [local.routes[each.key].method] }
  }
  condition {
    path_pattern {
      values       = try(local.routes[each.key].paths, null)
      regex_values = try([local.routes[each.key].regex], null)
    }
  }
}

output "origins" {
  value = { for service, host in local.hosts : service => "https://${host}" }
}

output "dns_target" {
  description = "Internal ALB alias target."
  value = var.routing == null ? null : {
    name    = aws_lb.internal[0].dns_name
    zone_id = aws_lb.internal[0].zone_id
  }
}
