package app.roadlog.tracks;

/** Compare Android's suspend-inclusive clock with its CPU-awake clock.
 *  The class is deliberately independent of Android for regression testing. */
final class ExecutionIntervals {
    record Gap(long totalMs, long sleepMs) {
        static final Gap ZERO = new Gap(0, 0);

        long awakeMs() {
            return totalMs - sleepMs;
        }
    }

    private long elapsedAt = -1;
    private long uptimeAt;
    private Gap longest = Gap.ZERO;

    synchronized Gap mark(long elapsed, long uptime) {
        Gap gap = sinceMark(elapsed, uptime);
        if (gap.totalMs() > longest.totalMs()) longest = gap;
        elapsedAt = elapsed;
        uptimeAt = uptime;
        return gap;
    }

    synchronized Gap longestAt(long elapsed, long uptime) {
        Gap pending = sinceMark(elapsed, uptime);
        return pending.totalMs() > longest.totalMs() ? pending : longest;
    }

    private Gap sinceMark(long elapsed, long uptime) {
        if (elapsedAt < 0 || elapsed < elapsedAt || uptime < uptimeAt) return Gap.ZERO;
        long total = elapsed - elapsedAt;
        long awake = Math.min(total, uptime - uptimeAt);
        return new Gap(total, total - awake);
    }
}
