package app.roadlog.tracks;

import java.util.Arrays;

final class LocationCapture {
    enum Source {
        GPS("gps", "GPS"), AMAP(null, "高德"), FUSED("fused", "融合"), NETWORK("network", "网络");

        final String provider;
        final String label;

        Source(String provider, String label) {
            this.provider = provider;
            this.label = label;
        }
    }

    record Reading(Source source, GpsFilter.Fix fix, boolean previewOnly) {
        Reading(Source source, GpsFilter.Fix fix) {
            this(source, fix, false);
        }

        boolean hasAccuracy() {
            return Double.isFinite(fix.accuracyM()) && fix.accuracyM() > 0;
        }

        boolean recent(long elapsedMs) {
            long age = elapsedMs - fix.offsetMs();
            return age >= -1_000 && age < GpsFilter.GAP_MS;
        }
    }

    record Status(int gps, int amap, int fused, int network, Reading latest, Reading preview, Source trackSource) {
        static final Status EMPTY = new Status(0, 0, 0, 0, null, null, null);
    }

    private static final long PRIORITY_HOLD_MS = 5_000;
    private static final long MAX_CACHE_AGE_MS = 120_000;
    private final double maxTrackAccuracyM;
    private final GpsFilter filter = new GpsFilter();
    private final int[] reports = new int[Source.values().length];
    private final long[] usableAt = new long[Source.values().length];
    private final double[] accuracy = new double[Source.values().length];
    private Reading latest;
    private Reading preview;
    private Source trackSource;
    private TrackPoint last;

    LocationCapture(String mode) {
        maxTrackAccuracyM = trackAccuracyLimit(mode);
        Arrays.fill(usableAt, Long.MIN_VALUE);
    }

    static int trackAccuracyLimit(String mode) {
        return switch (mode) {
            case "开车", "公交", "地铁" -> 30;
            default -> 20;
        };
    }

    void previewCached(Reading reading, long elapsedMs) {
        GpsFilter.Fix fix = reading.fix();
        long age = elapsedMs - fix.offsetMs();
        if (age < -1_000 || age > MAX_CACHE_AGE_MS || !previewable(reading)) return;
        if (preview == null || fix.offsetMs() >= preview.fix().offsetMs()) preview = reading;
    }

    TrackPoint accept(Reading reading, long elapsedMs) {
        int sourceIndex = reading.source().ordinal();
        reports[sourceIndex]++;
        GpsFilter.Fix fix = reading.fix();
        if (!Geo.validCoordinates(fix.latitude(), fix.longitude()) || fix.offsetMs() > elapsedMs + 1_000) return null;
        if (reading.recent(elapsedMs)) {
            if (latest == null || fix.offsetMs() >= latest.fix().offsetMs()) latest = reading;
            if (previewable(reading) && preferPreview(reading, elapsedMs)) preview = reading;
        }
        // Android may deliver a real sample late after the screen has been off. Its measurement
        // timestamp belongs to the trip, even if it is too old to show as the current position.
        // Cached pre-trip results, preview-only readings and out-of-order points still cannot enter the track.
        if (reading.previewOnly() || fix.offsetMs() < 0 || !reading.hasAccuracy()
                || fix.accuracyM() > maxTrackAccuracyM) return null;

        if (last != null && fix.offsetMs() - last.offsetMs() < GpsFilter.MIN_SAMPLE_INTERVAL_MS) {
            // When two providers deliver the same fix, consider the preferred one for the next sample.
            if (fix.offsetMs() >= last.offsetMs() - GpsFilter.MIN_SAMPLE_INTERVAL_MS) remember(reading);
            return null;
        }
        if (preferExistingSource(reading)) return null;
        TrackPoint selected = filter.accept(fix, trackSource != null && trackSource != reading.source());
        if (selected != null) {
            remember(reading);
            trackSource = reading.source();
            last = selected;
        }
        return selected;
    }

    Status status() {
        return new Status(reports[Source.GPS.ordinal()], reports[Source.AMAP.ordinal()], reports[Source.FUSED.ordinal()],
                reports[Source.NETWORK.ordinal()], latest, preview, trackSource);
    }

    TrackPoint last() {
        return last;
    }

    private void remember(Reading reading) {
        int i = reading.source().ordinal();
        if (reading.fix().offsetMs() >= usableAt[i]) {
            usableAt[i] = reading.fix().offsetMs();
            accuracy[i] = reading.fix().accuracyM();
        }
    }

    private boolean preferExistingSource(Reading reading) {
        GpsFilter.Fix fix = reading.fix();
        long cutoff = fix.offsetMs() - PRIORITY_HOLD_MS;
        for (int source = 0; source < reading.source().ordinal(); source++) {
            if (usableAt[source] >= cutoff && !clearlyBetter(fix.accuracyM(), accuracy[source])) return true;
        }
        return last != null && reading.source() != trackSource && last.offsetMs() >= cutoff
                && clearlyBetter(last.accuracyM(), fix.accuracyM());
    }

    private static boolean clearlyBetter(double first, double second) {
        return first <= second * 0.72 && second - first >= 4;
    }

    private boolean preferPreview(Reading reading, long elapsedMs) {
        if (preview == null || !preview.recent(elapsedMs)) return true;
        if (reading.fix().offsetMs() < preview.fix().offsetMs()) return false;
        if (reading.source() == preview.source()) return true;
        return quality(reading) <= quality(preview)
                || reading.fix().offsetMs() - preview.fix().offsetMs() >= PRIORITY_HOLD_MS;
    }

    private static double quality(Reading reading) {
        return reading.hasAccuracy() ? reading.fix().accuracyM() : Double.POSITIVE_INFINITY;
    }

    private static boolean previewable(Reading reading) {
        GpsFilter.Fix fix = reading.fix();
        return Geo.validCoordinates(fix.latitude(), fix.longitude())
                && (!reading.hasAccuracy() || fix.accuracyM() <= 2_500);
    }
}
