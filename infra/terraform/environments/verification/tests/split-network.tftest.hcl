mock_provider "aws" {}

variables {
  availability_zones = ["ap-northeast-1a", "ap-northeast-1c"]
  vpc_cidr           = "10.40.0.0/16"
}

run "default_keeps_split_network_off" {
  command = plan
  module {
    source = "../../modules/network"
  }
  assert {
    condition     = length(aws_security_group.split) == 0 && length(aws_vpc_security_group_ingress_rule.split) == 0 && length(aws_vpc_security_group_egress_rule.split) == 0 && length(aws_vpc_security_group_egress_rule.split_bootstrap_https) == 0
    error_message = "Default configuration must not change the legacy network."
  }
}

run "public_preparation_connects_only_the_auction_port" {
  command = apply
  module {
    source = "../../modules/network"
  }
  variables {
    enable_split_network        = true
    enable_split_public_auction = true
  }
  assert {
    condition = (
      aws_vpc_security_group_ingress_rule.auction_from_public_alb[0].referenced_security_group_id == output.security_group_ids.alb &&
      aws_vpc_security_group_ingress_rule.auction_from_public_alb[0].security_group_id == output.split_security_group_ids.auction &&
      aws_vpc_security_group_ingress_rule.auction_from_public_alb[0].cidr_ipv4 == null &&
      aws_vpc_security_group_ingress_rule.auction_from_public_alb[0].from_port == 8080 &&
      aws_vpc_security_group_egress_rule.public_alb_to_auction[0].security_group_id == output.security_group_ids.alb &&
      aws_vpc_security_group_egress_rule.public_alb_to_auction[0].referenced_security_group_id == output.split_security_group_ids.auction &&
      aws_vpc_security_group_egress_rule.public_alb_to_auction[0].to_port == 8080
    )
    error_message = "Public ALB can only reach the split Auction SG on 8080, not Catalog or Search."
  }
}

run "held_network_isolates_each_split_service" {
  command = apply
  module {
    source = "../../modules/network"
  }
  variables {
    enable_split_network = true
  }
  assert {
    condition     = length(aws_vpc_security_group_ingress_rule.auction_from_public_alb) == 0 && length(aws_vpc_security_group_egress_rule.public_alb_to_auction) == 0
    error_message = "Held split deployment does not open a public ALB path by itself."
  }
  assert {
    condition = toset(keys(output.split_security_group_ids)) == toset(["alb", "auction", "catalog", "search"]) && (
      aws_vpc_security_group_ingress_rule.split["auction-alb"].from_port == 443 &&
      aws_vpc_security_group_ingress_rule.split["catalog-alb"].from_port == 443 &&
      aws_vpc_security_group_ingress_rule.split["alb-auction"].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.split["alb-catalog"].from_port == 8082 &&
      aws_vpc_security_group_ingress_rule.split["alb-search"].from_port == 8080
    )
    error_message = "Only Auction and Catalog can call the private ALB, and targets must accept their own app port."
  }
  assert {
    condition = toset(keys(aws_vpc_security_group_ingress_rule.split)) == toset([
      "auction-alb", "catalog-alb", "alb-auction", "alb-catalog", "alb-search",
      "auction-postgres", "catalog-postgres", "auction-redis",
      "auction-kafka", "catalog-kafka", "search-kafka", "search-opensearch",
      ]) && alltrue([
      for key, ingress in aws_vpc_security_group_ingress_rule.split :
      ingress.cidr_ipv4 == null &&
      ingress.referenced_security_group_id == aws_vpc_security_group_egress_rule.split[key].security_group_id &&
      ingress.security_group_id == aws_vpc_security_group_egress_rule.split[key].referenced_security_group_id &&
      ingress.from_port == aws_vpc_security_group_egress_rule.split[key].from_port &&
      ingress.from_port == ingress.to_port
    ])
    error_message = "Each approved edge needs paired SG references, without CIDR ingress or an extra data path."
  }
  assert {
    condition     = aws_vpc_security_group_ingress_rule.split["search-opensearch"].security_group_id == output.security_group_ids.opensearch && aws_vpc_security_group_ingress_rule.split["auction-redis"].security_group_id == output.security_group_ids.redis && aws_vpc_security_group_ingress_rule.split["catalog-postgres"].security_group_id == output.security_group_ids.postgres && aws_vpc_security_group_ingress_rule.split["search-kafka"].security_group_id == output.security_group_ids.kafka
    error_message = "Split service rules must attach to the existing managed backend groups."
  }
  assert {
    condition = toset(keys(aws_vpc_security_group_egress_rule.split_bootstrap_https)) == toset(["auction", "catalog", "search"]) && alltrue([
      for service, rule in aws_vpc_security_group_egress_rule.split_bootstrap_https :
      rule.security_group_id == output.split_security_group_ids[service] &&
      rule.ip_protocol == "tcp" && rule.from_port == 443 && rule.to_port == 443
    ])
    error_message = "Only runtime groups need outbound HTTPS for bootstrap, not the private ALB."
  }
}
