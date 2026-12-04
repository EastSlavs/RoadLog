package app.roadlog.tracks;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public final class LocationWatchdogTest {
    @Test
    public void retriesStalledLocationWithIncreasingDelay() {
        LocationWatchdog watch = new LocationWatchdog(0);
        assertFalse(watch.shouldRetry(14_999));
        assertTrue(watch.shouldRetry(15_000));
        watch.retried(15_000);
        assertFalse(watch.shouldRetry(34_999));
        assertTrue(watch.shouldRetry(35_000));
        watch.retried(35_000);
        assertFalse(watch.shouldRetry(74_999));
        assertTrue(watch.shouldRetry(75_000));
    }

    @Test
    public void duplicatesAndDelayedSamplesDoNotHideTheStall() {
        LocationWatchdog watch = new LocationWatchdog(0);
        watch.observe(1_000, 1_000);
        watch.observe(1_000, 20_000);
        watch.observe(2_000, 20_000);
        assertTrue(watch.shouldReadCache(20_000));
        assertTrue(watch.shouldRetry(20_000));
        watch.retried(20_000);
        watch.observe(21_000, 21_000);
        assertFalse(watch.shouldRetry(35_999));
        assertTrue(watch.shouldRetry(36_000));
        assertEquals(21_000, watch.lastFixMs());
    }

    @Test
    public void samplingSummaryIncludesEndsAndLongPauses() {
        List<TrackPoint> points = List.of(
                new TrackPoint(20_000, 31, 114, 6, 4, 0.5, 0, false),
                new TrackPoint(21_000, 31, 114.00005, 6, 4, 0.5, 5, false),
                new TrackPoint(421_000, 31, 114.01, 6, 4, 0.5, 0, true));
        Trip trip = new Trip("test", "骑行", 0, 739_000, 739_000, 5, points.size(), Trip.COMPLETE);
        Geo.SamplingSummary result = Geo.summarizeSampling(trip, points);
        assertEquals(3, result.gaps());
        assertEquals(400_000, result.longestMs());
        assertEquals(738_000, result.totalGapMs());
    }
}
