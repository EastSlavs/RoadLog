package app.roadlog.tracks;

import java.util.List;

final class Geo {
    static final double EARTH_RADIUS_M = 6_371_008.8;

    record Speed(double metersPerSecond, boolean calculated) {
        boolean available() {
            return metersPerSecond >= 0;
        }
    }

    record Inspection(long offsetMs, Speed speed, boolean gap) {}

    record SpeedSummary(double highestMps, double averageMps) {}

    record SamplingSummary(int gaps, long longestMs, long totalGapMs) {}

    private Geo() {}

    static boolean validCoordinates(double latitude, double longitude) {
        return Double.isFinite(latitude) && Double.isFinite(longitude)
                && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180;
    }

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double latDelta = Math.toRadians(lat2 - lat1) / 2;
        double lonDelta = Math.toRadians(lon2 - lon1) / 2;
        double a = Math.pow(Math.sin(latDelta), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.pow(Math.sin(lonDelta), 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.sqrt(Math.max(0, Math.min(a, 1))));
    }

    static double worldX(double longitude) {
        return (180 + longitude) / 360;
    }

    static double worldY(double latitude) {
        double clipped = Math.max(-85.05112878, Math.min(85.05112878, latitude));
        double sin = Math.sin(Math.toRadians(clipped));
        return (1 - Math.log((1 + sin) / (1 - sin)) / (2 * Math.PI)) / 2;
    }

    static double closestWorldX(double x, double reference) {
        return x + Math.rint(reference - x);
    }

    static double segmentFraction(double x, double y, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double lengthSquared = dx * dx + dy * dy;
        if (lengthSquared == 0) return 0;
        return Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / lengthSquared));
    }

    static Inspection inspect(List<TrackPoint> points, int from, int to, double fraction) {
        TrackPoint a = points.get(from);
        TrackPoint b = points.get(to);
        if (from == to || fraction <= 0) return atPoint(points, from);
        if (fraction >= 1) return atPoint(points, to);
        long offset = a.offsetMs() + Math.round((b.offsetMs() - a.offsetMs()) * fraction);
        if (b.gapBefore()) return new Inspection(offset, new Speed(TrackPoint.UNKNOWN, false), true);

        Speed first = speedAt(points, from);
        Speed second = speedAt(points, to);
        if (first.available() && second.available()) {
            double speed = first.metersPerSecond()
                    + (second.metersPerSecond() - first.metersPerSecond()) * fraction;
            return new Inspection(offset, new Speed(speed, first.calculated() || second.calculated()), false);
        }
        return new Inspection(offset, first.available() ? first : second, false);
    }

    private static Inspection atPoint(List<TrackPoint> points, int index) {
        return new Inspection(points.get(index).offsetMs(), speedAt(points, index), false);
    }

    static SpeedSummary summarizeSpeed(Trip trip, List<TrackPoint> points) {
        double highest = TrackPoint.UNKNOWN;
        boolean hasContinuousSegment = false;
        for (int i = 0; i < points.size(); i++) {
            if (i > 0 && !points.get(i).gapBefore()) hasContinuousSegment = true;
            Speed speed = speedAt(points, i);
            if (!speed.available() || !Double.isFinite(speed.metersPerSecond())) continue;
            highest = Math.max(highest, speed.metersPerSecond());
        }

        double average = hasContinuousSegment && trip.elapsedMs() > 0
                ? trip.distanceM() / (trip.elapsedMs() / 1_000.0) : TrackPoint.UNKNOWN;
        return new SpeedSummary(highest, average);
    }

    static SamplingSummary summarizeSampling(Trip trip, List<TrackPoint> points) {
        int gaps = 0;
        long longest = 0;
        long gapTime = 0;
        long previous = 0;
        for (TrackPoint point : points) {
            long interval = point.offsetMs() - previous;
            longest = Math.max(longest, interval);
            if (interval >= GpsFilter.GAP_MS) {
                gaps++;
                gapTime += interval;
            }
            previous = point.offsetMs();
        }
        long remaining = trip.elapsedMs() - previous;
        longest = Math.max(longest, remaining);
        if (remaining >= GpsFilter.GAP_MS) {
            gaps++;
            gapTime += remaining;
        }
        return new SamplingSummary(gaps, longest, gapTime);
    }

    static String describeSampling(Trip trip, List<TrackPoint> points) {
        SamplingSummary summary = summarizeSampling(trip, points);
        StringBuilder text = new StringBuilder("已保存 ").append(points.size()).append(" 点 · 用时 ")
                .append(Formatting.elapsed(trip.elapsedMs())).append("\n采样间隔 ≥15秒 ")
                .append(summary.gaps()).append(" 段 · 合计 ").append(Formatting.elapsed(summary.totalGapMs()));
        long previous = 0;
        int shown = 0;
        for (int i = 0; i <= points.size(); i++) {
            long end = i == points.size() ? trip.elapsedMs() : points.get(i).offsetMs();
            if (end - previous >= GpsFilter.GAP_MS) {
                text.append("\n").append(Formatting.clock(trip.startedAt() + previous)).append("–")
                        .append(Formatting.clock(trip.startedAt() + end)).append(" · ")
                        .append(Formatting.elapsed(end - previous));
                if (++shown == 10 && summary.gaps() > shown) {
                    text.append("\n其余 ").append(summary.gaps() - shown).append(" 段");
                    break;
                }
            }
            previous = end;
        }
        return text.toString();
    }

    static Speed speedAt(List<TrackPoint> points, int index) {
        TrackPoint point = points.get(index);
        if (point.hasSpeed()) return new Speed(point.speedMps(), false);

        // Use a short, continuous window so a single noisy position does not dominate the estimate.
        int before = index;
        int after = index;
        while (before > 0 && !points.get(before).gapBefore()
                && point.offsetMs() - points.get(before - 1).offsetMs() <= 3_000) {
            before--;
        }
        while (after + 1 < points.size() && !points.get(after + 1).gapBefore()
                && points.get(after + 1).offsetMs() - point.offsetMs() <= 3_000) {
            after++;
        }
        long elapsed = points.get(after).offsetMs() - points.get(before).offsetMs();
        if (elapsed <= 0) {
            if (index > 0 && !point.gapBefore()) before--;
            if (index + 1 < points.size() && !points.get(index + 1).gapBefore()) after++;
            elapsed = points.get(after).offsetMs() - points.get(before).offsetMs();
            if (elapsed <= 0) return new Speed(TrackPoint.UNKNOWN, true);
        }
        double meters = 0;
        for (int i = before + 1; i <= after; i++) meters += points.get(i).distanceM();
        return new Speed(meters * 1_000 / elapsed, true);
    }
}
