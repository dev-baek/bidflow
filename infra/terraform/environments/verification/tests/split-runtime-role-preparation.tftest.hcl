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
  split_runtime_secret_arns = {
    auction-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-runtime-Ab0123"
    auction-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-database-Ab0123"
    catalog-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
    catalog-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
  }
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
