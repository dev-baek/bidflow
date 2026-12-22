package com.bidflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.mock.env.MockEnvironment;

class AwsSearchConfigurationTest {
    private static final String FIXTURE = "boot-search.kafka-serverless.ap-northeast-1.amazonaws.com:9098";

    @Test void managedProfilesSetTheExplicitIamBrokerForSearchAndReadinessWithoutConnecting() throws Exception {
        var env = environment();
        var details = new AwsSearchConfiguration().searchMskConnectionDetails(env);
        assertThat(details.getConsumer().getBootstrapServers()).containsExactly(FIXTURE);
        assertThat(details.getAdmin().getBootstrapServers()).containsExactly(FIXTURE);
        assertThat(javax.security.auth.spi.LoginModule.class.isAssignableFrom(Class.forName(
                "software.amazon.msk.auth.iam.IAMLoginModule", false, getClass().getClassLoader()))).isTrue();
    }

    @Test void rejectsLocalOrUnsafeSettingsBeforeCreatingManagedConnections() {
        Map.ofEntries(
                Map.entry("BIDFLOW_MSK_BOOTSTRAP_SERVERS", "localhost:9092"),
                Map.entry("spring.kafka.consumer.properties[security.protocol]", "PLAINTEXT"),
                Map.entry("spring.kafka.consumer.properties[group.id]", "auction-private"),
                Map.entry("spring.kafka.consumer.auto-offset-reset", "latest"),
                Map.entry("spring.kafka.consumer.enable-auto-commit", "true"),
                Map.entry("spring.kafka.admin.auto-create", "true"),
                Map.entry("spring.kafka.listener.auto-startup", "false"),
                Map.entry("spring.kafka.listener.ack-mode", "batch"),
                Map.entry("spring.kafka.producer.transaction-id-prefix", "not-permitted"),
                Map.entry("AWS_PROFILE", "private-fixture")
        ).forEach((key, value) -> assertThatThrownBy(() -> AwsSearchConfiguration.requireMsk(environment().withProperty(key, value)))
                .as(key).isInstanceOf(IllegalStateException.class).hasMessageNotContaining("private-fixture"));
        var local = environment();
        local.addActiveProfile("local");
        assertThatThrownBy(() -> AwsSearchConfiguration.requireMsk(local)).isInstanceOf(IllegalStateException.class);
        var noMsk = environment();
        noMsk.setActiveProfiles("verification", "search-aws");
        assertThatThrownBy(() -> AwsSearchConfiguration.requireMsk(noMsk)).isInstanceOf(IllegalStateException.class);
    }

    private static MockEnvironment environment() {
        var env = new MockEnvironment().withProperty("BIDFLOW_MSK_BOOTSTRAP_SERVERS", FIXTURE);
        env.setActiveProfiles("verification", "search-aws", "msk");
        ConfigDataEnvironmentPostProcessor.applyTo(env);
        return env;
    }
}
