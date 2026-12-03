package ai.andalus.pinisi.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RateLimiterTest {
    private static final long SECOND = 1_000_000_000L;
    private final AtomicLong now = new AtomicLong(5 * SECOND);

    private int drain(RateLimiter limiter) {
        int granted = 0;
        while (limiter.tryAcquire() && granted < 10_000) granted++;
        return granted;
    }

    @Test void startsFullAllowsExactlyOneSecondOfBurstThenRefuses() {
        var limiter = new RateLimiter(5, now::get);
        assertEquals(5, drain(limiter));
        assertFalse(limiter.tryAcquire());
    }

    @Test void refillsContinuouslyAtTheConfiguredRate() {
        var limiter = new RateLimiter(10, now::get);
        drain(limiter);
        now.addAndGet(SECOND / 10 - 1);
        assertFalse(limiter.tryAcquire(), "a hair before the next token");
        now.addAndGet(1);
        assertTrue(limiter.tryAcquire(), "exactly one token has accrued");
        assertFalse(limiter.tryAcquire());
        now.addAndGet(SECOND / 2);
        assertEquals(5, drain(limiter), "half a second at 10/s is five requests");
    }

    @Test void idleTimeNeverBanksMoreThanOneSecondOfBudget() {
        var limiter = new RateLimiter(4, now::get);
        drain(limiter);
        now.addAndGet(3600 * SECOND);
        assertEquals(4, drain(limiter), "an hour of idleness is still only the burst");
    }

    @Test void aClockThatGoesBackwardsGrantsNothingAndBreaksNothing() {
        var limiter = new RateLimiter(2, now::get);
        drain(limiter);
        now.addAndGet(-10 * SECOND);
        assertFalse(limiter.tryAcquire());
        now.addAndGet(10 * SECOND + SECOND);
        assertTrue(limiter.tryAcquire(), "and it recovers once time moves on again");
    }

    @Test void retryAfterIsAtLeastOneSecondAndRoundsUp() {
        var slow = new RateLimiter(1, now::get);
        drain(slow);
        assertEquals(1, slow.retryAfterSeconds());
        now.addAndGet(SECOND / 2);
        assertEquals(1, slow.retryAfterSeconds(), "half a second left rounds up to a whole second");

        var fast = new RateLimiter(1000, now::get);
        drain(fast);
        assertEquals(1, fast.retryAfterSeconds(), "never advertises 0 seconds");

        var verySlow = new RateLimiter(1, now::get);
        drain(verySlow);
        assertTrue(verySlow.retryAfterSeconds() >= 1);
    }

    @Test void concurrentCallersCannotExceedTheBudget() throws Exception {
        var limiter = new RateLimiter(100, now::get);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        var granted = new AtomicInteger();
        var start = new CountDownLatch(1);
        try {
            for (int t = 0; t < 16; t++) {
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 50; i++) if (limiter.tryAcquire()) granted.incrementAndGet();
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(100, granted.get(), "800 attempts against a frozen clock admit exactly the burst");
    }

    @Test void aNonPositiveRateIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(0, now::get));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(-3, now::get));
    }
}
