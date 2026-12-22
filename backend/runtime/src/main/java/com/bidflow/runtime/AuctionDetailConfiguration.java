package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionDetailSnapshotReader;
import com.bidflow.adapters.persistence.JdbcAuctionWatchlist;
import com.bidflow.adapters.persistence.JdbcMyBidHistoryReader;
import com.bidflow.adapters.persistence.JdbcMySalesHistoryReader;
import com.bidflow.adapters.persistence.JdbcPrivateAuctionOutcomeReader;
import com.bidflow.adapters.persistence.JdbcPublicAuctionImageReader;
import com.bidflow.application.auction.AuctionDetailSnapshotReader;
import com.bidflow.application.auction.AuctionWatchlist;
import com.bidflow.application.auction.MyBidHistoryReader;
import com.bidflow.application.auction.MySalesHistoryReader;
import com.bidflow.application.auction.PrivateAuctionOutcomeReader;
import com.bidflow.application.auction.PublicAuctionImages;
import com.bidflow.application.storage.ObjectStorage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
class AuctionDetailConfiguration {
    @Bean
    PublicAuctionImages publicAuctionImages(JdbcTemplate jdbc, ObjectStorage storage) {
        return new PublicAuctionImages(new JdbcPublicAuctionImageReader(jdbc), storage);
    }

    @Bean
    @Profile("local & catalog-creation & !verification & !msk & !catalog-aws")
    CatalogPublicAuctionRoute localCatalogImages(JdbcTemplate jdbc, ObjectMapper mapper,
                                         @Value("${bidflow.catalog.images-port:8082}") int port,
                                         @Value("${bidflow.catalog.cutover-secret:}") String secret) {
        return new CatalogPublicAuctionRoute(new JdbcPublicAuctionImageReader(jdbc), mapper, port, secret);
    }

    @Bean
    @Profile("catalog-aws")
    CatalogPublicAuctionRoute awsCatalogImages(JdbcTemplate jdbc, ObjectMapper mapper, CatalogRegistrationRoute registration) {
        return new CatalogPublicAuctionRoute(new JdbcPublicAuctionImageReader(jdbc), mapper, registration.destination());
    }

    @Bean
    AuctionDetailSnapshotReader auctionDetailSnapshotReader(JdbcTemplate jdbc) {
        return new JdbcAuctionDetailSnapshotReader(jdbc);
    }

    @Bean
    MyBidHistoryReader myBidHistoryReader(JdbcTemplate jdbc) {
        return new JdbcMyBidHistoryReader(jdbc);
    }

    @Bean
    AuctionWatchlist auctionWatchlist(JdbcTemplate jdbc) {
        return new JdbcAuctionWatchlist(jdbc);
    }

    @Bean
    MySalesHistoryReader mySalesHistoryReader(JdbcTemplate jdbc) {
        return new JdbcMySalesHistoryReader(jdbc);
    }

    @Bean
    PrivateAuctionOutcomeReader privateAuctionOutcomeReader(JdbcTemplate jdbc) {
        return new JdbcPrivateAuctionOutcomeReader(jdbc);
    }
}
