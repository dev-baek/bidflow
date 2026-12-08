mock_provider "aws" {}

variables {
  account_id = "123456789012"
}

run "default_creates_no_launch_template" {
  command = plan
  module {
    source = "../../modules/split_runtime"
  }
  assert {
    condition     = length(aws_launch_template.service) == 0
    error_message = "An empty split configuration must be inert."
  }
}

run "creates_independent_templates_with_imdsv2_and_no_public_ip" {
  command = plan
  module {
    source = "../../modules/split_runtime"
  }
  variables {
    services = {
      catalog = {
        ami_id              = "ami-1abcd"
        image               = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
        profile_name        = "bidflow-verification-catalog-split"
        security_group_id   = "sg-aaa"
        runtime_secret_arn  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
        database_secret_arn = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
        database_host       = "fixture.demo.ap-northeast-1.rds.amazonaws.com"
        database_port       = 5432
        runtime_env = {
          BIDFLOW_CATALOG_AWS_AUCTION_ORIGIN = "https://auction.example.test"
          BIDFLOW_CATALOG_AWS_IMAGES_BUCKET  = "bidflow-verification-123456789012-images"
          BIDFLOW_MSK_BOOTSTRAP_SERVERS      = "boot-a.kafka-serverless.ap-northeast-1.amazonaws.com:9098"
        }
      }
      search = {
        ami_id            = "ami-1abcd"
        image             = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-search@sha256:${sha256("search-fixture")}"
        profile_name      = "bidflow-verification-search-split"
        security_group_id = "sg-bbb"
        runtime_env = {
          BIDFLOW_MSK_BOOTSTRAP_SERVERS = "boot-a.kafka-serverless.ap-northeast-1.amazonaws.com:9098"
          BIDFLOW_SEARCH_AWS_ENDPOINT   = "https://vpc-bidflow-verification-search-demo.ap-northeast-1.es.amazonaws.com"
        }
      }
    }
  }
  assert {
    condition = toset(keys(aws_launch_template.service)) == toset(["catalog", "search"]) && alltrue([
      for service, template in aws_launch_template.service :
      template.metadata_options[0].http_tokens == "required" &&
      template.metadata_options[0].http_put_response_hop_limit == 2 &&
      !tobool(template.network_interfaces[0].associate_public_ip_address) &&
      template.iam_instance_profile[0].name == var.services[service].profile_name &&
      tobool(template.block_device_mappings[0].ebs[0].encrypted)
    ])
    error_message = "Launch templates require private networking, encrypted disks, the service profile and IMDSv2."
  }
  assert {
    condition     = output.launch_templates["catalog"].port == 8082 && output.launch_templates["search"].port == 8080 && output.launch_templates["search"].readiness_path == "/actuator/health/readiness"
    error_message = "Each future target must use its own readiness port and path."
  }
  assert {
    condition = jsondecode(base64decode(regex(
      "config=.+?'([A-Za-z0-9+/=]+)'",
      base64decode(aws_launch_template.service["search"].user_data),
    )[0])).image == var.services["search"].image
    error_message = "The template must render the tested bootstrap with the approved image reference."
  }
}

run "rejects_the_legacy_profile" {
  command = plan
  module {
    source = "../../modules/split_runtime"
  }
  variables {
    services = {
      search = {
        ami_id            = "ami-1abcd"
        image             = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-search@sha256:${sha256("search-fixture")}"
        profile_name      = "bidflow-verification-application"
        security_group_id = "sg-aaa"
        runtime_env       = {}
      }
    }
  }
  expect_failures = [var.services]
}

run "rejects_any_search_database_secret" {
  command = plan
  module {
    source = "../../modules/split_runtime"
  }
  variables {
    services = {
      search = {
        ami_id              = "ami-1abcd"
        image               = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-search@sha256:${sha256("search-fixture")}"
        profile_name        = "bidflow-verification-search-split"
        security_group_id   = "sg-aaa"
        runtime_env         = {}
        database_secret_arn = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-database-Ab0123"
      }
    }
  }
  expect_failures = [var.services]
}
