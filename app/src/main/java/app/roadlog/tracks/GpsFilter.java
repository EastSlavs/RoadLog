package app.roadlog.tracks;

final class GpsFilter {
    static final long GAP_MS = 15_000;
    static final long MIN_SAMPLE_INTERVAL_MS = 650;
    private static final double MAX_SPEED_MPS = 160;

    record Fix(long offsetMs, double latitude, double longitude, double accuracyM,
               double speedMps, double speedAccuracyMps) {}

    private TrackPoint previous;
    private long stoppedSince = -1;

    GpsFilter() {}

    GpsFilter(TrackPoint previous) {
        this.previous = previous;
    }

    TrackPoint accept(Fix fix, boolean sourceChanged) {
        if (!Geo.validCoordinates(fix.latitude(), fix.longitude()) || fix.offsetMs() < 0
                || !Double.isFinite(fix.accuracyM()) || fix.accuracyM() <= 0) {
            return null;
        }

        double speed = trustedSpeed(fix);
        double speedAccuracy = speed >= 0 && Double.isFinite(fix.speedAccuracyMps())
                ? fix.speedAccuracyMps() : TrackPoint.UNKNOWN;
        double lat = fix.latitude();
        double lon = fix.longitude();
        double step = 0;
        boolean gap = false;
        if (previous != null) {
            long elapsed = fix.offsetMs() - previous.offsetMs();
            if (elapsed < MIN_SAMPLE_INTERVAL_MS) return null;
            gap = elapsed >= GAP_MS;

            double rawStep = Geo.distance(previous.latitude(), previous.longitude(), lat, lon);
            double uncertainty = Math.min(45, previous.accuracyM() + fix.accuracyM());
            if (sourceChanged && !gap) {
                gap = !continuousSourceChange(fix, speed, elapsed, rawStep, uncertainty);
            }
            if (!gap && rawStep > MAX_SPEED_MPS * elapsed / 1_000 + uncertainty) return null;
            if (!gap && previous.hasSpeed() && speed >= 0) {
                double fastest = Math.max(speed, previous.speedMps());
                long sinceMotion = stoppedSince >= 0 ? fix.offsetMs() - stoppedSince : elapsed;
                if (rawStep > (fastest + 10) * Math.max(elapsed, sinceMotion) / 1_000 + uncertainty) {
                    return null;
                }
            }

            if (!gap && (isDrift(rawStep, fix.accuracyM(), speed)
                    || sourceChanged && stationarySourceChange(rawStep, speed, uncertainty))) {
                lat = previous.latitude();
                lon = previous.longitude();
                if (stoppedSince < 0) stoppedSince = previous.offsetMs();
            } else {
                step = gap ? 0 : rawStep;
                stoppedSince = -1;
            }
        }
        previous = new TrackPoint(fix.offsetMs(), lat, lon, speed, fix.accuracyM(),
                speedAccuracy, step, gap);
        return previous;
    }

    private boolean continuousSourceChange(Fix fix, double speed, long elapsedMs, double meters, double uncertainty) {
        if (previous.accuracyM() > 12 || fix.accuracyM() > 12) return false;
        if (speed < 0 && !previous.hasSpeed()) return meters <= 2.5;
        double expectedSpeed = speed < 0 ? previous.speedMps()
                : previous.hasSpeed() ? (speed + previous.speedMps()) / 2 : speed;
        double seconds = elapsedMs / 1_000.0;
        return meters <= expectedSpeed * seconds + Math.max(uncertainty, 3 * seconds);
    }

    private boolean stationarySourceChange(double meters, double speed, double uncertainty) {
        return speed < 0 && previous.hasSpeed() && previous.speedMps() < 0.35 && meters <= uncertainty;
    }

    private boolean isDrift(double meters, double accuracy, double speed) {
        if (speed >= 0 && speed < 0.35) {
            double stationaryRadius = Math.max(7, Math.min(35, (accuracy + previous.accuracyM()) * 1.2));
            return meters < stationaryRadius;
        }
        if (speed < 0) {
            return meters < Math.max(2.5, 0.65 * Math.min(accuracy, previous.accuracyM()));
        }
        return false;
    }

    private static double trustedSpeed(Fix fix) {
        double speed = fix.speedMps();
        if (!Double.isFinite(speed) || speed < 0 || speed > MAX_SPEED_MPS) return TrackPoint.UNKNOWN;
        double accuracy = fix.speedAccuracyMps();
        if (accuracy >= 0 && accuracy > Math.min(4, Math.max(1.25, 0.4 * speed))) {
            return TrackPoint.UNKNOWN;
        }
        return speed;
    }
}
