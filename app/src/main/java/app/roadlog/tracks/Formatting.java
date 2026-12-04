package app.roadlog.tracks;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class Formatting {
    private Formatting() {}

    static String elapsed(long ms) {
        long seconds = Math.max(0, ms) / 1_000;
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60);
    }

    static String kilometers(double meters) {
        return String.format(Locale.ROOT, "%.2f", meters / 1_000);
    }

    static String speed(double mps) {
        return String.format(Locale.ROOT, "%.1f km/h", mps * 3.6);
    }

    static String dateTime(long ms) {
        return date(ms, "yyyy/MM/dd HH:mm");
    }

    static String clock(long ms) {
        return date(ms, "HH:mm:ss");
    }

    static String date(long ms, String pattern) {
        return new SimpleDateFormat(pattern, Locale.ROOT).format(new Date(ms));
    }
}
