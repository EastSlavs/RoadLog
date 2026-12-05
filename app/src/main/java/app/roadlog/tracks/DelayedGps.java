package app.roadlog.tracks;

import java.util.ArrayList;
import java.util.List;

/** Merge real GPS measurements into a known sampling gap, leaving existing route geometry intact. */
final class DelayedGps {
    record Patch(int sequence, List<TrackPoint> inserted, TrackPoint right, double extraDistance) {}

    private DelayedGps() {}

    static boolean usable(GpsFilter.Fix fix, double accuracyLimit) {
        return fix.offsetMs() >= 0 && Geo.validCoordinates(fix.latitude(), fix.longitude())
                && fix.accuracyM() > 0 && fix.accuracyM() <= accuracyLimit;
    }

    // Candidates are in measurement-time order. A null left anchor means the start of the trip.
    static Patch patch(int sequence, TrackPoint left, boolean leftGps, TrackPoint right, boolean rightGps,
                       List<GpsFilter.Fix> candidates, int accuracyLimit) {
        long start = left == null ? 0 : left.offsetMs();
        if (right.offsetMs() - start < GpsFilter.GAP_MS || candidates.isEmpty()) return null;
        GpsFilter filter = new GpsFilter(left);
        List<TrackPoint> inserted = new ArrayList<>();
        double distance = 0;
        for (GpsFilter.Fix fix : candidates) {
            if (!usable(fix, accuracyLimit) || fix.offsetMs() < start
                    || right.offsetMs() - fix.offsetMs() < GpsFilter.MIN_SAMPLE_INTERVAL_MS) continue;
            TrackPoint point = filter.accept(fix, inserted.isEmpty() && left != null && !leftGps);
            if (point != null) {
                inserted.add(point);
                distance += point.distanceM();
            }
        }
        if (inserted.isEmpty()) return null;
        GpsFilter.Fix end = new GpsFilter.Fix(right.offsetMs(), right.latitude(), right.longitude(),
                right.accuracyM(), right.speedMps(), right.speedAccuracyMps());
        TrackPoint checked = filter.accept(end, !rightGps);
        // Keep the measured anchor fixed: subsequent, already-recorded segments start there.
        TrackPoint anchor = checked == null || checked.gapBefore() ? right.afterGap()
                : new TrackPoint(right.offsetMs(), right.latitude(), right.longitude(), right.speedMps(),
                    right.accuracyM(), right.speedAccuracyMps(), checked.distanceM(), false);
        return new Patch(sequence, inserted, anchor, distance + anchor.distanceM() - right.distanceM());
    }
}
