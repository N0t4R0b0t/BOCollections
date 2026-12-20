package com.bocollections.backend.util;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class FixedWindowRateLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
    };

    @Test
    void allowsUpToLimitThenRefusesUntilWindowEnds() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(3, 1_000, 100, clock);
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isFalse();

        now.addAndGet(999);
        assertThat(limiter.tryAcquire("a")).isFalse();
        now.addAndGet(1);
        assertThat(limiter.tryAcquire("a")).isTrue();
    }

    @Test
    void keysAreCountedSeparately() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1_000, 100, clock);
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isFalse();
        assertThat(limiter.tryAcquire("b")).isTrue();
    }

    @Test
    void trackedKeysAreBoundedAndExpiredOnesArePurged() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(5, 1_000, 2, clock);
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("b")).isTrue();
        // Table full of live windows: a new key is refused, existing keys still work.
        assertThat(limiter.tryAcquire("c")).isFalse();
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.trackedKeys()).isEqualTo(2);

        now.addAndGet(1_000);
        assertThat(limiter.tryAcquire("c")).isTrue();
        assertThat(limiter.trackedKeys()).isEqualTo(1);
    }
}
