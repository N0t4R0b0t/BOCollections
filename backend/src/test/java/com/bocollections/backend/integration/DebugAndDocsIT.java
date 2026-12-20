package com.bocollections.backend.integration;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1's rules over HTTP: POST /debug/log is unauthenticated but size capped, JSON-object only and
 * rate limited per client IP; swagger/api-docs are not served outside the local profile.
 *
 * <p>The limiter lives in the DebugController bean, shared by the whole test context. Every test
 * here sends a unique X-Forwarded-For (Tomcat's RemoteIpValve trusts it from loopback because
 * forward-headers-strategy is native), so each gets its own bucket.
 */
class DebugAndDocsIT extends OwnershipTestSupport {

    private static String freshIp() {
        int n = Math.abs(UUID.randomUUID().hashCode());
        return "10." + (n % 250) + "." + ((n / 250) % 250) + "." + ((n / 62500) % 250 + 1);
    }

    private ResponseEntity<String> postLog(String ip, byte[] body) {
        return http().post().uri("/debug/log")
                .header("X-Forwarded-For", ip)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().toEntity(String.class);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void acceptsASmallJsonObjectWithoutAuthentication() {
        assertThat(postLog(freshIp(), bytes("{\"event\":\"boot\",\"msg\":\"line1\\nline2\"}")).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void rejectsNonObjectOrMalformedJson() {
        String ip = freshIp();
        assertThat(postLog(ip, bytes("[1,2,3]")).getStatusCode().value()).isEqualTo(400);
        assertThat(postLog(ip, bytes("\"just a string\"")).getStatusCode().value()).isEqualTo(400);
        assertThat(postLog(ip, bytes("not json")).getStatusCode().value()).isEqualTo(400);
        assertThat(postLog(ip, bytes("")).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void bodyOverTheCapIsRejectedWithContentLength() {
        String ip = freshIp();
        String big = "{\"x\":\"" + "a".repeat(16 * 1024) + "\"}";
        assertThat(postLog(ip, bytes(big)).getStatusCode().value()).isEqualTo(413);
        String justUnder = "{\"x\":\"" + "a".repeat(16 * 1024 - 20) + "\"}";
        assertThat(postLog(ip, bytes(justUnder)).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void bodyOverTheCapIsRejectedWhenChunked() {
        String big = "{\"x\":\"" + "a".repeat(64 * 1024) + "\"}";
        ResponseEntity<String> r = http().post().uri("/debug/log")
                .header("X-Forwarded-For", freshIp())
                .contentType(MediaType.APPLICATION_JSON)
                .body(out -> out.write(big.getBytes(StandardCharsets.UTF_8)))   // streaming: no Content-Length
                .retrieve().toEntity(String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(413);
    }

    @Test
    void rateLimitsPerClientIp() {
        String ip = freshIp();
        byte[] ok = bytes("{\"n\":1}");
        int accepted = 0;
        int last = 0;
        for (int i = 0; i < 70; i++) {
            last = postLog(ip, ok).getStatusCode().value();
            if (last == 200) accepted++;
            if (last == 429) break;
        }
        assertThat(last).as("429 after the window is exhausted").isEqualTo(429);
        assertThat(accepted).isEqualTo(60);
        // another client is unaffected
        assertThat(postLog(freshIp(), ok).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void otherDebugPathsRequireAuthentication() {
        assertThat(getAs(null, "/debug/anything").getStatusCode().value()).isEqualTo(401);
        assertThat(getAs(null, "/debug/log").getStatusCode().value()).isEqualTo(401);
        AuthTokens u = registerUser();
        assertThat(getAs(u.accessToken(), "/debug/log").getStatusCode().value()).isEqualTo(405);
    }

    @Test
    void swaggerAndApiDocsAreNotServedOutsideTheLocalProfile() {
        AuthTokens u = registerUser();
        for (String path : new String[] {"/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui.html", "/swagger-ui/index.html"}) {
            assertThat(getAs(null, path).getStatusCode().value()).as("anonymous %s", path).isEqualTo(404);
            assertThat(getAs(u.accessToken(), path).getStatusCode().value()).as("authenticated %s", path).isEqualTo(404);
        }
    }
}
