mock_provider "aws" {
  mock_data "aws_route53_zone" {
    defaults = { zone_id = "Z0123456789PRIVATE" }
  }
  mock_resource "aws_lb" {
    defaults = {
      arn      = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:loadbalancer/app/bidflow/0011223344556677"
      dns_name = "internal-bidflow-fixture.ap-northeast-1.elb.amazonaws.com"
      zone_id  = "Z0123456789ALB"
    }
  }
  mock_resource "aws_lb_listener" {
    defaults = {
      arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:listener/app/bidflow/0011223344556677/0011223344556677"
    }
  }
}

variables {
  account_id = "123456789012"
  subnet_ids = ["subnet-aaa", "subnet-bbb"]
  alb_sg_id  = "sg-aaa"
  routing = {
    dns_suffix      = "private.example.test"
    certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
    targets = {
      for service in ["auction", "catalog", "search"] :
      service => "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-${service}-int/0011223344556677"
    }
  }
  registration = {
    vpc_id         = "vpc-abc123"
    hosted_zone_id = "Z0123456789PRIVATE"
    asg_names = {
      for service in ["auction", "catalog", "search"] :
      service => "bidflow-verification-${service}-split"
    }
  }
}

run "routes_alone_do_not_publish_dns_or_attach_groups" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    registration = null
  }
  assert {
    condition     = length(data.aws_route53_zone.approved) == 0 && length(aws_route53_record.service) == 0 && length(aws_autoscaling_attachment.service) == 0
    error_message = "A listener-only configuration must not publish DNS or change any ASG."
  }
}

run "registers_only_approved_private_origins_and_matching_asgs" {
  command = apply
  module {
    source = "../../modules/private_edge"
  }
  assert {
    condition = (
      data.aws_route53_zone.approved[0].private_zone &&
      data.aws_route53_zone.approved[0].vpc_id == var.registration.vpc_id &&
      trimsuffix(data.aws_route53_zone.approved[0].name, ".") == var.routing.dns_suffix
    )
    error_message = "DNS must be looked up by private zone name and by the verification VPC."
  }
  assert {
    condition = toset(keys(aws_route53_record.service)) == toset(["auction", "catalog", "search"]) && alltrue([
      for name, record in aws_route53_record.service :
      record.name == "${name}.private.example.test" && record.zone_id == var.registration.hosted_zone_id &&
      record.type == "A" && record.allow_overwrite == false &&
      record.alias[0].name == output.dns_target.name && record.alias[0].zone_id == output.dns_target.zone_id &&
      !record.alias[0].evaluate_target_health
    ])
    error_message = "All exact origins must alias the internal ALB without overwriting records or depending on held target health."
  }
  assert {
    condition = toset(keys(aws_autoscaling_attachment.service)) == toset(["auction", "catalog", "search"]) && alltrue([
      for name, attachment in aws_autoscaling_attachment.service :
      attachment.autoscaling_group_name == var.registration.asg_names[name] &&
      attachment.lb_target_group_arn == var.routing.targets[name]
    ])
    error_message = "An ASG must only attach to its corresponding private target group."
  }
}

run "rejects_a_zone_that_does_not_match_the_approved_id" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  override_data {
    target          = data.aws_route53_zone.approved[0]
    override_during = plan
    values          = { zone_id = "Z0987654321OTHER" }
  }
  expect_failures = [data.aws_route53_zone.approved]
}

run "rejects_swapped_groups" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    registration = {
      vpc_id         = "vpc-abc123"
      hosted_zone_id = "Z0123456789PRIVATE"
      asg_names = {
        auction = "bidflow-verification-auction-split"
        catalog = "bidflow-verification-search-split"
        search  = "bidflow-verification-catalog-split"
      }
    }
  }
  expect_failures = [var.registration]
}

run "rejects_registration_without_private_routes" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    routing = null
  }
  expect_failures = [var.registration]
}
