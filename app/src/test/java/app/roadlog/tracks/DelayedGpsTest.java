package app.roadlog.tracks;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class DelayedGpsTest {
    private static GpsFilter.Fix gps(long ms, double accuracy) {
        return new GpsFilter.Fix(ms, 30, 110 + ms * 0.00000007, accuracy, 7, 0.3);
    }

    private static TrackPoint anchor(long ms, boolean gap) {
        GpsFilter.Fix fix = gps(ms, 4);
        return new TrackPoint(ms, fix.latitude(), fix.longitude(), 7, 4, 0.3, 0, gap);
    }

    @Test public void newerFixArrivesBeforeThirteenMinutesOfRealGps() {
        LocationCapture capture = new LocationCapture("骑行");
        TrackPoint start = capture.accept(new LocationCapture.Reading(LocationCapture.Source.GPS, gps(1000, 4)), 1000);
        TrackPoint end = capture.accept(new LocationCapture.Reading(LocationCapture.Source.FUSED, gps(797000, 4)), 797000);
        assertTrue(end.gapBefore());
        List<GpsFilter.Fix> delayed = new ArrayList<>();
        for (long time = 2000; time < 797000; time += 1000) {
            GpsFilter.Fix fix = gps(time, 4);
            assertNull(capture.accept(new LocationCapture.Reading(LocationCapture.Source.GPS, fix), 798000));
            delayed.add(fix);
        }
        DelayedGps.Patch patch = DelayedGps.patch(1, start, true, end, false, delayed, 20);
        assertEquals(795, patch.inserted().size());
        assertFalse(patch.right().gapBefore());
        assertFalse(patch.inserted().stream().anyMatch(TrackPoint::gapBefore));
        assertEquals(Geo.distance(start.latitude(), start.longitude(), end.latitude(), end.longitude()),
                patch.extraDistance(), 0.1);
    }

    @Test public void sparseDataLeavesUnmeasuredDistanceOutOfTotal() {
        DelayedGps.Patch patch = DelayedGps.patch(1, anchor(1000, false), true, anchor(36000, true), true,
                List.of(gps(2000, 5), gps(2000, 5), gps(6000, 44), gps(33000, 4)), 20);
        assertEquals(2, patch.inserted().size());
        assertTrue(patch.inserted().get(1).gapBefore());
        assertEquals(0, patch.inserted().get(1).distanceM(), 0);
        assertTrue(patch.extraDistance() > 20 && patch.extraDistance() < 32);
    }

    @Test public void neverInventsFixesOrRewritesContinuousParts() {
        assertNull(DelayedGps.patch(1, anchor(1000, false), true, anchor(797000, true), true,
                List.of(), 20));
        assertNull(DelayedGps.patch(1, anchor(1000, false), true, anchor(10000, false), true,
                List.of(gps(4000, 4)), 20));
        assertNull(DelayedGps.patch(1, anchor(1000, false), true, anchor(21000, true), true,
                List.of(gps(1000, 4), gps(5000, 45), gps(20900, 3)), 20));
    }

    @Test public void firstPointAndUncertainSourceTransitionArePreserved() {
        TrackPoint end = anchor(20000, false);
        DelayedGps.Patch patch = DelayedGps.patch(0, null, false, end, false,
                List.of(gps(-1, 4), gps(1000, 4), gps(19000, 18)), 20);
        assertEquals(2, patch.inserted().size());
        assertFalse(patch.inserted().get(0).gapBefore());
        assertTrue(patch.inserted().get(1).gapBefore());
        assertTrue(patch.right().gapBefore());
        assertEquals(0, patch.extraDistance(), 0);
    }
}
