package app.roadlog.tracks;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ExecutionIntervalsTest {
    @Test public void distinguishesSuspendFromBlockedThread() {
        ExecutionIntervals timing = new ExecutionIntervals();
        timing.mark(10_000, 8_000);
        ExecutionIntervals.Gap suspend = timing.mark(273_000, 13_000);
        assertEquals(263_000, suspend.totalMs());
        assertEquals(258_000, suspend.sleepMs());
        assertEquals(5_000, suspend.awakeMs());
        ExecutionIntervals.Gap blocked = timing.mark(536_000, 276_000);
        assertEquals(263_000, blocked.totalMs());
        assertEquals(0, blocked.sleepMs());
        assertEquals(263_000, blocked.awakeMs());
    }

    @Test public void retainsLongestGapAfterResumingNormalSchedule() {
        ExecutionIntervals timing = new ExecutionIntervals();
        timing.mark(1000, 1000);
        timing.mark(6000, 6000);
        timing.mark(36_000, 11_000);
        timing.mark(41_000, 16_000);
        assertEquals(new ExecutionIntervals.Gap(30_000, 25_000), timing.longestAt(46_000, 21_000));
    }

    @Test public void reportsCurrentlyStalledLoopWithoutWaitingForItToResume() {
        ExecutionIntervals timing = new ExecutionIntervals();
        timing.mark(1000, 1000);
        timing.mark(6000, 6000);
        assertEquals(new ExecutionIntervals.Gap(180_000, 0), timing.longestAt(186_000, 186_000));
    }

    @Test public void neverProducesNegativeSleepTime() {
        ExecutionIntervals timing = new ExecutionIntervals();
        timing.mark(1000, 1000);
        assertEquals(new ExecutionIntervals.Gap(5000, 0), timing.mark(6000, 6001));
        assertEquals(ExecutionIntervals.Gap.ZERO, timing.mark(10, 10));
    }
}
