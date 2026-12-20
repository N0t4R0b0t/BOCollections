package com.bocollections.backend.util;

import com.bocollections.backend.config.JwtProperties;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

class JwtProviderTest {

    private static final String SECRET = "3f2a9c1d8e7b6a5f4e3d2c1b0a9f8e7d6c5b4a39281706f5e4d3c2b1a0f9e8d7";

    private final JwtProperties props = new JwtProperties();
    private final JwtProvider provider;

    JwtProviderTest() {
        props.setSecret(SECRET);
        provider = new JwtProvider(props);
    }

    @Test
    void accessTokenOnlyValidAsAccess() {
        String token = provider.generateAccessToken(1L);
        assertThat(provider.isValidAccessToken(token)).isTrue();
        assertThat(provider.isValidRefreshToken(token)).isFalse();
    }

    @Test
    void refreshTokenOnlyValidAsRefresh() {
        String token = provider.generateRefreshToken(1L);
        assertThat(provider.isValidRefreshToken(token)).isTrue();
        assertThat(provider.isValidAccessToken(token)).isFalse();
    }

    @Test
    void tokenWithoutTypeClaimIsRejectedAsBoth() {
        String token = Jwts.builder().subject("1")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertThat(provider.isValidAccessToken(token)).isFalse();
        assertThat(provider.isValidRefreshToken(token)).isFalse();
    }

    @Test
    void garbageIsRejected() {
        assertThat(provider.isValidAccessToken("not-a-jwt")).isFalse();
        assertThat(provider.isValidRefreshToken("")).isFalse();
    }
}
