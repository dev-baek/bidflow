variable "service" {
  type    = string
  default = ""
}

locals {
  account_id = "123456789012"
  services   = toset(["auction", "catalog", "search"])
}

module "split_runtime" {
  source    = "../../../../../modules/split_runtime"
  count     = 1
  providers = { aws = aws }

  account_id = local.account_id
  placement = {
    vpc_id     = "vpc-abc"
    subnet_ids = ["subnet-abc", "subnet-def"]
  }
  services = {
    for service in local.services : service => {
      ami_id              = "ami-abcd"
      image               = "${local.account_id}.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-${service == "auction" ? "application" : service}@sha256:${sha256(service == var.service ? "previous-${service}" : service)}"
      profile_name        = "bidflow-verification-${service}-split"
      security_group_id   = "sg-abc"
      runtime_env         = {}
      runtime_secret_arn  = service == "search" ? null : "arn:aws:secretsmanager:ap-northeast-1:${local.account_id}:secret:bidflow-verification/${service}-runtime-Ab0123"
      database_secret_arn = service == "search" ? null : "arn:aws:secretsmanager:ap-northeast-1:${local.account_id}:secret:bidflow-verification/${service}-database-Ab0123"
      database_host       = service == "search" ? null : "fixture.example.test"
      database_port       = service == "search" ? null : 5432
      redis_secret_arn    = service == "auction" ? "arn:aws:secretsmanager:ap-northeast-1:${local.account_id}:secret:bidflow-verification/redis-Ab0123" : null
      redis_host          = service == "auction" ? "fixture.cache.amazonaws.com" : null
    }
  }
}

output "digests" {
  value = { for service, group in module.split_runtime[0].prepared_services : service => group.image_digest }
}
