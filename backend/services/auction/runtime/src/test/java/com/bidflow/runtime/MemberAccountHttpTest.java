package com.bidflow.runtime;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@ActiveProfiles("local")
@Import(CognitoHttpSecurityConfiguration.class)
@WebMvcTest(MemberAccountController.class)
class MemberAccountHttpTest {
    private static final String PROFILE = "/api/v1/me/profile";
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;

    @BeforeEach
    void authenticatedMembers() {
        when(decoder.decode("alice-token")).thenReturn(Jwt.withTokenValue("alice-token").header("alg", "RS256").subject("alice").build());
    }
    @MockitoBean MemberAccounts members;

    @Test
    void profileRequiresAuthenticationAndUsesOnlyTheAuthenticatedSubject() throws Exception {
        mvc.perform(get(PROFILE)).andExpect(status().isUnauthorized());
        mvc.perform(get(PROFILE).header("X-Actor-Id", "alice")).andExpect(status().isUnauthorized());
        var profile = new MemberAccounts.Profile("경매회원", "ACTIVE", 1, NOW, NOW);
        when(members.register("alice", "경매회원")).thenReturn(new MemberAccounts.Registration(true, profile));
        mvc.perform(post(PROFILE).header("Authorization", "Bearer alice-token").header("X-Actor-Id", "bob").contentType(MediaType.APPLICATION_JSON)
                .content("{\"nickname\":\"경매회원\",\"subject\":\"bob\"}"))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.nickname").value("경매회원")).andExpect(jsonPath("$.subject").doesNotExist());
        verify(members).register("alice", "경매회원");
    }

    @Test
    void staleUpdatesAndOpenTradingObligationsReturnDistinctErrors() throws Exception {
        when(members.update("alice", "new", 1L)).thenThrow(new MemberAccounts.Failure(
                HttpStatus.CONFLICT, "PROFILE_VERSION_MISMATCH"));
        when(members.withdraw("alice")).thenThrow(new MemberAccounts.Failure(
                HttpStatus.CONFLICT, "ACTIVE_AUCTION_OBLIGATIONS"));
        mvc.perform(patch(PROFILE).header("Authorization", "Bearer alice-token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"nickname\":\"new\",\"version\":1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROFILE_VERSION_MISMATCH"));
        mvc.perform(post("/api/v1/me/withdrawal").header("Authorization", "Bearer alice-token"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACTIVE_AUCTION_OBLIGATIONS"));
    }
}
