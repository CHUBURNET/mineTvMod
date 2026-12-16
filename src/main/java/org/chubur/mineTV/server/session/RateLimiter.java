package org.chubur.mineTV.server.session;

/** Thread-safe token bucket: {@code perSecond} tokens, refilled continuously, burst = one second. */
public final class RateLimiter {

    private double tokens;
    private long lastRefillNanos;

    /** Creates a full bucket. */
    public RateLimiter() {
        this.tokens = Double.MAX_VALUE;
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * Takes one token.
     *
     * @param perSecond current limit (from config, so reloads apply immediately); &lt;= 0 disables limiting
     * @param nowNanos  monotonic time
     * @return whether the action is allowed
     */
    public synchronized boolean tryAcquire(int perSecond, long nowNanos) {
        if (perSecond <= 0) {
            return true;
        }
        double elapsed = (nowNanos - lastRefillNanos) / 1_000_000_000.0;
        lastRefillNanos = nowNanos;
        tokens = Math.min(perSecond, tokens + elapsed * perSecond);
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }
}
