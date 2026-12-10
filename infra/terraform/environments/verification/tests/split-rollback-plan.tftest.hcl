mock_provider "aws" {
  alias = "rollback"
  mock_resource "aws_launch_template" {
    defaults = { id = "lt-0011223344556677", latest_version = 1 }
  }
}

run "baseline" {
  command   = apply
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
}

run "auction_rollback" {
  command   = plan
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
  variables {
    service = "auction"
  }
}

run "catalog_rollback" {
  command   = plan
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
  variables {
    service = "catalog"
  }
}

run "apply_auction_rollback" {
  command   = apply
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
  variables {
    service = "auction"
  }
  assert {
    condition = (
      output.digests.auction == "sha256:${sha256("previous-auction")}" &&
      output.digests.catalog == run.baseline.digests.catalog &&
      output.digests.search == run.baseline.digests.search
    )
    error_message = "The mock Auction rollback must touch only the Auction image."
  }
}

run "restore_baseline_before_catalog" {
  command   = apply
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
}

run "apply_catalog_rollback" {
  command   = apply
  providers = { aws = aws.rollback }
  module {
    source = "./tests/fixtures/split-rollback"
  }
  variables {
    service = "catalog"
  }
  assert {
    condition = (
      output.digests.catalog == "sha256:${sha256("previous-catalog")}" &&
      output.digests.auction == run.baseline.digests.auction &&
      output.digests.search == run.baseline.digests.search
    )
    error_message = "The mock Catalog rollback must touch only the Catalog image."
  }
}
