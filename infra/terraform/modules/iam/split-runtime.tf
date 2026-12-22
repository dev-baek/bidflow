variable "split_runtime" {
  description = "Resources used by the three split EC2 roles. Null preserves legacy IAM."
  type = object({
    ecr_repository_arns   = map(string)
    secret_arns           = map(string)
    image_bucket_arn      = string
    msk_cluster_arn       = string
    opensearch_domain_arn = string
  })
  default = null

  validation {
    condition = var.split_runtime == null ? true : try(alltrue([
      toset(keys(var.split_runtime.ecr_repository_arns)) == toset(["auction", "catalog", "search"]),
      var.split_runtime.ecr_repository_arns["auction"] == "arn:aws:ecr:${var.region}:${var.account_id}:repository/${local.resource_prefix}-application",
      var.split_runtime.ecr_repository_arns["catalog"] == "arn:aws:ecr:${var.region}:${var.account_id}:repository/${local.resource_prefix}-catalog",
      var.split_runtime.ecr_repository_arns["search"] == "arn:aws:ecr:${var.region}:${var.account_id}:repository/${local.resource_prefix}-search",
      var.split_runtime.image_bucket_arn == "arn:aws:s3:::${local.resource_prefix}-${var.account_id}-images",
      var.split_runtime.opensearch_domain_arn == "arn:aws:es:${var.region}:${var.account_id}:domain/${local.resource_prefix}-search",
      can(regex("^arn:aws:kafka:${var.region}:${var.account_id}:cluster/${local.resource_prefix}-kafka/[A-Za-z0-9-]+$", var.split_runtime.msk_cluster_arn)),
      toset(keys(var.split_runtime.secret_arns)) == toset(["auction-runtime", "auction-database", "catalog-runtime", "catalog-database", "redis"]),
      alltrue([for name, arn in var.split_runtime.secret_arns :
        can(regex("^arn:aws:secretsmanager:${var.region}:${var.account_id}:secret:${local.resource_prefix}/${name}-[A-Za-z0-9]{6}$", arn))
      ])
    ]), false)
    error_message = "Split roles require the exact approved service repositories, runtime Secrets and verification resources."
  }
}

locals {
  split_runtime_contract = {
    auction = {
      read    = ["bid-command", "bid-event", "auction-creation-command"]
      write   = ["bid-command", "bid-event", "bid-command.DLT", "bid-event.DLT", "auction-creation-command.DLT", "auction-creation-result", "search-state-event"]
      groups  = ["bid-settlement", "realtime-projection", "auction-finalization", "auction-notifications", "auction-catalog-creation"]
      secrets = ["auction-runtime", "auction-database", "redis"]
    }
    catalog = {
      read    = ["auction-creation-result"]
      write   = ["auction-creation-command", "auction-creation-result.DLT"]
      groups  = ["catalog-auction-result"]
      secrets = ["catalog-runtime", "catalog-database"]
    }
    search = {
      read    = ["search-state-event"]
      write   = []
      groups  = ["search-service-v1"]
      secrets = []
    }
  }
  split_runtime_roles = var.split_runtime == null ? {} : local.split_runtime_contract
}

resource "aws_iam_role" "split_runtime" {
  for_each           = local.split_runtime_roles
  name               = "${local.resource_prefix}-${each.key}-split"
  assume_role_policy = data.aws_iam_policy_document.application_trust.json
}

resource "aws_iam_instance_profile" "split_runtime" {
  for_each = local.split_runtime_roles
  name     = aws_iam_role.split_runtime[each.key].name
  role     = aws_iam_role.split_runtime[each.key].name
}

resource "aws_iam_role_policy" "split_runtime" {
  for_each = local.split_runtime_roles
  name     = "${local.resource_prefix}-${each.key}-split-runtime"
  role     = aws_iam_role.split_runtime[each.key].name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([
      { Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = ["*"] },
      {
        Effect   = "Allow"
        Action   = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
        Resource = [var.split_runtime.ecr_repository_arns[each.key]]
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = ["${local.log_group_arn}:log-stream:${each.key}-*"]
      },
      {
        Effect   = "Allow"
        Action   = concat(["kafka-cluster:Connect", "kafka-cluster:DescribeCluster"], length(each.value.write) > 0 ? ["kafka-cluster:WriteDataIdempotently"] : [])
        Resource = [var.split_runtime.msk_cluster_arn]
      },
      {
        Effect   = "Allow"
        Action   = ["kafka-cluster:DescribeTopic", "kafka-cluster:ReadData"]
        Resource = [for topic in each.value.read : "${replace(var.split_runtime.msk_cluster_arn, ":cluster/", ":topic/")}/${topic}"]
      },
      {
        Effect   = "Allow"
        Action   = ["kafka-cluster:DescribeGroup", "kafka-cluster:AlterGroup"]
        Resource = [for group in each.value.groups : "${replace(var.split_runtime.msk_cluster_arn, ":cluster/", ":group/")}/${group}"]
      },
      ], length(each.value.write) == 0 ? [] : [
      {
        Effect   = "Allow"
        Action   = ["kafka-cluster:DescribeTopic", "kafka-cluster:WriteData"]
        Resource = [for topic in each.value.write : "${replace(var.split_runtime.msk_cluster_arn, ":cluster/", ":topic/")}/${topic}"]
      },
      {
        # AWS's scoped-topic idempotency workaround; does not grant writes to any other topic.
        Effect   = "Allow"
        Action   = ["kafka-cluster:DescribeTopic", "kafka-cluster:WriteData"]
        Resource = ["${replace(var.split_runtime.msk_cluster_arn, ":cluster/", ":transactional-id/")}/*"]
      },
      ], length(each.value.secrets) == 0 ? [] : [
      {
        Effect   = "Allow"
        Action   = ["secretsmanager:GetSecretValue"]
        Resource = [for name in each.value.secrets : var.split_runtime.secret_arns[name]]
      },
      ], each.key == "search" ? [] : [
      { Effect = "Allow", Action = ["s3:ListBucket"], Resource = [var.split_runtime.image_bucket_arn] },
      {
        Effect   = "Allow"
        Action   = each.key == "catalog" ? ["s3:GetObject", "s3:PutObject"] : ["s3:GetObject"]
        Resource = ["${var.split_runtime.image_bucket_arn}/products/*"]
      },
      ], each.key != "search" ? [] : [
      {
        Effect   = "Allow"
        Action   = ["es:ESHttpGet"]
        Resource = ["${var.split_runtime.opensearch_domain_arn}/_alias/bidflow-search-read,bidflow-search-write"]
      },
      {
        Effect   = "Allow"
        Action   = ["es:ESHttpPost"]
        Resource = ["${var.split_runtime.opensearch_domain_arn}/bidflow-search-read/_search"]
      },
      {
        Effect   = "Allow"
        Action   = ["es:ESHttpPut"]
        Resource = ["${var.split_runtime.opensearch_domain_arn}/bidflow-search-write/_doc/*"]
      },
    ])
  })
}

output "split_runtime_instance_profile_names" {
  value      = { for service, profile in aws_iam_instance_profile.split_runtime : service => profile.name }
  depends_on = [aws_iam_role_policy.split_runtime]
}
