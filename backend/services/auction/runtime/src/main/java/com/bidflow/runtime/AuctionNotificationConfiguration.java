package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcAuctionNotifications;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
class AuctionNotificationConfiguration {
    @Bean
    JdbcAuctionNotifications auctionNotifications(JdbcTemplate jdbc) {
        return new JdbcAuctionNotifications(jdbc);
    }
}
