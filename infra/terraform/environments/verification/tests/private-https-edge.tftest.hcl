mock_provider "aws" {}

variables {
  account_id = "123456789012"
  subnet_ids = ["subnet-aaa", "subnet-bbb"]
  alb_sg_id  = "sg-aaa"
}

run "private_edge_is_off_without_explicit_routing" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  assert {
    condition     = length(aws_lb.internal) == 0 && length(aws_lb_listener_rule.route) == 0 && length(output.origins) == 0
    error_message = "The optional private edge must leave default deployments unchanged."
  }
}

run "internal_edge_forwards_only_the_expected_hosts_methods_and_paths" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    routing = {
      dns_suffix      = "private.example.test"
      certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
      targets = {
        auction = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"
        catalog = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/1011223344556677"
        search  = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-search-int/2011223344556677"
      }
    }
  }
  assert {
    condition = (aws_lb.internal[0].internal && toset(aws_lb.internal[0].subnets) == var.subnet_ids &&
      toset(aws_lb.internal[0].security_groups) == toset([var.alb_sg_id]) &&
      aws_lb_listener.internal[0].protocol == "HTTPS" && aws_lb_listener.internal[0].port == 443 &&
    aws_lb_listener.internal[0].default_action[0].fixed_response[0].status_code == "404")
    error_message = "The internal ALB must accept TLS in private subnets and deny unmatched routes."
  }
  assert {
    condition = toset(keys(aws_lb_listener_rule.route)) == toset(["retirement", "catalog_write", "catalog_receipt", "catalog_images", "catalog_member_withdrawal", "catalog_product", "catalog_product_write", "search"]) && alltrue([
      for name, spec in {
        retirement                = ["auction", "GET", "/internal/v1/listing-cutover/retirement"]
        catalog_write             = ["catalog", "POST", "/api/v1/uploads/presign", "/api/v1/listings"]
        catalog_receipt           = ["catalog", "GET", "/api/v1/me/listing-registration"]
        catalog_product           = ["catalog", "GET", "^/internal/v1/auctions/[0-9a-f-]{36}/product$"]
        catalog_product_write     = ["catalog", "POST", "^/internal/v1/auctions/[0-9a-f-]{36}/(product-revisions|image-copies)$"]
        catalog_images            = ["catalog", "GET", "^/internal/v1/auctions/[0-9a-f-]{36}/images(/(thumbnail|[0-9a-f-]{36}))?$"]
        catalog_member_withdrawal = ["catalog", "POST", "/internal/v1/member-withdrawal/freeze", "/internal/v1/member-withdrawal/thaw"]
        search                    = ["search", "GET", "/api/v1/listings/search"]
        } : (
        aws_lb_listener_rule.route[name].action[0].target_group_arn == var.routing.targets[spec[0]] &&
        toset(flatten([for condition in aws_lb_listener_rule.route[name].condition : flatten([
          [for match in condition.host_header : match.values],
          [for match in condition.http_request_method : match.values],
          [for match in condition.path_pattern : concat(match.values == null ? [] : tolist(match.values), match.regex_values == null ? [] : tolist(match.regex_values))]
        ])])) == toset(concat(["${spec[0]}.private.example.test"], slice(spec, 1, length(spec))))
      )
    ])
    error_message = "Every origin must have its own host, method, precise path and prepared target."
  }
}

run "rejects_foreign_certificate" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    routing = {
      dns_suffix      = "private.example.test"
      certificate_arn = "arn:aws:acm:ap-northeast-1:999999999999:certificate/11111111-2222-4333-8444-555555555555"
      targets = {
        auction = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"
        catalog = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/1011223344556677"
        search  = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-search-int/2011223344556677"
      }
    }
  }
  expect_failures = [var.routing]
}

run "rejects_swapped_targets_with_an_approved_certificate" {
  command = plan
  module {
    source = "../../modules/private_edge"
  }
  variables {
    routing = {
      dns_suffix      = "private.example.test"
      certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
      targets = {
        auction = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"
        catalog = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-search-int/2011223344556677"
        search  = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/1011223344556677"
      }
    }
  }
  expect_failures = [var.routing]
}

run "public_internal_guard_defaults_off" {
  command = plan
  module {
    source = "../../modules/application_edge"
  }
  variables {
    name                  = "bidflow-verification"
    vpc_id                = "vpc-aaa"
    public_subnet_ids     = ["subnet-aaa", "subnet-bbb"]
    alb_security_group_id = "sg-aaa"
    certificate_arn       = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
  }
  assert {
    condition     = length(aws_lb_listener_rule.deny_internal) == 0 && length(aws_lb_target_group.split_public_auction) == 0 && length(aws_lb_listener.https.default_action[0].forward) == 0
    error_message = "This option must not alter the legacy public edge by default."
  }
}

run "prepares_separate_public_auction_target_with_zero_traffic" {
  command = plan
  module {
    source = "../../modules/application_edge"
  }
  variables {
    name                        = "bidflow-verification"
    vpc_id                      = "vpc-aaa"
    public_subnet_ids           = ["subnet-aaa", "subnet-bbb"]
    alb_security_group_id       = "sg-aaa"
    certificate_arn             = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
    deny_internal_paths         = true
    prepare_split_public_target = true
  }
  override_resource {
    target          = aws_lb_target_group.application
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-app/0011223344556677" }
  }
  override_resource {
    target          = aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  assert {
    condition = {
      for target in aws_lb_listener.https.default_action[0].forward[0].target_group : target.arn => target.weight
      } == {
      (output.target_group_arn)                      = 100
      (output.split_public_auction_target_group_arn) = 0
    }
    error_message = "Legacy receives all public traffic; the distinct split Auction group must stay at weight zero."
  }
  assert {
    condition = (
      toset(output.blocked_internal_paths) == toset(["/internal", "/api/internal"]) &&
      aws_lb_target_group.split_public_auction[0].port == 8080 &&
      aws_lb_target_group.split_public_auction[0].target_type == "instance" &&
      aws_lb_target_group.split_public_auction[0].health_check[0].path == "/actuator/health/readiness"
    )
    error_message = "Preparation needs the Auction readiness target and must keep both public path guards."
  }
}

run "public_guard_does_not_change_default_auction_forwarding" {
  command = plan
  module {
    source = "../../modules/application_edge"
  }
  variables {
    name                  = "bidflow-verification"
    vpc_id                = "vpc-aaa"
    public_subnet_ids     = ["subnet-aaa", "subnet-bbb"]
    alb_security_group_id = "sg-aaa"
    certificate_arn       = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
    deny_internal_paths   = true
  }
  assert {
    condition = (aws_lb_listener.https.default_action[0].type == "forward" &&
      toset(flatten([for rule in aws_lb_listener_rule.deny_internal :
        flatten([for condition in rule.condition : [for path in condition.path_pattern : path.values]])
      ])) == toset(["/internal", "/internal/*", "/api/internal", "/api/internal/*"]) &&
      alltrue([for rule in aws_lb_listener_rule.deny_internal :
    rule.action[0].type == "fixed-response" && rule.action[0].fixed_response[0].status_code == "404"]))
    error_message = "Both internal namespaces must fail at the public edge without changing default forwarding."
  }
}

run "changes_only_default_weights_for_reviewed_public_cutover" {
  command = plan
  module {
    source = "../../modules/application_edge"
  }
  variables {
    name                        = "bidflow-verification"
    vpc_id                      = "vpc-aaa"
    public_subnet_ids           = ["subnet-aaa", "subnet-bbb"]
    alb_security_group_id       = "sg-aaa"
    certificate_arn             = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
    deny_internal_paths         = true
    prepare_split_public_target = true
    split_public_cutover_ready  = true
  }
  override_resource {
    target          = aws_lb_target_group.application
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-app/0011223344556677" }
  }
  override_resource {
    target          = aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  assert {
    condition = {
      for target in aws_lb_listener.https.default_action[0].forward[0].target_group : target.arn => target.weight
      } == {
      (output.target_group_arn)                      = 0
      (output.split_public_auction_target_group_arn) = 100
    }
    error_message = "The reviewed listener sends traffic to split Auction only, without a mixed-serving mode."
  }
  assert {
    condition     = toset(output.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    error_message = "Public routing must retain both internal path guards."
  }
}
