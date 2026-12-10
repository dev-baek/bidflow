mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "123456789012" }
  }
  mock_data "aws_region" {
    defaults = { region = "ap-northeast-1" }
  }
  mock_data "aws_availability_zones" {
    defaults = { names = ["ap-northeast-1a", "ap-northeast-1c"] }
  }
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
  mock_data "aws_partition" {
    defaults = { partition = "aws" }
  }
  mock_data "aws_autoscaling_group" {
    override_during = plan
    defaults = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-search-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:2419329067823cab5b4e5ac5dd18a6abf1f57f45e753f5fc934292f3085a3717", propagate_at_launch = false }]
      desired_capacity  = 1
    }
  }
  mock_data "aws_autoscaling_groups" {
    override_during = plan
    defaults        = { arns = [] }
  }
  mock_data "aws_instances" {
    override_during = plan
    defaults        = { ids = [] }
  }
}

mock_provider "random" {}

override_data {
  target          = data.aws_autoscaling_group.before_split_start["auction"]
  override_during = plan
  values = {
    target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"]
    tag               = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
    desired_capacity  = 1
  }
}
override_data {
  target          = data.aws_autoscaling_group.before_split_start["catalog"]
  override_during = plan
  values = {
    target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/0011223344556677"]
    tag               = [{ key = "bidflow-image-digest", value = "sha256:652f55016243bf1b9f1bbea46d5749ef892dbe394e46de9d66ab1aacf0b4af57", propagate_at_launch = false }]
  }
}

variables {
  expected_account_id             = "123456789012"
  region                          = "ap-northeast-1"
  owner                           = "mock-only"
  ttl                             = "2030-01-01T00:00:00Z"
  github_oidc_provider_arn        = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
  alb_certificate_arn             = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
  enable_application_runtime      = false
  enable_nat_gateway              = true
  enable_split_image_repositories = true
  enable_managed_kafka            = true
  enable_managed_redis            = true
  enable_managed_search           = true
  enable_cognito                  = true
  enable_listing_images           = true
  cognito_domain_prefix           = "bidflow-split-fixture"
  verification_api_fqdn           = "api.example.test"
  enable_split_network            = true
  split_service_images = {
    for service in ["catalog", "search"] :
    service => "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service}@sha256:${sha256(service)}"
  }
  split_runtime_secret_arns = {
    auction-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-runtime-Ab0123"
    auction-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-database-Ab0123"
    catalog-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
    catalog-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
  }
  split_private_deployment = {
    ami_id          = "ami-123abc"
    auction_image   = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("auction")}"
    dns_suffix      = "private.example.test"
    hosted_zone_id  = "Z0123456789PRIVATE"
    certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/22222222-3333-4444-8555-666666666666"
  }
}

run "composes_held_split_edge_before_resource_ids_exist" {
  command = plan
  assert {
    condition     = output.split_deployment_stage == "held" && can(regex("^[0-9a-f]{64}$", output.split_release_fingerprint))
    error_message = "Preparation must yield a release fingerprint without authorizing activation."
  }
  assert {
    condition = output.split_private_origins == tomap({
      auction = "https://auction.private.example.test"
      catalog = "https://catalog.private.example.test"
      search  = "https://search.private.example.test"
    })
    error_message = "The root must publish the exact internal origins configured for the split services."
  }
  assert {
    condition = (
      local.split_runtime_env.auction.BIDFLOW_CATALOG_AWS_ORIGIN == output.split_private_origins.catalog &&
      local.split_runtime_env.auction.BIDFLOW_SEARCH_AWS_ORIGIN == output.split_private_origins.search &&
      local.split_runtime_env.catalog.BIDFLOW_CATALOG_AWS_AUCTION_ORIGIN == output.split_private_origins.auction &&
      toset(keys(local.split_runtime_env.search)) == toset(["BIDFLOW_MSK_BOOTSTRAP_SERVERS", "BIDFLOW_SEARCH_AWS_ENDPOINT"])
    )
    error_message = "Boot settings must use the same private origins as DNS and not add DB or Redis configuration to Search."
  }
  assert {
    condition = (
      length(module.private_runtime) == 0 &&
      toset(keys(module.split_runtime[0].prepared_services)) == toset(["auction", "catalog", "search"]) &&
      toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    )
    error_message = "Held preparation must pair all three private targets and deny only the public internal namespaces."
  }
  assert {
    condition = alltrue([
      for service, port in { auction = 8080, catalog = 8082, search = 8080 } :
      module.split_runtime[0].launch_templates[service].port == port &&
      module.split_runtime[0].launch_templates[service].readiness_path == "/actuator/health/readiness"
    ])
    error_message = "Held targets must keep their service-specific ports and the readiness path."
  }
}

run "plans_only_search_boot_configuration_change_for_new_digest" {
  command = plan
  variables {
    split_service_images = {
      for service in ["catalog", "search"] :
      service => "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service}@sha256:${sha256(service == "search" ? "new search" : service)}"
    }
  }
  assert {
    condition = (
      output.split_release_fingerprint != run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      output.split_deployment_stage == "held" &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("new search")}" &&
      module.split_runtime[0].prepared_services["auction"].image_digest == "sha256:${sha256("auction")}" &&
      module.split_runtime[0].prepared_services["catalog"].image_digest == "sha256:${sha256("catalog")}"
    )
    error_message = "A Search digest change must affect only its bootstrap, while remaining held."
  }
}

run "rejects_start_until_the_new_digest_has_been_prepared" {
  command = plan
  variables {
    start_split_search = true
    split_service_images = {
      for service in ["catalog", "search"] :
      service => "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service}@sha256:${sha256(service == "search" ? "new search" : service)}"
    }
    split_activation_review = {
      release_fingerprint = run.plans_only_search_boot_configuration_change_for_new_digest.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  expect_failures = [data.aws_autoscaling_group.before_split_start]
}

run "restores_only_search_boot_configuration_for_previous_digest" {
  command = plan
  assert {
    condition = (
      output.split_release_fingerprint == run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      output.split_release_fingerprint != run.plans_only_search_boot_configuration_change_for_new_digest.split_release_fingerprint &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("search")}" &&
      output.split_deployment_stage == "held"
    )
    error_message = "The earlier digest must restore its original Search bootstrap without touching the other two services."
  }
}

run "starts_search_only_for_reviewed_release" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  assert {
    condition = output.split_deployment_stage == "private-search" && {
      for name, service in module.split_runtime[0].prepared_services : name => service.desired_capacity
    } == { auction = 0, catalog = 0, search = 1 }
    error_message = "The staged start must request exactly one private Search instance and leave both writers held."
  }
  assert {
    condition     = toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    error_message = "Starting Search must not remove the public internal-path guard."
  }
}

run "accepts_reviewed_evidence_for_held_release" {
  command = plan
  variables {
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence = {
        database  = sha256("database report")
        messaging = sha256("messaging report")
        tls_dns   = sha256("tls dns report")
        runtime   = sha256("image and runtime report")
        cutover   = sha256("cutover and rollback plan")
      }
    }
  }
  assert {
    condition = output.split_deployment_stage == "activation-candidate" && alltrue([
      for service in module.split_runtime[0].prepared_services : service.desired_capacity == 0
    ])
    error_message = "Evidence reviews must never start instances or switch the public target."
  }
  assert {
    condition     = toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    error_message = "The public listener must keep rejecting private routes."
  }
}

run "requests_private_auction_catalog_after_legacy_drain" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
  }
  assert {
    condition     = length(aws_autoscaling_attachment.split_public_auction) == 0
    error_message = "Private start must never register the public target by default."
  }
  assert {
    condition = (output.split_deployment_stage == "private-auction-catalog" && length(module.private_runtime) == 0 &&
      toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"]) && alltrue([
        for service in module.split_runtime[0].prepared_services : service.desired_capacity == 1
    ]))
    error_message = "Only isolated private runtimes may start; the legacy module and public internal paths stay disabled."
  }
}

run "prepares_prior_digest_for_auction" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_service_recovery = {
      service              = "auction"
      image                = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("prior-auction")}"
      held                 = true
      release_fingerprint  = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      compatibility_sha256 = sha256("reviewed-auction-schema-and-event-compatibility")
      phase                = "RETIRED"
      catalog_writes_held  = true
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity  = 0
      max_size          = 0
    }
  }
  assert {
    condition = (
      module.split_runtime[0].prepared_services["auction"].desired_capacity == 0 &&
      module.split_runtime[0].prepared_services["auction"].image_digest == "sha256:${sha256("prior-auction")}" &&
      module.split_runtime[0].prepared_services["catalog"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["catalog"].image_digest == "sha256:${sha256("catalog")}" &&
      module.split_runtime[0].prepared_services["search"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("search")}" &&
      output.split_release_fingerprint == run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      length(module.private_runtime) == 0
    )
    error_message = "Recovery changes only the selected service and leaves the original approved split deployment intact."
  }
}

run "prepares_prior_digest_for_catalog" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_service_recovery = {
      service              = "catalog"
      image                = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("prior-catalog")}"
      held                 = true
      release_fingerprint  = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      compatibility_sha256 = sha256("reviewed-catalog-schema-and-event-compatibility")
      phase                = "RETIRED"
      catalog_writes_held  = true
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["catalog"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:652f55016243bf1b9f1bbea46d5749ef892dbe394e46de9d66ab1aacf0b4af57", propagate_at_launch = false }]
      desired_capacity  = 0
      max_size          = 0
    }
  }
  assert {
    condition = (
      module.split_runtime[0].prepared_services["catalog"].desired_capacity == 0 &&
      module.split_runtime[0].prepared_services["catalog"].image_digest == "sha256:${sha256("prior-catalog")}" &&
      module.split_runtime[0].prepared_services["auction"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["auction"].image_digest == "sha256:${sha256("auction")}" &&
      module.split_runtime[0].prepared_services["search"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("search")}" &&
      output.split_release_fingerprint == run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      length(module.private_runtime) == 0
    )
    error_message = "Recovery changes only the selected service and leaves the original approved split deployment intact."
  }
}

run "resumes_recovered_auction" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_service_recovery = {
      service              = "auction"
      image                = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("prior-auction")}"
      held                 = false
      release_fingerprint  = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      compatibility_sha256 = sha256("reviewed-auction-schema-and-event-compatibility")
      phase                = "RETIRED"
      catalog_writes_held  = true
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:d354216edf6666a641371e0db77630a2d5e6469a56fa96746514d95bdf42cf7e", propagate_at_launch = false }]
      desired_capacity  = 0
      max_size          = 0
    }
  }
  assert {
    condition = (
      module.split_runtime[0].prepared_services["auction"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["auction"].image_digest == "sha256:${sha256("prior-auction")}" &&
      module.split_runtime[0].prepared_services["catalog"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["catalog"].image_digest == "sha256:${sha256("catalog")}" &&
      module.split_runtime[0].prepared_services["search"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("search")}" &&
      output.split_release_fingerprint == run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      length(module.private_runtime) == 0
    )
    error_message = "Recovery changes only the selected service and leaves the original approved split deployment intact."
  }
}

run "resumes_recovered_catalog" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_service_recovery = {
      service              = "catalog"
      image                = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("prior-catalog")}"
      held                 = false
      release_fingerprint  = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      compatibility_sha256 = sha256("reviewed-catalog-schema-and-event-compatibility")
      phase                = "RETIRED"
      catalog_writes_held  = true
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["catalog"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-catalog-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:d2850619f05d12708c274c04aedcef3425d8d79ca8a41d66bf597f71694b21f3", propagate_at_launch = false }]
      desired_capacity  = 0
      max_size          = 0
    }
  }
  assert {
    condition = (
      module.split_runtime[0].prepared_services["catalog"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["catalog"].image_digest == "sha256:${sha256("prior-catalog")}" &&
      module.split_runtime[0].prepared_services["auction"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["auction"].image_digest == "sha256:${sha256("auction")}" &&
      module.split_runtime[0].prepared_services["search"].desired_capacity == 1 &&
      module.split_runtime[0].prepared_services["search"].image_digest == "sha256:${sha256("search")}" &&
      output.split_release_fingerprint == run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint &&
      length(module.private_runtime) == 0
    )
    error_message = "Recovery changes only the selected service and leaves the original approved split deployment intact."
  }
}

run "rejects_live_image_change_auction" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_service_recovery = {
      service              = "auction"
      image                = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("prior-auction")}"
      held                 = true
      release_fingerprint  = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      compatibility_sha256 = sha256("reviewed-auction-schema-and-event-compatibility")
      phase                = "RETIRED"
      catalog_writes_held  = true
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity  = 1
      max_size          = 1
    }
  }
  expect_failures = [data.aws_autoscaling_group.before_split_start]
}

run "registers_only_the_existing_split_auction_with_zero_public_traffic" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  assert {
    condition = (
      length(aws_autoscaling_attachment.split_public_auction) == 1 &&
      aws_autoscaling_attachment.split_public_auction[0].autoscaling_group_name == "bidflow-verification-auction-split" &&
      aws_autoscaling_attachment.split_public_auction[0].lb_target_group_arn == output.split_public_auction_target_group_arn &&
      toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    )
    error_message = "The public readiness target must attach only the split Auction ASG while both path guards remain."
  }
}

run "accepts_the_two_approved_auction_targets_after_registration" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = [
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677",
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677",
      ]
      tag              = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity = 1
    }
  }
  assert {
    condition = (
      length(aws_autoscaling_attachment.split_public_auction) == 1 &&
      aws_autoscaling_attachment.split_public_auction[0].autoscaling_group_name == "bidflow-verification-auction-split" &&
      aws_autoscaling_attachment.split_public_auction[0].lb_target_group_arn == output.split_public_auction_target_group_arn &&
      toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    )
    error_message = "The public readiness target must attach only the split Auction ASG while both path guards remain."
  }
}

run "permits_public_cutover_only_after_live_membership_and_fresh_health_match" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_public_cutover_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/public-auction-readiness.json")),
      {
        releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
        observedAt         = replace(timeadd(timestamp(), "-10s"), "Z", ".000Z")
      },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = [
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677",
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677",
      ]
      tag              = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity = 1
    }
  }
  override_data {
    target          = data.aws_instances.split_auction_before_public_cutover[0]
    override_during = plan
    values          = { ids = ["i-0123456789abcdef0"] }
  }
  assert {
    condition     = local.public_auction_cutover_ready == true && toset(module.application_edge.blocked_internal_paths) == toset(["/internal", "/api/internal"])
    error_message = "Only fresh health evidence bound to active Auction membership may open the public route."
  }
}

run "rejects_public_cutover_with_stale_health" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_public_cutover_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/public-auction-readiness.json")),
      {
        releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
        observedAt         = replace(timeadd(timestamp(), "-10m"), "Z", ".000Z")
      },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = [
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677",
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677",
      ]
      tag              = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity = 1
    }
  }
  override_data {
    target          = data.aws_instances.split_auction_before_public_cutover[0]
    override_during = plan
    values          = { ids = ["i-0123456789abcdef0"] }
  }
  expect_failures = [terraform_data.public_auction_cutover_guard]
}

run "rejects_public_cutover_after_the_approved_instance_was_replaced" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
    split_public_cutover_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/public-auction-readiness.json")),
      {
        releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
        observedAt         = replace(timeadd(timestamp(), "-10s"), "Z", ".000Z")
      },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = [
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677",
        "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677",
      ]
      tag              = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity = 1
    }
  }
  override_data {
    target          = data.aws_instances.split_auction_before_public_cutover[0]
    override_during = plan
    values          = { ids = ["i-0123456789abcdef1"] }
  }
  expect_failures = [terraform_data.public_auction_cutover_guard]
}

run "rejects_registration_until_auction_has_started" {
  command = plan
  variables {
    start_split_search            = true
    prepare_split_public_auction  = true
    register_split_public_auction = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
  }
  override_resource {
    target          = module.application_edge.aws_lb_target_group.split_public_auction[0]
    override_during = plan
    values          = { arn = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-pub/1011223344556677" }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["auction"]
    override_during = plan
    values = {
      target_group_arns = ["arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-int/0011223344556677"]
      tag               = [{ key = "bidflow-image-digest", value = "sha256:95482ba25b7bf178dde12db3ff20f00e90fad0092f1811d39ca318f7071ac9d7", propagate_at_launch = false }]
      desired_capacity  = 0
    }
  }
  expect_failures = [data.aws_autoscaling_group.before_split_start]
}

run "rejects_auction_catalog_with_wrong_release_or_incomplete_snapshot" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode({
      releaseFingerprint = sha256("other release")
    })
  }
  expect_failures = [terraform_data.verification_guard]
}

run "rejects_snapshot_when_legacy_aws_resources_still_exist" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
    split_transaction_start_snapshot = jsonencode(merge(
      jsondecode(file("../../../../tests/fixtures/split-cutover-drained.json")),
      { releaseFingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint },
    ))
  }
  override_data {
    target          = data.aws_autoscaling_groups.legacy_before_split_start[0]
    override_during = plan
    values          = { arns = ["arn:aws:autoscaling:ap-northeast-1:123456789012:autoScalingGroup:00000000-0000-0000-0000-000000000001:autoScalingGroupName/bidflow-verification-application"] }
  }
  override_data {
    target          = data.aws_instances.legacy_before_split_start[0]
    override_during = plan
    values          = { ids = ["i-0123456789abcdef0"] }
  }
  expect_failures = [data.aws_autoscaling_groups.legacy_before_split_start, data.aws_instances.legacy_before_split_start]
}

run "rejects_search_start_without_review" {
  command = plan
  variables {
    start_split_search = true
  }
  expect_failures = [var.start_split_search]
}

run "rejects_search_start_before_the_private_target_is_attached" {
  command = plan
  variables {
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  override_data {
    target          = data.aws_autoscaling_group.before_split_start["search"]
    override_during = plan
    values          = { target_group_arns = [] }
  }
  expect_failures = [data.aws_autoscaling_group.before_split_start]
}

run "fingerprints_held_release_without_nat" {
  command = plan
  variables {
    enable_nat_gateway = false
  }
}

run "rejects_search_start_without_nat_even_with_review" {
  command = plan
  variables {
    enable_nat_gateway = false
    start_split_search = true
    split_activation_review = {
      release_fingerprint = run.fingerprints_held_release_without_nat.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  expect_failures = [var.start_split_search]
}

run "rejects_review_missing_database_evidence" {
  command = plan
  variables {
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence = {
        messaging = sha256("messaging report")
        tls_dns   = sha256("tls dns report")
        runtime   = sha256("image and runtime report")
        cutover   = sha256("cutover and rollback plan")
      }
    }
  }
  expect_failures = [var.split_activation_review]
}

run "rejects_review_after_service_digest_changed" {
  command = plan
  variables {
    split_service_images = {
      for service in ["catalog", "search"] :
      service => "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service}@sha256:${sha256(service == "search" ? "new search" : service)}"
    }
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  expect_failures = [var.split_activation_review]
}

run "rejects_review_without_held_infrastructure" {
  command = plan
  variables {
    split_private_deployment = null
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/356#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  expect_failures = [var.split_activation_review]
}

run "rejects_review_using_a_different_issue" {
  command = plan
  variables {
    split_activation_review = {
      release_fingerprint = run.composes_held_split_edge_before_resource_ids_exist.split_release_fingerprint
      approval_ref        = "https://github.com/dev-baek/bidflow/issues/537#issuecomment-123"
      evidence            = { for key in ["database", "messaging", "tls_dns", "runtime", "cutover"] : key => sha256(key) }
    }
  }
  expect_failures = [var.split_activation_review]
}

run "rejects_preparation_without_all_three_images" {
  command = plan
  variables {
    split_service_images = {}
  }
  expect_failures = [var.split_private_deployment]
}

run "prepare_known_roles_before_computed_resource_arns_exist" {
  command = plan
  variables {
    split_private_deployment = null
  }
  assert {
    condition = output.split_runtime_instance_profile_names == {
      auction = "bidflow-verification-auction-split"
      catalog = "bidflow-verification-catalog-split"
      search  = "bidflow-verification-search-split"
    } && length(module.private_runtime) == 0
    error_message = "Roles and profiles can be prepared without starting any runtime, even when resource ARNs are not yet known."
  }
}

run "rejects_missing_split_dependencies" {
  command = plan
  variables {
    enable_managed_kafka     = false
    split_private_deployment = null
  }
  expect_failures = [var.split_runtime_secret_arns]
}

run "rejects_the_master_secret_or_another_services_secret" {
  command = plan
  variables {
    split_private_deployment = null
    split_runtime_secret_arns = {
      auction-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
      auction-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:rds!db-master-Ab0123"
      catalog-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
      catalog-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
    }
  }
  expect_failures = [var.split_runtime_secret_arns]
}
