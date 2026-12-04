package app.roadlog.tracks;

final class LocationWatchdog {
    static final long CHECK_INTERVAL_MS = 5_000;
    private static final long CACHE_AFTER_MS = 3_000;
    private static final long INITIAL_RETRY_DELAY_MS = 20_000;
    private static final long MAX_RETRY_DELAY_MS = 60_000;

    private final long startedAtMs;
    private long lastFixMs = -1;
    private long nextRetryMs;
    private long retryDelayMs = INITIAL_RETRY_DELAY_MS;

    LocationWatchdog(long startedAtMs) {
        this.startedAtMs = startedAtMs;
        nextRetryMs = startedAtMs + GpsFilter.GAP_MS;
    }

    synchronized long lastFixMs() {
        return lastFixMs;
    }

    synchronized void observe(long fixMs, long nowMs) {
        if (fixMs < 0 || fixMs <= lastFixMs || fixMs > nowMs + 1_000) return;
        lastFixMs = fixMs;
        if (nowMs - fixMs < GpsFilter.GAP_MS) {
            nextRetryMs = fixMs + GpsFilter.GAP_MS;
            retryDelayMs = INITIAL_RETRY_DELAY_MS;
        }
    }

    synchronized boolean shouldReadCache(long nowMs) {
        return sinceFix(nowMs) >= CACHE_AFTER_MS;
    }

    synchronized boolean shouldRetry(long nowMs) {
        return nowMs >= nextRetryMs && sinceFix(nowMs) >= GpsFilter.GAP_MS;
    }

    synchronized void retried(long nowMs) {
        nextRetryMs = nowMs + retryDelayMs;
        retryDelayMs = Math.min(MAX_RETRY_DELAY_MS, retryDelayMs * 2);
    }

    private long sinceFix(long nowMs) {
        return nowMs - Math.max(startedAtMs, lastFixMs);
    }
}
