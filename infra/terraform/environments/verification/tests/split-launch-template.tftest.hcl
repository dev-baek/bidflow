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
    condition     = length(aws_launch_template.service) == 0 && length(output.prepared_services) == 0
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
  assert {
    condition     = length(output.prepared_services) == 0
    error_message = "Launch templates alone must not add an ASG or target group."
  }
}

run "prepares_held_groups_and_uses_each_runtime_readiness_port" {
  command = apply
  module {
    source = "../../modules/split_runtime"
  }
  override_resource {
    target = aws_launch_template.service["auction"]
    values = { id = "lt-0011223344556677", latest_version = 2 }
  }
  override_resource {
    target = aws_launch_template.service["catalog"]
    values = { id = "lt-1011223344556677", latest_version = 3 }
  }
  override_resource {
    target = aws_launch_template.service["search"]
    values = { id = "lt-2011223344556677", latest_version = 5 }
  }
  variables {
    placement = {
      vpc_id     = "vpc-abc123"
      subnet_ids = ["subnet-abc123", "subnet-def456"]
    }
    services = {
      auction = {
        ami_id              = "ami-1abcd"
        image               = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-application@sha256:${sha256("auction-fixture")}"
        profile_name        = "bidflow-verification-auction-split"
        security_group_id   = "sg-ccc"
        runtime_secret_arn  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-runtime-Ab0123"
        database_secret_arn = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-database-Ab0123"
        database_host       = "fixture.demo.ap-northeast-1.rds.amazonaws.com"
        database_port       = 5432
        redis_secret_arn    = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/redis-Ab0123"
        redis_host          = "fixture.cache.amazonaws.com"
        runtime_env         = {}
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
      catalog = {
        ami_id              = "ami-1abcd"
        image               = "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-catalog@sha256:${sha256("catalog-fixture")}"
        profile_name        = "bidflow-verification-catalog-split"
        security_group_id   = "sg-aaa"
        runtime_secret_arn  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
        database_secret_arn = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
        database_host       = "fixture.demo.ap-northeast-1.rds.amazonaws.com"
        database_port       = 5432
        runtime_env         = {}
      }
    }
  }
  assert {
    condition = toset(keys(output.prepared_services)) == toset(["auction", "catalog", "search"]) && alltrue([
      for name, group in aws_autoscaling_group.service :
      group.min_size == 0 && group.max_size == 0 && group.desired_capacity == 0 &&
      group.health_check_type == "EC2" && length(group.target_group_arns) == 0 &&
      toset(group.vpc_zone_identifier) == var.placement.subnet_ids &&
      group.launch_template[0].id == output.launch_templates[name].id &&
      group.launch_template[0].version == tostring(output.launch_templates[name].version) &&
      output.prepared_services[name].image_digest == split("@", jsondecode(base64decode(regex(
        "config=.+?'([A-Za-z0-9+/=]+)'",
        base64decode(aws_launch_template.service[name].user_data),
      )[0])).image)[1]
    ])
    error_message = "Held ASGs must stay at zero and record their own pinned template's image digest without attaching early."
  }
  assert {
    condition = alltrue([
      for name, target in aws_lb_target_group.service :
      target.target_type == "instance" && target.protocol == "HTTP" &&
      target.vpc_id == var.placement.vpc_id && target.port == output.launch_templates[name].port &&
      target.health_check[0].port == "traffic-port" &&
      target.health_check[0].path == output.launch_templates[name].readiness_path &&
      target.health_check[0].matcher == "200" &&
      output.prepared_services[name].target_group_arn == target.arn &&
      output.prepared_services[name].asg_name == aws_autoscaling_group.service[name].name
    ])
    error_message = "Each future listener must get the matching ASG/target pair and its exact readiness port and path."
  }
}

run "rejects_duplicate_placement_subnets" {
  command = plan
  module {
    source = "../../modules/split_runtime"
  }
  variables {
    placement = {
      vpc_id     = "vpc-abc123"
      subnet_ids = ["subnet-abc123", "subnet-abc123"]
    }
  }
  expect_failures = [var.placement]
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
