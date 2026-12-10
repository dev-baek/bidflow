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
}

mock_provider "random" {}

variables {
  expected_account_id             = "123456789012"
  region                          = "ap-northeast-1"
  owner                           = "mock-only"
  ttl                             = "2030-01-01T00:00:00Z"
  github_oidc_provider_arn        = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
  alb_certificate_arn             = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
  enable_application_runtime      = false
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
}

run "composes_held_split_edge_before_resource_ids_exist" {
  command = plan
  variables {
    split_private_deployment = {
      ami_id          = "ami-123abc"
      auction_image   = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("auction")}"
      dns_suffix      = "private.example.test"
      hosted_zone_id  = "Z0123456789PRIVATE"
      certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/22222222-3333-4444-8555-666666666666"
    }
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

run "rejects_preparation_without_all_three_images" {
  command = plan
  variables {
    split_service_images = {}
    split_private_deployment = {
      ami_id          = "ami-123abc"
      auction_image   = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("auction")}"
      dns_suffix      = "private.example.test"
      hosted_zone_id  = "Z0123456789PRIVATE"
      certificate_arn = "arn:aws:acm:ap-northeast-1:123456789012:certificate/22222222-3333-4444-8555-666666666666"
    }
  }
  expect_failures = [var.split_private_deployment]
}

run "prepare_known_roles_before_computed_resource_arns_exist" {
  command = plan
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
    enable_managed_kafka = false
  }
  expect_failures = [var.split_runtime_secret_arns]
}

run "rejects_the_master_secret_or_another_services_secret" {
  command = plan
  variables {
    split_runtime_secret_arns = {
      auction-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
      auction-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:rds!db-master-Ab0123"
      catalog-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
      catalog-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
    }
  }
  expect_failures = [var.split_runtime_secret_arns]
}
