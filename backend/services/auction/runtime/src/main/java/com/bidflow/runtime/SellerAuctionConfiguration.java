package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcSellerAuctions;
import com.bidflow.application.storage.ObjectStorage;
import java.time.Clock;
import java.util.Optional;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
class SellerAuctionConfiguration {
    @Bean
    JdbcSellerAuctions sellerAuctions(JdbcTemplate jdbc, TransactionTemplate transaction, Clock clock) {
        return new JdbcSellerAuctions(jdbc, transaction, clock);
    }

    @Bean
    SellerProductEditUseCase sellerProductEditUseCase(JdbcSellerAuctions auctions, MemberAccounts members,
                                                    Clock clock, Optional<CatalogPublicAuctionRoute> catalog,
                                                    ObjectStorage storage) {
        return new SellerProductEditUseCase(auctions, members, clock, catalog, storage);
    }
}
