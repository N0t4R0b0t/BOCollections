package com.bocollections.backend.controller;

import com.bocollections.backend.util.FixedWindowRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;

class DebugControllerTest {

    private final DebugController controller = new DebugController(
            new ObjectMapper(), new FixedWindowRateLimiter(2, 60_000, 100, Clock.systemUTC()));

    private static MockHttpServletRequest post(String body, String ip) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/debug/log");
        req.setContentType("application/json");
        req.setContent(body.getBytes(StandardCharsets.UTF_8));
        req.setRemoteAddr(ip);
        return req;
    }

    @Test
    void acceptsATypicalBootDiagnostic() throws Exception {
        String body = "{\"event\":\"window-error\",\"message\":\"boom\",\"stack\":\"Error: boom\\n    at x (app.js:1:2)\","
                + "\"href\":\"https://localhost/\",\"userAgent\":\"Mozilla/5.0\",\"ts\":1}";
        assertThat(controller.log(post(body, "10.0.0.1")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void rejectsBodiesOverTheCap() throws Exception {
        String big = "{\"stack\":\"" + "x".repeat(DebugController.MAX_BODY_BYTES) + "\"}";
        assertThat(controller.log(post(big, "10.0.0.2")).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void rejectsOversizedBodyEvenWithoutContentLength() throws Exception {
        String big = "{\"stack\":\"" + "x".repeat(DebugController.MAX_BODY_BYTES) + "\"}";
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/debug/log") {
            @Override public long getContentLengthLong() { return -1; }
        };
        req.setContent(big.getBytes(StandardCharsets.UTF_8));
        req.setRemoteAddr("10.0.0.3");
        assertThat(controller.log(req).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void rejectsNonObjectJson() throws Exception {
        assertThat(controller.log(post("not json", "10.0.0.4")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.log(post("[1,2]", "10.0.0.5")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rateLimitsPerClientIp() throws Exception {
        assertThat(controller.log(post("{}", "10.0.0.6")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.log(post("{}", "10.0.0.6")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.log(post("{}", "10.0.0.6")).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(controller.log(post("{}", "10.0.0.7")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void sanitizeStripsLineBreaks() {
        assertThat(DebugController.sanitizeForLog("a\r\nb\nc\u2028d")).isEqualTo("a  b c d");
    }
}
