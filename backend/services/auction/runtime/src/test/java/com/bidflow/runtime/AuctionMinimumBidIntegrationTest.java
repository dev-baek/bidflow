package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.adapters.persistence.RedisAuctionStateRepository;
import com.bidflow.adapters.persistence.RedisDirectBidProcessor;
import com.bidflow.application.auction.AuctionDetailSnapshot;
import com.bidflow.application.bid.AuctionRedisState;
import com.bidflow.application.bid.DirectBidCommand;
import com.bidflow.application.bid.DirectBidResultCode;
import com.bidflow.domain.listing.AuctionStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Tag("integration")
@Testcontainers
class AuctionMinimumBidIntegrationTest {
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final Instant START = NOW.minusSeconds(600);
    private static final Instant END = NOW.plusSeconds(600);
    private static final long VERSION = 3L;

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4.5-alpine"))
            .withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;
    private RedisAuctionStateRepository states;
    private RedisDirectBidProcessor bids;

    @BeforeEach
    void connect() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        var redis = new StringRedisTemplate(connectionFactory);
        states = new RedisAuctionStateRepository(redis);
        bids = new RedisDirectBidProcessor(redis);
    }

    @AfterEach
    void disconnect() {
        if (connectionFactory != null) connectionFactory.destroy();
    }

    @ParameterizedTest(name = "public minimumBid matches Redis at current price {0}")
    @ValueSource(longs = {99_999L, 100_000L, 499_999L, 500_000L, 999_999L, 1_000_000L})
    void displayedMinimumIsTheExactRedisAcceptanceBoundary(long currentPrice) throws Exception {
        UUID auctionId = UUID.randomUUID();
        states.save(new AuctionRedisState(auctionId, AuctionStatus.ACTIVE, currentPrice, "leader", currentPrice,
                START, END, VERSION), Duration.ofHours(1));

        var snapshot = new AuctionDetailSnapshot(auctionId, "Camera", false, currentPrice, START, END, "ACTIVE",
                VERSION, null, null, 10_000L, 1L, null, false);
        var controller = new AuctionDetailController(id -> Optional.of(snapshot), Clock.fixed(NOW, ZoneOffset.UTC), Optional.empty());
        var response = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/api/v1/auctions/{id}", auctionId))
                .andExpect(status().isOk()).andReturn().getResponse();
        var minimum = new ObjectMapper().readTree(response.getContentAsString()).required("minimumBid");
        assertThat(minimum.isIntegralNumber()).isTrue();
        long displayedMinimum = minimum.longValue();

        var below = bids.execute(new DirectBidCommand(UUID.randomUUID(), auctionId, "challenger", displayedMinimum - 1, NOW));
        assertThat(below.code()).isEqualTo(DirectBidResultCode.BID_TOO_LOW);
        assertThat(states.findByAuctionId(auctionId)).get()
                .extracting(AuctionRedisState::currentPrice, AuctionRedisState::winnerId, AuctionRedisState::version)
                .containsExactly(currentPrice, "leader", VERSION);

        var atMinimum = bids.execute(new DirectBidCommand(UUID.randomUUID(), auctionId, "challenger", displayedMinimum, NOW));
        assertThat(atMinimum.code()).isEqualTo(DirectBidResultCode.ACCEPTED);
        assertThat(states.findByAuctionId(auctionId)).get()
                .extracting(AuctionRedisState::currentPrice, AuctionRedisState::winnerId, AuctionRedisState::version)
                .containsExactly(displayedMinimum, "challenger", VERSION + 1);
    }
}
