output "ecr_repository_url" {
  value = aws_ecr_repository.application.repository_url
}

output "ecr_repository_arn" {
  value = aws_ecr_repository.application.arn
}

output "target_group_arn" {
  value = aws_lb_target_group.application.arn
}

output "alb_dns_name" {
  value = aws_lb.application.dns_name
}

output "alb_arn_suffix" {
  value = aws_lb.application.arn_suffix
}

output "blocked_internal_paths" {
  value = keys(aws_lb_listener_rule.deny_internal)
}
