resource "aws_ecr_repository" "application" {
  name                 = "${var.name}-application"
  image_tag_mutability = "IMMUTABLE"

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "AES256"
  }
}

resource "aws_ecr_lifecycle_policy" "application" {
  repository = aws_ecr_repository.application.name

  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "Keep the five newest untagged verification images."
      selection = {
        tagStatus   = "untagged"
        countType   = "imageCountMoreThan"
        countNumber = 5
      }
      action = { type = "expire" }
    }]
  })
}

resource "aws_lb" "application" {
  name                       = "${var.name}-alb"
  internal                   = false
  load_balancer_type         = "application"
  security_groups            = [var.alb_security_group_id]
  subnets                    = var.public_subnet_ids
  drop_invalid_header_fields = true
  enable_deletion_protection = false
}

resource "aws_lb_target_group" "application" {
  name        = "${var.name}-app"
  port        = 8080
  protocol    = "HTTP"
  target_type = "instance"
  vpc_id      = var.vpc_id

  health_check {
    enabled             = true
    healthy_threshold   = 2
    unhealthy_threshold = 2
    interval            = 15
    timeout             = 5
    matcher             = "200"
    path                = "/actuator/health/readiness"
    protocol            = "HTTP"
  }
}

resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.application.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = var.certificate_arn

  default_action {
    type             = "forward"
    target_group_arn = var.prepare_split_public_target ? null : aws_lb_target_group.application.arn

    dynamic "forward" {
      for_each = var.prepare_split_public_target ? [1] : []
      content {
        target_group {
          arn    = aws_lb_target_group.application.arn
          weight = var.split_public_cutover_ready == true ? 0 : 100
        }
        target_group {
          arn    = aws_lb_target_group.split_public_auction[0].arn
          weight = var.split_public_cutover_ready == true ? 100 : 0
        }
      }
    }
  }

  lifecycle {
    precondition {
      condition     = !var.split_public_cutover_ready || (var.prepare_split_public_target && var.deny_internal_paths)
      error_message = "Public cutover requires the already registered split Auction with fresh, matching healthy-target evidence and internal path protection."
    }
  }
}

resource "aws_lb_listener_rule" "deny_internal" {
  for_each     = var.deny_internal_paths ? { "/internal" = 10, "/api/internal" = 11 } : {}
  listener_arn = aws_lb_listener.https.arn
  priority     = each.value

  action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
  condition {
    path_pattern { values = [each.key, "${each.key}/*"] }
  }
}
