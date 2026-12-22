rootProject.name = "bidflow-backend"

mapOf(
    "runtime" to "services/auction/runtime",
    "adapters" to "services/auction/adapters",
    "catalog-runtime" to "services/catalog/runtime",
    "search-runtime" to "services/search/runtime",
    "search-query" to "services/search/query",
    "domain" to "shared/domain",
    "application" to "shared/application",
    "event-contract" to "shared/event-contract",
    "listing-io" to "shared/listing-io",
).forEach { (name, directory) ->
    include(name)
    project(":$name").projectDir = file(directory)
}
