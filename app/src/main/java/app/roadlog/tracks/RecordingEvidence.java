package app.roadlog.tracks;

import java.util.ArrayList;
import java.util.List;

/** Worker-owned observations of delivery-time stalls. No coordinates or trip names are included. */
final class RecordingEvidence {
    record Mark(long elapsed, long uptime, int checks, int gps, int coarseGps) {}
    private record Stall(Mark start, Mark end) {
        long duration() { return end.elapsed() - start.elapsed(); }
    }

    private final List<Stall> stalls = new ArrayList<>();
    private Mark lastWrite;

    void wrote(Mark now) {
        if (lastWrite != null && now.elapsed() - lastWrite.elapsed() >= GpsFilter.GAP_MS) {
            stalls.add(new Stall(lastWrite, now));
            stalls.sort((a, b) -> Long.compare(b.duration(), a.duration()));
            if (stalls.size() > 5) stalls.remove(stalls.size() - 1);
        }
        lastWrite = now;
    }

    String summary(long tripStart, Mark now) {
        StringBuilder result = new StringBuilder();
        List<Stall> shown = new ArrayList<>(stalls);
        if (lastWrite != null && now.elapsed() - lastWrite.elapsed() >= GpsFilter.GAP_MS) {
            shown.add(new Stall(lastWrite, now));
        }
        if (shown.isEmpty()) return "";
        result.append("\n写入停顿（按写入时刻，含恢复时的回调）");
        for (Stall stall : shown) {
            Mark a = stall.start();
            Mark b = stall.end();
            long asleep = Math.max(0, stall.duration() - (b.uptime() - a.uptime()));
            result.append("\n").append(Formatting.clock(tripStart + a.elapsed())).append("–")
                    .append(Formatting.clock(tripStart + b.elapsed()))
                    .append(" · CPU 休眠 ").append(Formatting.elapsed(asleep))
                    .append(" · 监控 ").append(b.checks() - a.checks())
                    .append(" · 新 GPS ").append(b.gps() - a.gps())
                    .append("（精度不足 ").append(b.coarseGps() - a.coarseGps()).append("）");
        }
        return result.toString();
    }
}
