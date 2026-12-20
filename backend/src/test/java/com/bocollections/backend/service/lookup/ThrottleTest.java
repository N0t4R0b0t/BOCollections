package com.bocollections.backend.service.lookup;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ThrottleTest {

    @Test
    void firstCallIsImmediateAndSecondWaitsOnlyTheRemainingGap() throws Exception {
        Throttle t = new Throttle(250);

        long start = System.nanoTime();
        t.await();
        long first = (System.nanoTime() - start) / 1_000_000;
        Thread.sleep(100);
        long secondStart = System.nanoTime();
        t.await();
        long second = (System.nanoTime() - secondStart) / 1_000_000;

        assertThat(first).isLessThan(100);
        // ~150 ms remaining of the 250 ms interval, not a full 250 ms.
        assertThat(second).isBetween(120L, 240L);
    }

    @Test
    void noWaitOnceIntervalHasElapsed() throws Exception {
        Throttle t = new Throttle(50);
        t.await();
        Thread.sleep(80);
        long start = System.nanoTime();
        t.await();
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(40);
    }
}
