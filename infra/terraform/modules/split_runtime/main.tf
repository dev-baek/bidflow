variable "account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "The split runtime requires the verification account ID."
  }
}

variable "services" {
  description = "Explicit split launch-template inputs. The separate Search start input defaults to false."
  type = map(object({
    ami_id              = string
    image               = string
    profile_name        = string
    security_group_id   = string
    runtime_env         = map(string)
    runtime_secret_arn  = optional(string)
    database_secret_arn = optional(string)
    database_host       = optional(string)
    database_port       = optional(number)
    redis_secret_arn    = optional(string)
    redis_host          = optional(string)
  }))
  default  = {}
  nullable = false

  validation {
    condition = alltrue([for service, config in var.services :
      contains(["auction", "catalog", "search"], service) &&
      can(regex("^ami-[0-9a-f]+$", config.ami_id)) &&
      can(regex("^sg-[0-9a-f]+$", config.security_group_id)) &&
      config.profile_name == "bidflow-verification-${service}-split" &&
      try(split("@", config.image)[0] == "${var.account_id}.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service == "auction" ? "application" : service}", false) &&
      can(regex("^[^@]+@sha256:[0-9a-f]{64}$", config.image))
    ])
    error_message = "Each split service needs its own approved ECR digest, EC2 profile, AMI and security group."
  }

  validation {
    condition = alltrue([for service, config in var.services :
      (service == "search" ? (
        config.runtime_secret_arn == null && config.database_secret_arn == null &&
        config.database_host == null && config.database_port == null
        ) : (
        can(regex("^arn:aws:secretsmanager:ap-northeast-1:${var.account_id}:secret:bidflow-verification/${service}-runtime-[A-Za-z0-9]{6}$", config.runtime_secret_arn)) &&
        can(regex("^arn:aws:secretsmanager:ap-northeast-1:${var.account_id}:secret:bidflow-verification/${service}-database-[A-Za-z0-9]{6}$", config.database_secret_arn)) &&
        config.database_host != null && config.database_port != null
      )) &&
      (service == "auction" ? (
        can(regex("^arn:aws:secretsmanager:ap-northeast-1:${var.account_id}:secret:bidflow-verification/redis-[A-Za-z0-9]{6}$", config.redis_secret_arn)) &&
        config.redis_host != null
      ) : (config.redis_secret_arn == null && config.redis_host == null))
    ])
    error_message = "Only Auction and Catalog may receive their own DB and runtime Secret references; Redis belongs only to Auction."
  }
}

locals {
  service_ports = { auction = 8080, catalog = 8082, search = 8080 }
}

resource "aws_launch_template" "service" {
  for_each      = var.services
  name_prefix   = "bidflow-verification-${each.key}-split-"
  image_id      = each.value.ami_id
  instance_type = "t4g.small"
  user_data = base64encode(templatefile("${path.module}/user-data.sh.tftpl", {
    config_base64 = base64encode(jsonencode({
      service             = each.key
      image               = each.value.image
      runtime_env         = each.value.runtime_env
      runtime_secret_arn  = each.value.runtime_secret_arn
      database_secret_arn = each.value.database_secret_arn
      database_host       = each.value.database_host
      database_port       = each.value.database_port
      redis_secret_arn    = each.value.redis_secret_arn
      redis_host          = each.value.redis_host
    }))
  }))

  iam_instance_profile {
    name = each.value.profile_name
  }

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 2
  }

  network_interfaces {
    associate_public_ip_address = false
    delete_on_termination       = true
    security_groups             = [each.value.security_group_id]
  }

  block_device_mappings {
    device_name = "/dev/xvda"
    ebs {
      delete_on_termination = true
      encrypted             = true
      volume_size           = 20
      volume_type           = "gp3"
    }
  }
}

output "launch_templates" {
  value = { for service, template in aws_launch_template.service : service => {
    id             = template.id
    version        = template.latest_version
    port           = local.service_ports[service]
    readiness_path = local.readiness_path
  } }
}
