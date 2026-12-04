package app.roadlog.tracks;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public final class RouteAccuracyTest {
    @Test
    public void interpolatesSpeedAndTimeBetweenSamples() {
        TrackPoint a = sample(2_000, 3, 0, false);
        TrackPoint b = sample(4_000, 9, 12, false);
        double fraction = Geo.segmentFraction(2.5, 3, 0, 0, 10, 0);
        Geo.Inspection picked = Geo.inspect(Arrays.asList(a, b), 0, 1, fraction);
        assertEquals(2_500, picked.offsetMs());
        assertEquals(4.5, picked.speed().metersPerSecond(), 0.001);
        assertFalse(picked.speed().calculated());
    }

    @Test
    public void mapHitSelectsPointBetweenSamples() {
        List<TrackPoint> points = Arrays.asList(sample(1_000, 3, 0, false), sample(3_000, 7, 8, false));
        var selection = RouteHit.select(points, i -> new RouteHit.Position(i * 100, 20),
                null, 25, 22, 10, 3);
        assertNotNull(selection);
        assertEquals(0.25, selection.match().fraction(), 0.001);
        assertEquals(1_500, selection.match().offsetMs());
        assertNull(RouteHit.select(points, i -> new RouteHit.Position(i * 100, 20),
                null, 25, 90, 10, 3));
    }

    @Test
    public void estimatesUnknownSpeedFromNearbyContinuousSamples() {
        TrackPoint a = sample(1_000, -1, 0, false);
        TrackPoint b = sample(2_000, -1, 5, false);
        TrackPoint c = sample(3_000, -1, 5, false);
        Geo.Speed speed = Geo.speedAt(Arrays.asList(a, b, c), 1);
        assertTrue(speed.calculated());
        assertEquals(5, speed.metersPerSecond(), 0.001);
    }

    @Test
    public void measurementsRemainAvailableAtEdgesOfAGap() {
        TrackPoint a = sample(1_000, 2, 0, false);
        TrackPoint b = sample(90_000, 8, 0, true);
        assertTrue(Geo.inspect(Arrays.asList(a, b), 0, 1, 0.5).gap());
        assertFalse(Geo.inspect(Arrays.asList(a, b), 0, 1, 0.5).speed().available());
        assertEquals(8, Geo.inspect(Arrays.asList(a, b), 0, 1, 1).speed().metersPerSecond(), 0.001);
        assertFalse(Geo.speedAt(Collections.singletonList(sample(1_000, -1, 0, false)), 0).available());
    }

    @Test
    public void tripSpeedSummaryUsesTotalElapsedTime() {
        List<TrackPoint> points = Arrays.asList(
                sample(1_000, 0, 0, false),
                sample(11_000, 4, 20, false),
                sample(21_000, 8, 80, false));
        Trip trip = new Trip("ride", "骑行", 0, 36_000, 36_000, 100, points.size(), Trip.COMPLETE);

        Geo.SpeedSummary speeds = Geo.summarizeSpeed(trip, points);

        assertEquals(8, speeds.highestMps(), 0);
        assertEquals("10.0 km/h", Formatting.speed(speeds.averageMps()));
    }

    @Test
    public void tripSpeedSummaryEstimatesMissingSpeedFromContinuousPoints() {
        List<TrackPoint> points = Arrays.asList(
                sample(1_000, TrackPoint.UNKNOWN, 0, false),
                sample(2_000, TrackPoint.UNKNOWN, 5, false),
                sample(80_000, TrackPoint.UNKNOWN, 0, true));
        Trip trip = new Trip("ride", "骑行", 0, 81_000, 81_000, 5, points.size(), Trip.COMPLETE);

        Geo.SpeedSummary speeds = Geo.summarizeSpeed(trip, points);

        assertEquals(5, speeds.highestMps(), 0);
    }

    @Test
    public void tripSpeedSummaryLeavesUnavailableValuesUnknown() {
        List<TrackPoint> points = Arrays.asList(
                sample(1_000, TrackPoint.UNKNOWN, 0, false),
                sample(80_000, TrackPoint.UNKNOWN, 0, true));
        Trip trip = new Trip("ride", "骑行", 0, 81_000, 81_000, 0, points.size(), Trip.COMPLETE);
        Geo.SpeedSummary unknown = new Geo.SpeedSummary(TrackPoint.UNKNOWN, TrackPoint.UNKNOWN);

        assertEquals(unknown, Geo.summarizeSpeed(trip, points));
        assertEquals(unknown, Geo.summarizeSpeed(trip, Collections.emptyList()));
    }

    @Test
    public void suppressesStationaryDriftAndRejectsSpikes() {
        GpsFilter filter = new GpsFilter();
        assertNotNull(filter.accept(fix(1_000, 114.30000, 0, 0.3), false));
        TrackPoint drift = filter.accept(fix(2_000, 114.30007, 0.25, 0.3), false);
        assertNotNull(drift);
        assertEquals(114.30000, drift.longitude(), 0.00000001);
        assertEquals(0, drift.distanceM(), 0);
        assertNull(filter.accept(fix(3_000, 115, 3, 0.2), false));
        TrackPoint movement = filter.accept(fix(4_000, 114.30018, 6, 0.3), false);
        assertNotNull(movement);
        assertTrue(movement.distanceM() > 10);
        assertFalse(movement.gapBefore());
    }

    @Test
    public void countsOnlyMeasuredSegmentsAndIgnoresUnreliableReportedSpeed() {
        GpsFilter filter = new GpsFilter();
        filter.accept(fix(1_000, 114.300, 5, 0.3), false);
        TrackPoint resumed = filter.accept(fix(45_000, 114.420, 10, 15), false);
        assertNotNull(resumed);
        assertTrue(resumed.gapBefore());
        assertFalse(resumed.hasSpeed());
        assertEquals(0, resumed.distanceM(), 0);
    }

    @Test
    public void mapProjectionWorksAcrossDateLine() {
        double from = Geo.worldX(179.99);
        double to = Geo.closestWorldX(Geo.worldX(-179.99), from);
        assertEquals(0.02 / 360, to - from, 0.0000001);
        assertTrue(Geo.distance(0, 179.99, 0, -179.99) < 2_300);
    }

    private static GpsFilter.Fix fix(long time, double longitude, double speed, double speedAccuracy) {
        return new GpsFilter.Fix(time, 30.54, longitude, 8, speed, speedAccuracy);
    }

    private static TrackPoint sample(long time, double speed, double distance, boolean gap) {
        return new TrackPoint(time, 30.54, 114.30, speed, 4, 0.4, distance, gap);
    }
}
