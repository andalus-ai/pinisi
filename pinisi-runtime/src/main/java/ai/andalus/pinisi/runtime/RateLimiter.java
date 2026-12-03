package ai.andalus.pinisi.runtime;

import java.util.function.LongSupplier;

/**
 * A global token bucket: {@code ratePerSecond} tokens refill continuously, the bucket holds at most that many (so a
 * burst of one second's budget is allowed), and it starts full. Callers that find it empty are refused immediately
 * rather than queued, which keeps overload from turning into unbounded latency. The clock is injectable so behaviour
 * is deterministic under test.
 */
final class RateLimiter {
    private final double tokensPerNano;
    private final double capacity;
    private final LongSupplier nanoClock;
    private double tokens;
    private long lastRefill;

    RateLimiter(int ratePerSecond, LongSupplier nanoClock) {
        if (ratePerSecond < 1) throw new IllegalArgumentException("ratePerSecond must be positive");
        this.tokensPerNano = ratePerSecond / 1_000_000_000.0;
        this.capacity = ratePerSecond;
        this.nanoClock = nanoClock;
        this.tokens = capacity;
        this.lastRefill = nanoClock.getAsLong();
    }

    synchronized boolean tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    /** Whole seconds (at least 1) until a request would be admitted, for the Retry-After header. */
    synchronized long retryAfterSeconds() {
        refill();
        double missing = Math.max(0.0, 1.0 - tokens);
        return Math.max(1L, (long) Math.ceil(missing / tokensPerNano / 1_000_000_000.0));
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        long elapsed = now - lastRefill;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + elapsed * tokensPerNano);
            lastRefill = now;
        }
    }
}
