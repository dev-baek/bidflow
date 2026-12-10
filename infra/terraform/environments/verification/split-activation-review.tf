variable "split_activation_review" {
  description = "Reviewed evidence references for the current held release; never authorizes starting instances or changing public targets."
  type = object({
    release_fingerprint = string
    approval_ref        = string
    evidence            = map(string)
  })
  default = null

  validation {
    condition = var.split_activation_review == null ? true : try(
      local.split_private_enabled &&
      var.split_activation_review.release_fingerprint == local.split_release_fingerprint &&
      can(regex("^https://github\\.com/dev-baek/bidflow/issues/356#issuecomment-[1-9][0-9]*$", var.split_activation_review.approval_ref)) &&
      toset(keys(var.split_activation_review.evidence)) == toset(["database", "messaging", "tls_dns", "runtime", "cutover"]) &&
      alltrue([for hash in values(var.split_activation_review.evidence) : can(regex("^[0-9a-f]{64}$", hash))]),
      false,
    )
    error_message = "A candidate requires the current held release fingerprint, a #356 review reference, and SHA-256 references for all five evidence files."
  }
}

locals {
  split_release_fingerprint = local.split_private_enabled ? sha256(jsonencode({
    version         = 1
    account_id      = var.expected_account_id
    region          = var.region
    image_uris      = local.split_private_images
    private_edge    = var.split_private_deployment
    runtime_secrets = var.split_runtime_secret_arns
    public_api_fqdn = var.verification_api_fqdn
    public_cert_arn = var.alb_certificate_arn
    cognito_domain  = var.cognito_domain_prefix
    vpc_cidr        = var.vpc_cidr
    nat_enabled     = var.enable_nat_gateway
  })) : null
}

output "split_release_fingerprint" {
  description = "SHA-256 of the held release inputs, not proof of applied AWS resources."
  value       = local.split_release_fingerprint
}

output "split_deployment_stage" {
  description = "Requested stage, not proof of live capacity or readiness."
  value = (
    !local.split_private_enabled ? "legacy" :
    local.split_transaction_start_requested ? "private-auction-catalog" :
    local.split_search_start_requested ? "private-search" :
    var.split_activation_review == null ? "held" : "activation-candidate"
  )
}
