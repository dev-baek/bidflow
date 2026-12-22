package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class E2eClockTest {
    @Test
    void splitRehearsalClockStartsBeforeTheConsumer() {
        new ApplicationContextRunner()
                .withUserConfiguration(E2eClockConfiguration.class)
                .withPropertyValues("spring.profiles.active=e2e", "bidflow.e2e.clock-initial=2026-12-07T01:00:00Z")
                .run(context -> assertThat(context.getBean("e2eClock", E2eClock.class).instant())
                        .isEqualTo(Instant.parse("2026-12-07T01:00:00Z")));
    }

    @Test
    void changesOnlyTheInjectedServerClock() {
        E2eClock clock = new E2eClock(Instant.parse("2030-01-01T12:00:00Z"));

        new E2eClockController(clock).set(new E2eClockController.Request(Instant.parse("2030-01-01T12:10:01Z")));

        assertThat(clock.instant()).isEqualTo(Instant.parse("2030-01-01T12:10:01Z"));
    }
}
