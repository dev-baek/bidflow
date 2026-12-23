package com.bidflow.catalog;

import org.flywaydb.core.Flyway;

public final class LocalSplitActivityFixture {
    private LocalSplitActivityFixture() {}

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("migrate")) {
            migrate("bidflow", "bidflow_auction_owner", "AUCTION_OWNER_PASSWORD", "classpath:db/migration");
            migrate("bidflow_catalog", "bidflow_catalog_owner", "CATALOG_OWNER_PASSWORD", "classpath:db/catalog");
            return;
        }
        var app = CatalogApplication.application();
        app.addInitializers(context -> CatalogApplication.requireLocal(context.getEnvironment()));
        app.run(args);
    }

    private static void migrate(String database, String owner, String passwordVariable, String location) {
        Flyway.configure()
                .dataSource("jdbc:postgresql://127.0.0.1:16432/" + database, owner, System.getenv(passwordVariable))
                .locations(location)
                .load()
                .migrate();
    }
}
