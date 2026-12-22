mock_provider "aws" {
  mock_data "aws_partition" {
    defaults = { partition = "aws" }
  }
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
}

variables {
  account_id               = "123456789012"
  region                   = "ap-northeast-1"
  github_oidc_provider_arn = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
}

run "default_leaves_existing_iam_unchanged" {
  command = plan
  module {
    source = "../../modules/iam"
  }
  assert {
    condition     = length(aws_iam_role.split_runtime) == 0 && length(output.split_runtime_instance_profile_names) == 0
    error_message = "The default must not add service roles or instance profiles."
  }
}

run "split_roles_are_granted_only_their_service_resources" {
  command = plan
  module {
    source = "../../modules/iam"
  }
  variables {
    split_runtime = {
      ecr_repository_arns = {
        auction = "arn:aws:ecr:ap-northeast-1:123456789012:repository/bidflow-verification-application"
        catalog = "arn:aws:ecr:ap-northeast-1:123456789012:repository/bidflow-verification-catalog"
        search  = "arn:aws:ecr:ap-northeast-1:123456789012:repository/bidflow-verification-search"
      }
      secret_arns = {
        auction-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-runtime-Ab0123"
        auction-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/auction-database-Ab0123"
        catalog-runtime  = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-runtime-Ab0123"
        catalog-database = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/catalog-database-Ab0123"
        redis            = "arn:aws:secretsmanager:ap-northeast-1:123456789012:secret:bidflow-verification/redis-Ab0123"
      }
      image_bucket_arn      = "arn:aws:s3:::bidflow-verification-123456789012-images"
      msk_cluster_arn       = "arn:aws:kafka:ap-northeast-1:123456789012:cluster/bidflow-verification-kafka/00aabbcc-1"
      opensearch_domain_arn = "arn:aws:es:ap-northeast-1:123456789012:domain/bidflow-verification-search"
    }
  }
  assert {
    condition = alltrue([
      for service in ["auction", "catalog", "search"] :
      aws_iam_role.split_runtime[service].name == "bidflow-verification-${service}-split" &&
      aws_iam_instance_profile.split_runtime[service].role == aws_iam_role.split_runtime[service].name
    ])
    error_message = "Every service must attach its own EC2 instance profile."
  }
  assert {
    condition = toset(flatten([for entry in jsondecode(aws_iam_role_policy.split_runtime["search"].policy).Statement :
      entry.Action])) == toset([
      "ecr:GetAuthorizationToken", "ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer",
      "logs:CreateLogStream", "logs:PutLogEvents", "kafka-cluster:Connect", "kafka-cluster:DescribeCluster",
      "kafka-cluster:DescribeTopic", "kafka-cluster:ReadData", "kafka-cluster:DescribeGroup", "kafka-cluster:AlterGroup",
      "es:ESHttpGet", "es:ESHttpPost", "es:ESHttpPut"
    ])
    error_message = "Search must not inherit Secrets, S3, Kafka publishing or resource setup permissions."
  }
  assert {
    condition = toset(flatten([for entry in jsondecode(aws_iam_role_policy.split_runtime["search"].policy).Statement :
      entry.Resource if contains(entry.Action, "kafka-cluster:ReadData") || contains(entry.Action, "kafka-cluster:AlterGroup")
      || anytrue([for action in entry.Action : startswith(action, "es:")])])) == toset([
      "arn:aws:kafka:ap-northeast-1:123456789012:topic/bidflow-verification-kafka/00aabbcc-1/search-state-event",
      "arn:aws:kafka:ap-northeast-1:123456789012:group/bidflow-verification-kafka/00aabbcc-1/search-service-v1",
      "arn:aws:es:ap-northeast-1:123456789012:domain/bidflow-verification-search/_alias/bidflow-search-read,bidflow-search-write",
      "arn:aws:es:ap-northeast-1:123456789012:domain/bidflow-verification-search/bidflow-search-read/_search",
      "arn:aws:es:ap-northeast-1:123456789012:domain/bidflow-verification-search/bidflow-search-write/_doc/*"
    ])
    error_message = "Search permissions must be scoped to its public topic, own group and three index routes."
  }
  assert {
    condition = alltrue([
      for service, permitted in {
        auction = [var.split_runtime.secret_arns["auction-runtime"], var.split_runtime.secret_arns["auction-database"], var.split_runtime.secret_arns["redis"]]
        catalog = [var.split_runtime.secret_arns["catalog-runtime"], var.split_runtime.secret_arns["catalog-database"]]
        } : toset(flatten([
          for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
          entry.Resource if contains(entry.Action, "secretsmanager:GetSecretValue")
      ])) == toset(permitted)
    ])
    error_message = "Catalog and Auction may only fetch their own exact Secrets; neither can fetch the RDS master Secret."
  }
  assert {
    condition = alltrue([
      for service, topics in {
        auction = ["bid-command", "bid-event", "bid-command.DLT", "bid-event.DLT", "auction-creation-command.DLT", "auction-creation-result", "search-state-event"]
        catalog = ["auction-creation-command", "auction-creation-result.DLT"]
        } : toset(flatten([
          for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
          [for resource in entry.Resource : resource if strcontains(resource, ":topic/")]
          if contains(entry.Action, "kafka-cluster:WriteData")
          ])) == toset([for topic in topics :
      "arn:aws:kafka:ap-northeast-1:123456789012:topic/bidflow-verification-kafka/00aabbcc-1/${topic}"])
    ])
    error_message = "Every Kafka topic write, including the DLTs, must name its exact topic."
  }
  assert {
    condition = alltrue([
      for service in ["auction", "catalog", "search"] :
      contains(flatten([
        for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
        entry.Resource if contains(entry.Action, "kafka-cluster:AlterGroup")
      ]), "arn:aws:kafka:ap-northeast-1:123456789012:group/bidflow-verification-kafka/00aabbcc-1/auction-notifications") == (service == "auction")
    ])
    error_message = "Only the Auction runtime may join the auction notification consumer group."
  }
  assert {
    condition = toset(flatten([
      for policy in aws_iam_role_policy.split_runtime : [
        for entry in jsondecode(policy.policy).Statement : [
          for resource in entry.Resource : reverse(split("/", resource))[0] if strcontains(resource, ":topic/")
        ]
      ]
    ])) == toset(jsondecode(file("../../../kafka/split-topics.json")).topics)
    error_message = "The operator inventory must match the union of all exact split runtime topic ARNs."
  }
  assert {
    condition = alltrue([
      for service, repository in var.split_runtime.ecr_repository_arns :
      one(flatten([for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
      entry.Resource if contains(entry.Action, "ecr:BatchGetImage")])) == repository
    ])
    error_message = "Each role may pull only its own ECR repository."
  }
  assert {
    condition = alltrue([
      for service, actions in { auction = ["s3:GetObject"], catalog = ["s3:GetObject", "s3:PutObject"] } :
      toset(flatten([for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
        entry.Action if contains(entry.Resource, "${var.split_runtime.image_bucket_arn}/products/*")
      ])) == toset(actions) &&
      !anytrue(flatten([
        for entry in jsondecode(aws_iam_role_policy.split_runtime[service].policy).Statement :
        [for action in entry.Action : startswith(action, "es:") || contains([
          "s3:DeleteObject", "kafka-cluster:CreateTopic", "kafka-cluster:DeleteTopic",
          "kafka-cluster:AlterTransactionalId"
        ], action)]
      ]))
    ])
    error_message = "Image object access and Kafka runtime rights must not include data deletion or infrastructure setup."
  }
}
