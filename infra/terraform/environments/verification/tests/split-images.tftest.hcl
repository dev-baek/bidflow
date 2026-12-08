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
  expected_account_id        = "123456789012"
  region                     = "ap-northeast-1"
  owner                      = "mock-only"
  ttl                        = "2030-01-01T00:00:00Z"
  github_oidc_provider_arn   = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
  alb_certificate_arn        = "arn:aws:acm:ap-northeast-1:123456789012:certificate/11111111-2222-4333-8444-555555555555"
  enable_application_runtime = false
}

run "default_does_not_prepare_split_repositories" {
  command = plan

  assert {
    condition     = length(aws_ecr_repository.split_service) == 0 && length(output.split_ecr_repository_urls) == 0
    error_message = "The existing configuration must not create Catalog or Search repositories."
  }
}

run "prepares_only_the_two_private_immutable_repositories" {
  command = plan
  variables {
    enable_split_image_repositories = true
  }

  assert {
    condition = toset(keys(aws_ecr_repository.split_service)) == toset(["catalog", "search"]) && alltrue([
      for service, repository in aws_ecr_repository.split_service :
      repository.name == "bidflow-verification-${service}" && repository.image_tag_mutability == "IMMUTABLE" &&
      repository.image_scanning_configuration[0].scan_on_push && !repository.force_delete
    ])
    error_message = "Catalog and Search must receive separate immutable and scanned repositories without forced deletion."
  }
  assert {
    condition     = length(module.private_runtime) == 0
    error_message = "Repository preparation alone must not start the held runtime."
  }
}

run "accepts_each_digest_from_its_own_repository" {
  command = plan
  variables {
    enable_split_image_repositories = true
    split_service_images = {
      catalog = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
      search  = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-search@sha256:${sha256("search-fixture")}"
    }
  }
}

run "rejects_an_image_when_repositories_are_disabled" {
  command = plan
  variables {
    split_service_images = {
      catalog = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
    }
  }
  expect_failures = [var.split_service_images]
}

run "rejects_swapped_repositories" {
  command = plan
  variables {
    enable_split_image_repositories = true
    split_service_images = {
      catalog = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-search@sha256:${sha256("search-fixture")}"
      search  = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
    }
  }
  expect_failures = [var.split_service_images]
}

run "rejects_tags_without_a_digest" {
  command = plan
  variables {
    enable_split_image_repositories = true
    split_service_images = {
      catalog = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog:latest"
    }
  }
  expect_failures = [var.split_service_images]
}

run "rejects_wrong_account_and_region" {
  command = plan
  variables {
    enable_split_image_repositories = true
    split_service_images = {
      catalog = "999999999999.dkr.ecr.us-east-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
    }
  }
  expect_failures = [var.split_service_images]
}

run "rejects_unidentified_services" {
  command = plan
  variables {
    enable_split_image_repositories = true
    split_service_images = {
      auction = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("auction-fixture")}"
    }
  }
  expect_failures = [var.split_service_images]
}
