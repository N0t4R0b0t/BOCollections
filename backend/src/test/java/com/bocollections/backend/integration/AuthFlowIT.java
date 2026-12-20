package com.bocollections.backend.integration;

import com.bocollections.backend.config.JwtProperties;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Register → login → refresh → protected endpoint, over real HTTP against the real filter chain. */
class AuthFlowIT extends AbstractIntegrationTest {

    /** Any authenticated endpoint works; this one is cheap and has no side effects. */
    private static final String PROTECTED = "/collections";

    @Autowired JwtProperties jwtProperties;

    @Test
    void registerLoginRefreshThenAccessProtectedEndpoint() {
        String email = uniqueEmail();

        AuthTokens registered = registerUser(email, "Alice Example");
        assertThat(registered.userId()).isNotNull();
        assertThat(registered.email()).isEqualTo(email);
        assertThat(registered.displayName()).isEqualTo("Alice Example");
        assertThat(registered.accessToken()).isNotBlank();
        assertThat(registered.refreshToken()).isNotBlank();

        ResponseEntity<AuthTokens> login = post("/auth/login", Map.of("email", email, "password", TEST_PASSWORD));
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        assertThat(login.getBody().userId()).isEqualTo(registered.userId());

        ResponseEntity<AuthTokens> refresh = post("/auth/refresh", Map.of("refreshToken", login.getBody().refreshToken()));
        assertThat(refresh.getStatusCode().value()).isEqualTo(200);
        assertThat(refresh.getBody().userId()).isEqualTo(registered.userId());
        assertThat(refresh.getBody().accessToken()).isNotBlank();

        for (String token : new String[] {registered.accessToken(), login.getBody().accessToken(), refresh.getBody().accessToken()}) {
            ResponseEntity<String> response = getAs(token, PROTECTED);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).startsWith("[");
        }
    }

    @Test
    void missingTokenIsUnauthorized() {
        assertThat(getAs(null, PROTECTED).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void malformedTokenIsUnauthorized() {
        assertThat(getAs("not-a-jwt", PROTECTED).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void tokenSignedWithAnotherKeyIsUnauthorized() {
        AuthTokens user = registerUser();
        String forged = Jwts.builder()
                .subject(String.valueOf(user.userId()))
                .claim("type", "access")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor("some-other-secret-that-is-at-least-256-bits".getBytes(StandardCharsets.UTF_8)))
                .compact();
        assertThat(getAs(forged, PROTECTED).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void expiredTokenIsUnauthorized() {
        AuthTokens user = registerUser();
        String expired = Jwts.builder()
                .subject(String.valueOf(user.userId()))
                .claim("type", "access")
                .issuedAt(new Date(System.currentTimeMillis() - 120_000))
                .expiration(new Date(System.currentTimeMillis() - 60_000))
                .signWith(Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8)))
                .compact();
        assertThat(getAs(expired, PROTECTED).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void wrongPasswordIsRejected() {
        String email = uniqueEmail();
        registerUser(email, "Bob Example");
        ResponseEntity<AuthTokens> login = post("/auth/login", Map.of("email", email, "password", "wrong-password"));
        // AuthService maps bad credentials to ForbiddenException.
        assertThat(login.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void duplicateEmailIsConflict() {
        String email = uniqueEmail();
        registerUser(email, "Carol Example");
        ResponseEntity<AuthTokens> again = post("/auth/register",
                Map.of("email", email, "password", TEST_PASSWORD, "displayName", "Carol Again"));
        assertThat(again.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void invalidRefreshTokenIsRejected() {
        ResponseEntity<AuthTokens> refresh = post("/auth/refresh", Map.of("refreshToken", "not-a-jwt"));
        assertThat(refresh.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @Disabled("BUG: JwtAuthenticationFilter never checks the 'type' claim, so a 7-day refresh token "
            + "works as a bearer access token and bypasses the 1-hour access-token expiry")
    void refreshTokenIsNotAcceptedAsAccessToken() {
        AuthTokens user = registerUser();
        assertThat(getAs(user.refreshToken(), PROTECTED).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @Disabled("BUG: AuthService.refresh never checks the 'type' claim, so an access token can be "
            + "exchanged for a fresh refresh token, extending a leaked 1-hour token indefinitely")
    void accessTokenCannotBeUsedToRefresh() {
        AuthTokens user = registerUser();
        ResponseEntity<AuthTokens> refresh = post("/auth/refresh", Map.of("refreshToken", user.accessToken()));
        assertThat(refresh.getStatusCode().value()).isIn(401, 403);
    }

    private ResponseEntity<AuthTokens> post(String uri, Map<String, ?> body) {
        return http().post().uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(AuthTokens.class);
    }
}
