variable "split_private_deployment" {
  description = "Opt-in held split deployment. Prepares private routing and zero-capacity ASGs; does not cut over public traffic."
  type = object({
    ami_id          = string
    auction_image   = string
    dns_suffix      = string
    hosted_zone_id  = string
    certificate_arn = string
  })
  default = null

  validation {
    condition     = var.split_private_deployment == null || local.split_private_dependencies
    error_message = "Held split deployment requires split networking, service-specific secrets, and both Catalog and Search image digests."
  }
}

locals {
  split_private_dependencies = (
    var.enable_split_network && local.split_runtime_dependencies_enabled &&
    var.split_runtime_secret_arns != null && toset(keys(var.split_service_images)) == toset(["catalog", "search"])
  )
  split_private_enabled = var.split_private_deployment != null && local.split_private_dependencies
  split_private_images  = local.split_private_enabled ? merge(var.split_service_images, { auction = var.split_private_deployment.auction_image }) : {}
  # Derive the boot origins from the same suffix without depending on the ALB that needs the boot templates.
  split_boot_origins = { for service in keys(local.split_private_images) : service => "https://${service}.${var.split_private_deployment.dns_suffix}" }
  split_msk_env      = { BIDFLOW_MSK_BOOTSTRAP_SERVERS = module.managed_kafka.bootstrap_brokers_sasl_iam }
  split_runtime_env = local.split_private_enabled ? {
    auction = merge(local.split_msk_env, {
      BIDFLOW_CATALOG_AWS_ORIGIN        = local.split_boot_origins.catalog
      BIDFLOW_CATALOG_AWS_IMAGES_BUCKET = one(module.listing_images[*].bucket_name)
      BIDFLOW_COGNITO_CLIENT_ID         = local.cognito_public_config.client_id
      BIDFLOW_COGNITO_ISSUER_URI        = local.cognito_public_config.issuer_uri
      BIDFLOW_SEARCH_AWS_ORIGIN         = local.split_boot_origins.search
      BIDFLOW_VERIFICATION_WEB_ORIGIN   = "https://${module.web_delivery.cloudfront_domain_name}"
    })
    catalog = merge(local.split_msk_env, {
      BIDFLOW_CATALOG_AWS_AUCTION_ORIGIN = local.split_boot_origins.auction
      BIDFLOW_CATALOG_AWS_IMAGES_BUCKET  = one(module.listing_images[*].bucket_name)
    })
    search = merge(local.split_msk_env, {
      BIDFLOW_SEARCH_AWS_ENDPOINT = "https://${module.managed_opensearch.endpoint}"
    })
  } : {}
}

module "split_runtime" {
  source = "../../modules/split_runtime"
  count  = local.split_private_enabled ? 1 : 0

  account_id       = var.expected_account_id
  started_services = local.split_started_services
  placement = {
    vpc_id     = module.network.vpc_id
    subnet_ids = module.network.application_subnet_ids
  }
  services = {
    for service, image in local.split_effective_images : service => {
      ami_id              = var.split_private_deployment.ami_id
      image               = image
      profile_name        = module.iam.split_runtime_instance_profile_names[service]
      security_group_id   = module.network.split_security_group_ids[service]
      runtime_env         = local.split_runtime_env[service]
      runtime_secret_arn  = service == "search" ? null : var.split_runtime_secret_arns["${service}-runtime"]
      database_secret_arn = service == "search" ? null : var.split_runtime_secret_arns["${service}-database"]
      database_host       = service == "search" ? null : module.private_rds.endpoint
      database_port       = service == "search" ? null : module.private_rds.port
      redis_secret_arn    = service == "auction" ? module.managed_redis.secret_arn : null
      redis_host          = service == "auction" ? module.managed_redis.endpoint : null
    }
  }

  depends_on = [
    terraform_data.verification_guard, data.aws_autoscaling_group.before_split_start,
    data.aws_autoscaling_groups.legacy_before_split_start, data.aws_instances.legacy_before_split_start,
  ]
}

module "private_edge" {
  source = "../../modules/private_edge"
  count  = local.split_private_enabled ? 1 : 0

  account_id = var.expected_account_id
  subnet_ids = module.network.application_subnet_ids
  alb_sg_id  = module.network.split_security_group_ids.alb
  routing = {
    dns_suffix      = var.split_private_deployment.dns_suffix
    certificate_arn = var.split_private_deployment.certificate_arn
    targets         = { for service, target in module.split_runtime[0].prepared_services : service => target.target_group_arn }
  }
  registration = {
    vpc_id         = module.network.vpc_id
    hosted_zone_id = var.split_private_deployment.hosted_zone_id
    asg_names      = { for service, target in module.split_runtime[0].prepared_services : service => target.asg_name }
  }
}

output "split_private_origins" {
  description = "Internal HTTPS origins for held verification deployment, not browser configuration."
  value       = local.split_private_enabled ? module.private_edge[0].origins : {}
}
