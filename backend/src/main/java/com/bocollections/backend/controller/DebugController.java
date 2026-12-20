package com.bocollections.backend.controller;

import com.bocollections.backend.util.FixedWindowRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Clock;

/**
 * Client-side boot/crash diagnostics (frontend bootDiagnostics.ts and apiClient.debugLog).
 * permitAll in every profile (see SecurityConfiguration), since a black screen can happen before
 * login. Because it is unauthenticated, the body is size-capped, CR/LF is stripped before
 * logging so a client cannot forge log lines, and each client IP is rate limited.
 *
 * The local-only APK download that used to live here is in {@link LocalApkController}.
 */
@RestController
@RequestMapping("/debug")
@Slf4j
public class DebugController {

    /**
     * The largest real payload is a window-error report: message, a browser-truncated stack
     * (about 10 frames), href and userAgent, typically 2-4 KB. 16 KB leaves room for a long
     * stack without letting anyone write megabytes into the log.
     */
    static final int MAX_BODY_BYTES = 16 * 1024;
    /** Boot sends about 4 events and the camera hooks a few more; an error loop is what this stops. */
    static final int MAX_REQUESTS_PER_WINDOW = 60;
    static final long WINDOW_MS = 60_000;
    static final int MAX_TRACKED_CLIENTS = 10_000;

    private final ObjectMapper objectMapper;
    private final FixedWindowRateLimiter rateLimiter;

    @Autowired
    public DebugController(ObjectMapper objectMapper) {
        this(objectMapper, new FixedWindowRateLimiter(MAX_REQUESTS_PER_WINDOW, WINDOW_MS, MAX_TRACKED_CLIENTS, Clock.systemUTC()));
    }

    DebugController(ObjectMapper objectMapper, FixedWindowRateLimiter rateLimiter) {
        this.objectMapper = objectMapper;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/log")
    public ResponseEntity<Void> log(HttpServletRequest request) throws IOException {
        // remoteAddr, not X-Forwarded-For: the header is client-controlled, so trusting it would
        // let anyone pick a fresh bucket per request. Behind nginx this means one shared bucket.
        if (!rateLimiter.tryAcquire(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        JsonNode json;
        try {
            json = objectMapper.readTree(body);
        } catch (IOException e) {
            return ResponseEntity.badRequest().build();
        }
        if (json == null || !json.isObject()) {
            return ResponseEntity.badRequest().build();
        }
        // Re-serialized compact JSON escapes newlines inside strings; sanitizeForLog is the
        // belt-and-braces pass over whatever is left.
        log.info("[client-debug] {}", sanitizeForLog(objectMapper.writeValueAsString(json)));
        return ResponseEntity.ok().build();
    }

    static String sanitizeForLog(String value) {
        return value.replaceAll("[\\r\\n\\u0085\\u2028\\u2029]", " ");
    }
}
