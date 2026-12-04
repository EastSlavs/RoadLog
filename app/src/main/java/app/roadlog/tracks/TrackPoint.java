package app.roadlog.tracks;

record TrackPoint(long offsetMs, double latitude, double longitude, double speedMps,
                  double accuracyM, double speedAccuracyMps, double distanceM, boolean gapBefore) {
    static final double UNKNOWN = -1;

    boolean hasSpeed() {
        return speedMps >= 0;
    }

    TrackPoint afterGap() {
        return new TrackPoint(offsetMs, latitude, longitude, speedMps, accuracyM, speedAccuracyMps, 0, true);
    }
}
