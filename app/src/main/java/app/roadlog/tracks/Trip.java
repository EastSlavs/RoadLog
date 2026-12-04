package app.roadlog.tracks;

record Trip(String id, String mode, long startedAt, long endedAt, long elapsedMs,
            double distanceM, int pointCount, int state, String customName) {
    static final int RECORDING = 0;
    static final int COMPLETE = 1;
    static final int INTERRUPTED = 2;
    static final int MAX_NAME_LENGTH = 48;

    Trip(String id, String mode, long startedAt, long endedAt, long elapsedMs,
         double distanceM, int pointCount, int state) {
        this(id, mode, startedAt, endedAt, elapsedMs, distanceM, pointCount, state, "");
    }

    static boolean isCustomName(String name) {
        return name != null && name.equals(name.trim())
                && name.codePointCount(0, name.length()) <= MAX_NAME_LENGTH
                && name.codePoints().noneMatch(Character::isISOControl);
    }

    String displayName() {
        return customName.isEmpty() ? mode : mode + " - " + customName;
    }

    Trip withPoint(TrackPoint point) {
        return new Trip(id, mode, startedAt, endedAt, Math.max(elapsedMs, point.offsetMs()),
                distanceM + point.distanceM(), pointCount + 1, state, customName);
    }
}
