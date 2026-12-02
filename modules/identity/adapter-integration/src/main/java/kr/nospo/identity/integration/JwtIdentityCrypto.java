package kr.nospo.identity.integration;

import kr.nospo.identity.application.IdentityCrypto;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

@Component
public class JwtIdentityCrypto implements IdentityCrypto {
    private final Argon2PasswordEncoder passwords = new Argon2PasswordEncoder(16, 32, 1, 19456, 2);
    private final JwtEncoder encoder;
    private final int accessTokenTtlSeconds;

    public JwtIdentityCrypto(JwtEncoder encoder,
            @Value("${nospo.auth.access-token-ttl-seconds:900}") int accessTokenTtlSeconds) {
        if (accessTokenTtlSeconds <= 0) {
            throw new IllegalArgumentException("AUTH_ACCESS_TOKEN_TTL_SECONDS must be positive");
        }
        this.encoder = encoder;
        this.accessTokenTtlSeconds = accessTokenTtlSeconds;
    }

    public boolean matchesPassword(String password, String hash) {
        return passwords.matches(password, hash);
    }

    public String hashPassword(String password) {
        return passwords.encode(password);
    }

    public AccessToken accessToken(UUID member, UUID session, Instant issuedAt) {
        var claims =
                JwtClaimsSet.builder()
                        .issuer("nospo")
                        .subject(member.toString())
                        .issuedAt(issuedAt)
                        .expiresAt(issuedAt.plusSeconds(accessTokenTtlSeconds))
                        .claim("sid", session.toString())
                        .build();
        String token = encoder.encode(
                        JwtEncoderParameters.from(
                                JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new AccessToken(token, accessTokenTtlSeconds);
    }
}
