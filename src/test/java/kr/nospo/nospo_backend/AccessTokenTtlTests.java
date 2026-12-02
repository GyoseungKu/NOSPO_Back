package kr.nospo.nospo_backend;

import static kr.nospo.support.SqlIds.at;
import static kr.nospo.support.SqlIds.id;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import kr.nospo.identity.application.IdentityCrypto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
    "AUTH_ACCESS_TOKEN_TTL_SECONDS=86400",
    "spring.datasource.url=jdbc:h2:mem:access_ttl;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccessTokenTtlTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired IdentityCrypto crypto;
    @Autowired JwtDecoder decoder;
    @Autowired ObjectMapper json;

    @Test
    void loginAndRefreshReturnTheConfiguredLifetimeInBothTheResponseAndJwt() throws Exception {
        UUID member = UUID.randomUUID();
        var now = at(Instant.now());
        db.update("""
                INSERT INTO member(member_id,nickname,nickname_key,phone_number,created_at,updated_at)
                VALUES (?,'ttl test','ttl test','+821011112222',?,?)
                """, id(member), now, now);
        db.update("""
                INSERT INTO account(member_id,email,email_key,email_verified_at,created_at,updated_at)
                VALUES (?,'ttl@example.test','ttl@example.test',?,?,?)
                """, id(member), now, now, now);
        db.update("INSERT INTO password_credential(member_id,password_hash,password_changed_at) VALUES (?,?,?)",
                id(member), crypto.hashPassword("local test password"), now);

        var login = mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content("{\"email\":\"ttl@example.test\",\"password\":\"local test password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresIn").value(86400)).andReturn();
        assertLifetime(login);
        var refreshCookie = login.getResponse().getCookie("refreshToken");
        assertThat(refreshCookie).isNotNull();
        var refreshed = mvc.perform(post("/api/v1/auth/token/refresh").cookie(refreshCookie)
                        .header("Origin", "http://localhost:3000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresIn").value(86400)).andReturn();
        assertLifetime(refreshed);
    }

    private void assertLifetime(MvcResult result) {
        String token = json.readTree(result.getResponse().getContentAsByteArray())
                .path("data").path("accessToken").asString();
        var jwt = decoder.decode(token);
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofHours(24));
    }
}
