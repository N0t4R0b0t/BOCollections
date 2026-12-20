package com.bocollections.backend.util;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory fixed-window counter per key (an IP address, say). Deliberately simple: a single
 * instance, no shared state across nodes, and a hard cap on tracked keys so a flood of distinct
 * source addresses cannot grow memory without bound. When the cap is reached, expired windows
 * are purged first; if every slot is still live, new keys are refused until a window expires.
 */
public class FixedWindowRateLimiter {

    private final int maxRequests;
    private final long windowMs;
    private final int maxKeys;
    private final Clock clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    private static final class Window {
        final long start;
        int count;

        Window(long start) {
            this.start = start;
        }
    }

    public FixedWindowRateLimiter(int maxRequests, long windowMs, int maxKeys, Clock clock) {
        this.maxRequests = maxRequests;
        this.windowMs = windowMs;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    /** Records one request for {@code key} and returns whether it is within the limit. */
    public boolean tryAcquire(String key) {
        long now = clock.millis();
        if (!windows.containsKey(key) && windows.size() >= maxKeys) {
            windows.values().removeIf(w -> now - w.start >= windowMs);
            if (windows.size() >= maxKeys) {
                return false;
            }
        }
        int[] count = new int[1];
        windows.compute(key, (k, w) -> {
            Window current = (w == null || now - w.start >= windowMs) ? new Window(now) : w;
            count[0] = ++current.count; // compute() runs atomically per key
            return current;
        });
        return count[0] <= maxRequests;
    }

    int trackedKeys() {
        return windows.size();
    }
}
