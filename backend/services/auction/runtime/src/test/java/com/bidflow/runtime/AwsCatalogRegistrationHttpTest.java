package com.bidflow.runtime;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bidflow.application.listing.CutoverProof;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = CatalogRegistrationRoute.class, properties = {
        "bidflow.verification.web-origin=https://d123example.cloudfront.net",
        "bidflow.catalog.aws-origin=https://catalog.internal.example",
        "bidflow.catalog.aws-registration-proof=" + AwsCatalogRegistrationHttpTest.REGISTRATION,
        "bidflow.catalog.aws-retirement-proof=" + AwsCatalogRegistrationHttpTest.RETIREMENT,
        "bidflow.catalog.aws-images-bucket=bidflow-verification-123456789012-images"
})
@Import(CognitoHttpSecurityConfiguration.class)
@ActiveProfiles({"verification", "catalog-aws", "catalog-aws-events", "msk"})
class AwsCatalogRegistrationHttpTest {
    static final String REGISTRATION = "0101010101010101010101010101010101010101010101010101010101010101";
    static final String RETIREMENT = "0202020202020202020202020202020202020202020202020202020202020202";
    private static final String STATUS = "/api/v1/me/listing-registration";
    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean JdbcTemplate database;

    @Test void retirementRequiresTheReverseProofAndNoPublicBuyerToken() throws Exception {
        mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, REGISTRATION))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, RETIREMENT, RETIREMENT))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(database);
        when(database.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false, true, false);
        mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, RETIREMENT))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, RETIREMENT))
                .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(CutoverProof.RETIREMENT_PATH).header(CutoverProof.HEADER, RETIREMENT))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test void receiptUsesCognitoAndDoesNotReachCatalogBeforeTheGateIsReady() throws Exception {
        mvc.perform(get(STATUS).header("X-Actor-Id", "not-a-cognito-user").header("Idempotency-Key", "same"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(database);
        when(decoder.decode("test-jwt")).thenReturn(Jwt.withTokenValue("test-jwt")
                .header("alg", "RS256").subject("seller").build());
        mvc.perform(get(STATUS).header("Authorization", "Bearer test-jwt").header("Idempotency-Key", "same"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("LISTING_REGISTRATION_UNAVAILABLE"));
    }
}
