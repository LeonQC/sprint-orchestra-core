package com.jiraagentic.app.security;

import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Browser calls from another origin (the Amplify frontend on AWS). Needs the local Postgres, like the
 * other *IT tests.
 */
@SpringBootTest(properties = {
        "app.cors.allowed-origin-patterns=https://main.d1abc.amplifyapp.com",
        "app.security.internal-service-token=test-internal-token",
        "app.security.jwt.private-key-path=${java.io.tmpdir}/jira-backend-test-jwt-key.pem",
        "management.health.db.enabled=false",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
class CorsIT {

    private static final String FRONTEND = "https://main.d1abc.amplifyapp.com";
    private static final String SPACES = "/api/spaces?userId=-1";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private RSAKey jwtSigningKey;

    @Test
    void preflightFromTheFrontendPassesWithoutAToken() throws Exception {
        mvc.perform(options(SPACES)
                        .header("Origin", FRONTEND)
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", FRONTEND));
    }

    @Test
    void preflightFromAnyOtherOriginIsRefused() throws Exception {
        mvc.perform(options(SPACES)
                        .header("Origin", "https://evil.example.com")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void unauthenticatedCallStillCarriesCorsHeaders() throws Exception {
        // Without them the browser hides the 401 behind a generic CORS error.
        mvc.perform(get(SPACES).header("Origin", FRONTEND))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Access-Control-Allow-Origin", FRONTEND));
    }

    @Test
    void authenticatedCallFromTheFrontendWorks() throws Exception {
        mvc.perform(get(SPACES).header("Origin", FRONTEND).header("Authorization", "Bearer " + token()))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", FRONTEND));
    }

    private String token() {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("jira-agentic-ai")
                .issuedAt(now.minus(2, ChronoUnit.MINUTES))
                .expiresAt(now.plusSeconds(60))
                .subject("admin")
                .claim("uid", 1L)
                .build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(jwtSigningKey.getKeyID()).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
