package app.roadlog.tracks;

import org.junit.Test;

import static app.roadlog.tracks.LocationCapture.Source.*;
import static org.junit.Assert.*;

public final class LocationCaptureTest {
    @Test
    public void cachedCoordinatesCanCenterMapWithoutBecomingRoutePoints() {
        LocationCapture capture = new LocationCapture("步行");
        LocationCapture.Reading cached = reading(GPS, -7_000, 114.30, 9);
        capture.previewCached(cached, 0);
        assertSame(cached, capture.status().preview());
        assertNull(capture.last());
        assertEquals(0, capture.status().gps());
        assertNull(capture.accept(cached, 200));
        assertEquals(1, capture.status().gps());
        assertNull(capture.last());
    }

    @Test
    public void coarseCallbackIsVisibleButDoesNotMoveTheTrack() {
        LocationCapture capture = new LocationCapture("步行");
        LocationCapture.Reading coarse = reading(NETWORK, 1_000, 114.30, 125);
        assertNull(capture.accept(coarse, 1_100));
        assertEquals(1, capture.status().network());
        assertSame(coarse, capture.status().latest());
        assertSame(coarse, capture.status().preview());
        assertNull(capture.last());
    }

    @Test
    public void adequateFusedNetworkAndAmapSamplesCanStartRoutes() {
        for (LocationCapture.Source source : new LocationCapture.Source[]{FUSED, NETWORK, AMAP}) {
            LocationCapture capture = new LocationCapture("步行");
            TrackPoint start = capture.accept(reading(source, 1_000, 114.30, 16), 1_050);
            assertNotNull(start);
            assertSame(source, capture.status().trackSource());
            assertFalse(start.gapBefore());
            assertEquals(0, start.distanceM(), 0);
        }
    }

    @Test
    public void coarseGpsAndFusedReadingsArePreviewOnlyForWalking() {
        LocationCapture capture = new LocationCapture("步行");
        assertNull(capture.accept(reading(GPS, 1_000, 114.30, 62), 1_020));
        var rough = reading(FUSED, 2_000, 114.30, 44);
        assertNull(capture.accept(rough, 2_020));
        assertSame(rough, capture.status().preview());
        assertNotNull(capture.accept(reading(GPS, 3_000, 114.30, 20), 3_020));
        assertEquals(2, capture.status().gps());
        assertEquals(3_000, capture.last().offsetMs());
    }

    @Test
    public void preciseFusedFixCanOverrideRecentLessPreciseGps() {
        LocationCapture capture = new LocationCapture("骑行");
        assertNotNull(capture.accept(reading(GPS, 1_000, 114.30, 19), 1_020));
        TrackPoint better = capture.accept(reading(FUSED, 2_000, 114.30, 7), 2_020);
        assertNotNull(better);
        assertSame(FUSED, capture.status().trackSource());
        assertTrue(better.gapBefore());
        assertNull(capture.accept(reading(GPS, 3_000, 114.30, 18), 3_020));
        assertSame(FUSED, capture.status().trackSource());
    }

    @Test
    public void amapsCachedResponseCannotEnterTheTrack() {
        LocationCapture capture = new LocationCapture("步行");
        LocationCapture.Reading point = reading(AMAP, 1_000, 114.30, 10);
        var cached = new LocationCapture.Reading(AMAP, point.fix(), true);
        assertNull(capture.accept(cached, 1_020));
        assertEquals(1, capture.status().amap());
        assertSame(cached, capture.status().preview());
    }

    @Test
    public void satelliteDuplicatesTakePriorityAtNextSampleWithoutAddingSourceJump() {
        LocationCapture capture = new LocationCapture("步行");
        assertNotNull(capture.accept(reading(FUSED, 1_000, 114.30, 20), 1_050));
        assertNull(capture.accept(reading(GPS, 1_030, 114.30, 12), 1_050));
        assertNull(capture.accept(reading(FUSED, 2_000, 114.30, 20), 2_050));
        TrackPoint gps = capture.accept(reading(GPS, 2_030, 114.3002, 10), 2_050);
        assertNotNull(gps);
        assertTrue(gps.gapBefore());
        assertEquals(0, gps.distanceM(), 0);
        assertSame(GPS, capture.status().trackSource());
    }

    @Test
    public void fallbackResumesAfterSatelliteStopsAndCorruptOrStaleFixesAreSkipped() {
        LocationCapture capture = new LocationCapture("步行");
        assertNotNull(capture.accept(reading(GPS, 1_000, 114.30, 18), 1_010));
        assertNull(capture.accept(reading(FUSED, 3_000, 114.30, 20), 3_010));
        TrackPoint fused = capture.accept(reading(FUSED, 6_100, 114.3005, 20), 6_110);
        assertNotNull(fused);
        assertTrue(fused.gapBefore());
        assertEquals(0, fused.distanceM(), 0);
        assertNull(capture.accept(reading(GPS, 6_900, 220, 8), 7_000));
        assertNull(capture.accept(reading(GPS, 6_000, 114.30, 20), 30_000));
        assertSame(FUSED, capture.status().trackSource());
    }

    @Test
    public void delayedMeasurementsStillEnterTheRouteWithOriginalTimestamps() {
        LocationCapture capture = new LocationCapture("骑行");
        assertNotNull(capture.accept(reading(GPS, 1_000, 114.30, 4), 1_020));
        double total = 0;
        for (int second = 2; second <= 739; second++) {
            long deliveredAt = second <= 289 ? second * 1_000L + 20 : 739_020;
            TrackPoint point = capture.accept(reading(GPS, second * 1_000L, 114.30 + second * 0.00007, 4),
                    deliveredAt);
            assertNotNull(point);
            assertFalse(point.gapBefore());
            assertTrue(point.distanceM() > 0);
            total += point.distanceM();
        }
        assertEquals(739_000, capture.last().offsetMs());
        assertEquals(Geo.distance(30.54, 114.30, 30.54, 114.30 + 739 * 0.00007), total, 1);
        assertFalse(capture.status().preview().recent(760_000));
        assertNull(capture.accept(reading(GPS, 738_000, 114.30, 4), 739_020));
        assertNull(capture.accept(reading(GPS, 741_000, 114.30, 4), 739_020));
    }

    @Test
    public void preciseMovingProviderChangePreservesDistance() {
        LocationCapture capture = new LocationCapture("骑行");
        assertNotNull(capture.accept(moving(GPS, 1_000, 114.30000, 8), 1_010));
        TrackPoint switched = capture.accept(moving(FUSED, 2_000, 114.30007, 3), 2_010);
        assertNotNull(switched);
        assertFalse(switched.gapBefore());
        assertTrue(switched.distanceM() > 6);
    }

    @Test
    public void unreliableSwitchAndMissingTimeAreStillGaps() {
        GpsFilter filter = new GpsFilter();
        filter.accept(moving(GPS, 1_000, 114.30, 4).fix(), false);
        TrackPoint jump = filter.accept(moving(FUSED, 2_000, 114.32, 4).fix(), true);
        assertTrue(jump.gapBefore());
        assertEquals(0, jump.distanceM(), 0);
        TrackPoint gap = filter.accept(moving(FUSED, 30_000, 114.322, 4).fix(), false);
        assertTrue(gap.gapBefore());
        assertEquals(0, gap.distanceM(), 0);
    }

    private static LocationCapture.Reading moving(LocationCapture.Source source, long time, double longitude,
                                                   double accuracy) {
        return new LocationCapture.Reading(source, new GpsFilter.Fix(time, 30.54, longitude, accuracy, 6.5, 0.5));
    }

    private static LocationCapture.Reading reading(LocationCapture.Source source, long time, double longitude,
                                                    double accuracy) {
        return new LocationCapture.Reading(source, new GpsFilter.Fix(time, 30.54, longitude, accuracy,
                TrackPoint.UNKNOWN, TrackPoint.UNKNOWN));
    }
}
