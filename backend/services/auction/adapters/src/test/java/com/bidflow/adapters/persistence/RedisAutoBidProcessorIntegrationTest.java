package com.bidflow.adapters.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.bidflow.application.bid.AuctionRedisKeys;
import com.bidflow.application.bid.AuctionRedisState;
import com.bidflow.application.bid.AutoBidCommand;
import com.bidflow.application.bid.DirectBidCommand;
import com.bidflow.application.bid.DirectBidResult;
import com.bidflow.application.bid.DirectBidResultCode;
import com.bidflow.domain.listing.AuctionStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class RedisAutoBidProcessorIntegrationTest {
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4.5-alpine"))
            .withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;

    @AfterEach
    void closeConnectionFactory() {
        if (connectionFactory != null) connectionFactory.destroy();
    }

    @Test
    void firstAutomaticMaximumStoresThePrivateMaximumButPublishesOnlyTheNextPrice() {
        UUID auctionId = seedState();

        var result = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 20_000L, NOW));

        assertThat(result.code()).isEqualTo(DirectBidResultCode.ACCEPTED);
        assertThat(result.currentPrice()).isEqualTo(13_000L);
        assertThat(result.winnerId()).isEqualTo("bidder-2");
        assertThat(result.winnerMaximum()).isEqualTo(20_000L);
        assertThat(template().opsForZSet().score(AuctionRedisKeys.auto(auctionId), "bidder-2")).isEqualTo(20_000D);
    }

    @ParameterizedTest
    @CsvSource({"10,1010,ACCEPTED", "999950000,1000000000,ACCEPTED", "999950001,1000000000,BID_TOO_LOW"})
    void directAndAutomaticBidsRoundTripAtTheAmountBoundaries(long current, long amount, DirectBidResultCode expected) {
        for (boolean automatic : new boolean[]{false, true}) {
            UUID auctionId = UUID.randomUUID();
            UUID requestId = UUID.randomUUID();
            states().save(new AuctionRedisState(auctionId, AuctionStatus.ACTIVE, current, "", current,
                    NOW.minusSeconds(600), NOW.plusSeconds(600), 1L), Duration.ofHours(25));
            var result = automatic
                    ? processor().execute(new AutoBidCommand(requestId, auctionId, "bidder-1", amount, NOW))
                    : new RedisDirectBidProcessor(template()).execute(new DirectBidCommand(requestId, auctionId, "bidder-1", amount, NOW));

            assertThat(result.code()).isEqualTo(expected);
            long price = expected == DirectBidResultCode.ACCEPTED ? amount : current;
            assertThat(result.currentPrice()).isEqualTo(price);
            assertThat(states().findByAuctionId(auctionId)).get().extracting(AuctionRedisState::currentPrice).isEqualTo(price);
        }
    }

    @Test
    void lowerMaximumKeepsCurrentWinnerAndRaisesThePublicPriceByOneIncrement() {
        UUID auctionId = seedState();
        processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 20_000L, NOW));

        var result = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-3", 17_000L, NOW.plusSeconds(1)));

        assertThat(result.code()).isEqualTo(DirectBidResultCode.ACCEPTED);
        assertThat(result.winnerId()).isEqualTo("bidder-2");
        assertThat(result.currentPrice()).isEqualTo(18_000L);
        assertThat(result.winnerMaximum()).isEqualTo(20_000L);
    }

    @Test
    void higherMaximumWinsAndEqualMaximumKeepsTheExistingWinner() {
        UUID auctionId = seedState();
        processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 20_000L, NOW));

        var equal = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-3", 20_000L, NOW.plusSeconds(1)));
        var higher = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-4", 25_000L, NOW.plusSeconds(2)));

        assertThat(equal.winnerId()).isEqualTo("bidder-2");
        assertThat(equal.currentPrice()).isEqualTo(20_000L);
        assertThat(higher.winnerId()).isEqualTo("bidder-4");
        assertThat(higher.currentPrice()).isEqualTo(21_000L);
        assertThat(higher.winnerMaximum()).isEqualTo(25_000L);
    }

    @Test
    void winnerCanRaiseTheirMaximumWithoutChangingThePublicPriceAndReplayIsStable() {
        UUID auctionId = seedState();
        UUID requestId = UUID.randomUUID();
        processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 20_000L, NOW));
        var raised = processor().execute(new AutoBidCommand(requestId, auctionId, "bidder-2", 25_000L, NOW.plusSeconds(1)));
        var replay = processor().execute(new AutoBidCommand(requestId, auctionId, "bidder-2", 99_000L, NOW.plusSeconds(1)));

        assertThat(raised.code()).isEqualTo(DirectBidResultCode.ACCEPTED);
        assertThat(raised.currentPrice()).isEqualTo(13_000L);
        assertThat(raised.winnerMaximum()).isEqualTo(25_000L);
        assertThat(replay).isEqualTo(raised);
    }

    @Test
    void rejectsMaximumBelowTheCurrentMinimumWithoutStoringIt() {
        UUID auctionId = seedState();

        var result = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 12_000L, NOW));

        assertThat(result.code()).isEqualTo(DirectBidResultCode.BID_TOO_LOW);
        assertThat(template().opsForZSet().score(AuctionRedisKeys.auto(auctionId), "bidder-2")).isNull();
        assertThat(states().findByAuctionId(auctionId)).get().extracting(AuctionRedisState::currentPrice, AuctionRedisState::winnerId)
                .containsExactly(12_000L, "");
    }

    @Test
    void extendsTheExistingEndTimeForAnAcceptedAutomaticBidNearClosing() {
        UUID auctionId = UUID.randomUUID();
        Instant endsAt = NOW.plus(Duration.ofMinutes(4));
        states().save(new AuctionRedisState(auctionId, AuctionStatus.ACTIVE, 12_000L, "", 12_000L,
                NOW.minus(Duration.ofMinutes(10)), endsAt, 1L), Duration.ofHours(25));

        var result = processor().execute(new AutoBidCommand(UUID.randomUUID(), auctionId, "bidder-2", 20_000L, NOW));

        assertThat(result.code()).isEqualTo(DirectBidResultCode.ACCEPTED);
        assertThat(result.endsAt()).isEqualTo(endsAt.plus(Duration.ofMinutes(5)));
    }

    @Test
    void mixedBidsSettleInOneOfTwoSerialOrdersAndShareOneExtensionAndReplayState() throws Exception {
        UUID auctionId = UUID.randomUUID();
        Instant endsAt = NOW.plusSeconds(240);
        Instant extended = endsAt.plusSeconds(300);
        Instant startsAt = NOW.minusSeconds(600);
        var redis = template();
        var repository = new RedisAuctionStateRepository(redis);
        repository.save(new AuctionRedisState(auctionId, AuctionStatus.ACTIVE, 12_000L, "", 12_000L,
                startsAt, endsAt, 1L), Duration.ofHours(25));
        var direct = new RedisDirectBidProcessor(redis);
        var auto = new RedisAutoBidProcessor(redis);
        var directBid = new DirectBidCommand(UUID.randomUUID(), auctionId, "direct-bidder", 16_000L, NOW);
        var autoBid = new AutoBidCommand(UUID.randomUUID(), auctionId, "auto-bidder", 26_000L, NOW);
        var start = new CyclicBarrier(2);

        DirectBidResult directResult;
        DirectBidResult autoResult;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var directWork = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return direct.execute(directBid);
            });
            var autoWork = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return auto.execute(autoBid);
            });
            directResult = directWork.get(10, TimeUnit.SECONDS);
            autoResult = autoWork.get(10, TimeUnit.SECONDS);
        }

        boolean directFirst = directResult.version() == 2L;
        assertThat(directResult).isEqualTo(new DirectBidResult(DirectBidResultCode.ACCEPTED, 16_000L,
                "direct-bidder", 16_000L, extended, directFirst ? 2L : 3L));
        assertThat(autoResult).isEqualTo(new DirectBidResult(DirectBidResultCode.ACCEPTED, directFirst ? 17_000L : 13_000L,
                "auto-bidder", 26_000L, extended, directFirst ? 3L : 2L));
        assertThat(direct.execute(directBid)).isEqualTo(directResult);
        assertThat(auto.execute(autoBid)).isEqualTo(autoResult);
        var last = directFirst ? autoResult : directResult;
        assertThat(repository.findByAuctionId(auctionId)).contains(new AuctionRedisState(auctionId, AuctionStatus.ACTIVE,
                last.currentPrice(), last.winnerId(), last.winnerMaximum(), startsAt, extended, 3L));
        assertThat(redis.opsForHash().size(AuctionRedisKeys.processed(auctionId))).isEqualTo(2L);
        assertThat(redis.opsForZSet().range(AuctionRedisKeys.auto(auctionId), 0, -1)).containsExactly("auto-bidder");
        assertThat(redis.opsForZSet().score(AuctionRedisKeys.auto(auctionId), "auto-bidder")).isEqualTo(26_000D);
        var expiry = new DefaultRedisScript<>("return redis.call('PEXPIRETIME', KEYS[1])", Long.class);
        for (String key : List.of(AuctionRedisKeys.state(auctionId), AuctionRedisKeys.auto(auctionId), AuctionRedisKeys.processed(auctionId))) {
            assertThat(redis.execute(expiry, List.of(key))).isEqualTo(extended.plus(Duration.ofHours(24)).toEpochMilli());
        }
    }

    private UUID seedState() {
        UUID auctionId = UUID.randomUUID();
        states().save(new AuctionRedisState(
                auctionId, AuctionStatus.ACTIVE, 12_000L, "", 12_000L,
                NOW.minus(Duration.ofMinutes(10)), NOW.plus(Duration.ofMinutes(10)), 1L), Duration.ofHours(25));
        return auctionId;
    }

    private RedisAutoBidProcessor processor() {
        return new RedisAutoBidProcessor(template());
    }

    private RedisAuctionStateRepository states() {
        return new RedisAuctionStateRepository(template());
    }

    private StringRedisTemplate template() {
        if (connectionFactory == null) {
            connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
            connectionFactory.afterPropertiesSet();
        }
        StringRedisTemplate template = new StringRedisTemplate(connectionFactory);
        template.afterPropertiesSet();
        return template;
    }
}
