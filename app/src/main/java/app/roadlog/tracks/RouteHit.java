package app.roadlog.tracks;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

final class RouteHit {
    record Position(double x, double y) {}
    record Match(int from, int to, double fraction, double error, long offsetMs) {}
    record Selection(Match match, boolean multipleVisits) {}

    private RouteHit() {}

    static Selection select(List<TrackPoint> points, IntFunction<Position> position, Match selected,
                            double x, double y, double tolerance, double ambiguity) {
        Match closest = null;
        List<Match> matches = new ArrayList<>();
        Position prior = null;
        for (int i = 0; i < points.size(); i++) {
            Position b = position.apply(i);
            Position a = i == 0 ? b : prior;
            prior = b;
            if (a == null || b == null) continue;
            int from = Math.max(0, i - 1);
            double fraction = Geo.segmentFraction(x, y, a.x(), a.y(), b.x(), b.y());
            double error = distance(a, b, fraction, x, y);
            if (error > tolerance) continue;
            long start = points.get(from).offsetMs();
            long time = start + Math.round((points.get(i).offsetMs() - start) * fraction);
            Match hit = new Match(from, i, fraction, error, time);
            if (closest == null || hit.error() < closest.error()) closest = hit;
            matches.add(hit);
        }
        if (closest == null) return null;

        // A second tap near the selected spot can reveal a separate pass along the same road.
        Match next = null;
        Match first = closest;
        int distinct = 0;
        long previous = Long.MIN_VALUE / 2;
        boolean sameLocation = false;
        if (selected != null) {
            Position a = position.apply(selected.from());
            Position b = position.apply(selected.to());
            sameLocation = a != null && b != null && distance(a, b, selected.fraction(), x, y) <= ambiguity;
        }
        for (Match hit : matches) {
            if (hit.error() > closest.error() + ambiguity || hit.offsetMs() - previous < 8_000) continue;
            if (distinct == 0) first = hit;
            distinct++;
            previous = hit.offsetMs();
            if (sameLocation && next == null && hit.offsetMs() - selected.offsetMs() >= 8_000) next = hit;
        }
        Match chosen = sameLocation && distinct > 1 ? (next == null ? first : next) : closest;
        return new Selection(chosen, distinct > 1);
    }

    private static double distance(Position a, Position b, double f, double x, double y) {
        return Math.hypot(x - (a.x() + (b.x() - a.x()) * f), y - (a.y() + (b.y() - a.y()) * f));
    }
}
