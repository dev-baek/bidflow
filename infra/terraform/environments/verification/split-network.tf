variable "enable_split_network" {
  description = "Prepares dedicated security groups in the verification VPC. Does not attach or start any instance."
  type        = bool
  default     = false
}

output "split_security_group_ids" {
  value = module.network.split_security_group_ids
}
