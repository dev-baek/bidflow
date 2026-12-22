package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers
@WebMvcTest(controllers = MemberAccountController.class, properties = "bidflow.members.require-profile=true")
@Import({CognitoHttpSecurityConfiguration.class, MemberAccounts.class, MemberIdentityConfiguration.class, MemberAccountDatabaseIntegrationTest.Fixture.class})
class MemberAccountDatabaseIntegrationTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.5-alpine");
    private static final String MEMBER = "10000000-0000-4000-8000-000000000001";
    private static final String OTHER = "10000000-0000-4000-8000-000000000002";
    private static final String MISSING = "10000000-0000-4000-8000-000000000003";
    private static final String PROFILE = "/api/v1/me/profile";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemberAccounts members;
    @MockitoBean JwtDecoder decoder;

    @Test
    void verifiedSubjectSelectsSeededMemberAndNeverTrustsAnActorHeader() throws Exception {
        seed(MEMBER, "테스트 회원");
        seed(OTHER, "다른 회원");
        when(decoder.decode("member-token")).thenReturn(jwt("member-token", MEMBER));
        when(decoder.decode("missing-token")).thenReturn(jwt("missing-token", MISSING));

        mvc.perform(get(PROFILE).header("X-Actor-Id", MEMBER)).andExpect(status().isUnauthorized());
        mvc.perform(get(PROFILE).header("Authorization", "Bearer member-token").header("X-Actor-Id", OTHER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("테스트 회원"));
        mvc.perform(get(PROFILE).header("Authorization", "Bearer missing-token"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROFILE_NOT_FOUND"));
        assertThat(members.trade(MEMBER, () -> "accepted")).isEqualTo("accepted");
        assertThatThrownBy(() -> members.trade(MISSING, () -> "not accepted"))
                .isInstanceOf(MemberAccounts.Failure.class).hasMessage("PROFILE_REQUIRED");
    }

    private void seed(String subject, String nickname) {
        jdbc.update("insert into member_account (subject, nickname, created_at, updated_at) values (?, ?, now(), now())",
                subject, nickname);
    }

    private static Jwt jwt(String token, String subject) {
        return Jwt.withTokenValue(token).header("alg", "RS256").subject(subject).build();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean JdbcTemplate jdbc() {
            var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
            return new JdbcTemplate(source);
        }
        @Bean TransactionTemplate transaction(JdbcTemplate jdbc) {
            return new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        }
        @Bean Clock clock() { return Clock.systemUTC(); }
    }
}
