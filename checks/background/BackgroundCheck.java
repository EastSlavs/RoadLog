package app.roadlog.tracks;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.PendingIntent;
import android.content.Intent;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.Log;

import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public final class BackgroundCheck extends Instrumentation {
    private RoadLogApp app;
    private LocationManager lm;
    private int fixIndex;
    private CountDownLatch unblock;
    private final StringBuilder report = new StringBuilder();

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        boolean passed = false;
        try {
            app = (RoadLogApp) getTargetContext().getApplicationContext();
            lm = app.getSystemService(LocationManager.class);
            getUiAutomation();
            String version = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            check("1.12".equals(version), "Version 1.12 installed");
            shell("input keyevent 224");
            shell("wm dismiss-keyguard");
            lm.addTestProvider("gps", false, true, false, false, true, true, true,
                    Criteria.POWER_HIGH, Criteria.ACCURACY_FINE);
            lm.setTestProviderEnabled("gps", true);
            Activity activity = startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            verifyDelayedGps();
            Intent start = RecorderService.startIntent(app, "骑行");
            String tripId = start.getStringExtra("trip_id");
            runOnMainSync(() -> app.startForegroundService(start));
            await(() -> RecorderService.live.phase() == RecorderService.Phase.ACTIVE,
                    35_000, "foreground record running");
            RecorderService recorder = RecorderService.currentRecorder(tripId);
            check(recorder != null, "service instance present");
            fixes(5);
            await(() -> points() >= 4, 15_000, "foreground fixes stored");
            line("FOREGROUND points=" + points());

            shell("input keyevent 3");
            shell("input keyevent 223");
            shell("dumpsys battery unplug");
            shell("cmd deviceidle force-idle deep");
            RecordingWakeups wake = (RecordingWakeups) field(recorder, "wakeups");
            await(wake::screenOff, 15_000, "screen-off state");
            PowerManager power = app.getSystemService(PowerManager.class);
            check(!power.isInteractive(), "actual screen off");
            await(() -> flag(wake, "alarmArmed"), 15_000, "OS wake alarm scheduled");
            int screenOffInitial = points();
            fixes(8);
            await(() -> points() >= screenOffInitial + 6, 12_000, "screen-off points continued");
            check(RecorderService.live.background().screenOffPoints() >= 6, "screen-off point counter");
            line("SCREEN_OFF points=" + points() + "; inIdle=" + power.isDeviceIdleMode()
                    + "; wake=" + wake.summary());

            int providerInitial = points();
            block((Handler) field(recorder, "control"));
            fixes(17);
            await(() -> points() >= providerInitial + 14, 10_000, "recording continued while provider maintenance blocked");
            unblock.countDown();
            line("BLOCKED_PROVIDER points+=" + (points() - providerInitial));
            check(maxGap(recorder, "monitorIntervals") < 13_000, "monitor remained active");

            int beforeBlock = points();
            int beforeBroadcast = ((AtomicInteger) field(recorder, "gpsBroadcastFixes")).get();
            block((Handler) field(recorder, "worker"));
            fixes(17);
            check(points() == beforeBlock, "record worker deliberately blocked");
            AtomicInteger broadcastCount = (AtomicInteger) field(recorder, "gpsBroadcastFixes");
            await(() -> broadcastCount.get() >= beforeBroadcast + 12, 10_000,
                    "batched backup GPS arrivals continued while record worker blocked");
            check(maxGap(recorder, "monitorIntervals") < 13_000, "independent monitor continued");
            check(maxGap(recorder, "workerIntervals") >= 14_000, "record worker stall detected");
            unblock.countDown();
            await(() -> points() >= beforeBlock + 14, 20_000, "queued genuine GPS points persisted after worker released");
            fixes(2);
            line("BLOCKED_RECORD points+=" + (points() - beforeBlock));
            String health = RecorderService.healthSummary();
            line(health);
            Trip current = app.store.trip(tripId);
            check(current != null && current.pointCount() >= 40, "preserved actual points");
            check(app.store.points(tripId, 0).stream().skip(1).noneMatch(TrackPoint::gapBefore),
                    "no false discontinuity due to blocked worker/maintenance");
            runOnMainSync(() -> app.startService(new Intent(app, RecorderService.class).setAction(RecorderService.STOP)));
            await(() -> RecorderService.live.phase() == RecorderService.Phase.IDLE, 20_000, "trip saved and service stopped");
            await(() -> flag(wake, "closed") && !flag(wake, "alarmArmed"), 15_000, "alarm and sensor cleanup");
            check(!flag(recorder, "wakeLockClaimed"), "wake lock released");
            Trip saved = app.store.trip(tripId);
            check(saved.state() == Trip.COMPLETE && saved.pointCount() >= 40, "saved completed trip");
            line("STOP_OK points=" + saved.pointCount() + " distance=" + saved.distanceM());
            passed = true;
            runOnMainSync(activity::finish);
        } catch (Throwable error) {
            line("FAILED: " + Log.getStackTraceString(error));
        } finally {
            if (unblock != null) unblock.countDown();
            try {
                if (app != null && RecorderService.live.running()) {
                    runOnMainSync(() -> app.startService(new Intent(app, RecorderService.class).setAction(RecorderService.STOP)));
                }
            } catch (Throwable ignored) {}
            try { if (lm != null) lm.removeTestProvider("gps"); } catch (Throwable ignored) {}
            try { shell("cmd deviceidle unforce"); shell("dumpsys battery reset"); shell("input keyevent 224"); } catch (Throwable ignored) {}
            result.putString("stream", "\n" + report + (passed ? "BACKGROUND_CHECK_OK\n" : "BACKGROUND_CHECK_FAILED\n"));
            finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    private void line(String text) {
        report.append(text).append('\n');
        Log.i("RoadLogCheck", text);
    }

    private void verifyDelayedGps() throws Exception {
        // Suppress incidental emulator network/fused fixes for this deterministic route.
        for (String provider : List.of("network", "fused")) {
            lm.addTestProvider(provider, false, false, false, false, false, true, true,
                    Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            lm.setTestProviderEnabled(provider, true);
        }
        try {
            long base = SystemClock.elapsedRealtimeNanos() - 65_000_000_000L;
            Intent start = RecorderService.startIntent(app, "骑行")
                    .putExtra("elapsed_nanos", base).putExtra("started_at", System.currentTimeMillis() - 65_000);
            String id = start.getStringExtra("trip_id");
            runOnMainSync(() -> app.startForegroundService(start));
            await(() -> RecorderService.live.phase() == RecorderService.Phase.ACTIVE, 30_000, "delayed trip started");
            shell("input keyevent 223");
            await(() -> !app.getSystemService(PowerManager.class).isInteractive(), 10_000, "actual screen off");
            PendingIntent delivery = GpsFixReceiver.pending(app, id, PendingIntent.FLAG_NO_CREATE);
            check(delivery != null, "real GPS PendingIntent registered");
            sendBatch(delivery, List.of(sample(base, 1, 4), sample(base, 23, 4), sample(base, 58, 4)));
            await(() -> app.store.trip(id).pointCount() == 3, 15_000, "newest anchors saved first");
            List<Location> late = new ArrayList<>();
            for (int i = 2; i <= 22; i++) late.add(sample(base, i, 4));
            for (int i : new int[]{24, 25, 56, 57, 2}) late.add(sample(base, i, 4));
            late.add(sample(base, 40, 44));  // Fails the existing cycling accuracy requirement.
            late.add(sample(base, -1, 4));  // Before the user started recording.
            sendBatch(delivery, late);
            await(() -> staged(id) == 25, 20_000, "genuine late samples staged once");
            runOnMainSync(() -> app.startService(RecorderService.stopIntent(app, id)));
            await(() -> RecorderService.live.phase() == RecorderService.Phase.IDLE, 20_000, "flush and save");
            Trip saved = app.store.trip(id);
            List<TrackPoint> points = app.store.points(id, 0);
            check(saved.state() == Trip.COMPLETE && saved.pointCount() == 28 && points.size() == 28,
                    "exact persisted samples; duplicate, pre-trip and coarse samples excluded");
            long previous = -1;
            int breaks = 0;
            double distance = 0;
            for (TrackPoint p : points) {
                check(p.offsetMs() > previous, "measurement order");
                if (p.gapBefore()) {
                    breaks++;
                    check(previous == 25_000 && p.offsetMs() == 56_000 && p.distanceM() == 0,
                            "unobserved 31 seconds remain a gap");
                }
                distance += p.distanceM();
                previous = p.offsetMs();
            }
            check(breaks == 1 && distance > 0 && Math.abs(distance - saved.distanceM()) < 0.001,
                    "distance exactly matches continuous observed segments");
            check(staged(id) == 0 && app.store.diagnosis(id).contains("补收入轨 25 个 GPS 点"),
                    "diagnosis persisted after end and journal committed");
            line("DELAYED_GPS_OK stored=28 recovered=25 remaining_gap=31s missing_distance=0");
        } finally {
            for (String provider : List.of("network", "fused")) lm.removeTestProvider(provider);
            shell("input keyevent 224");
            shell("wm dismiss-keyguard");
        }
    }

    private long staged(String id) {
        return android.database.DatabaseUtils.longForQuery(app.store.getReadableDatabase(),
                "SELECT COUNT(*) FROM delayed_gps WHERE trip_id=?", new String[]{id});
    }

    private static Location sample(long baseNanos, int second, int accuracy) {
        Location fix = new Location("gps");
        fix.setLatitude(30);
        fix.setLongitude(110 + second * 0.00007);
        fix.setAccuracy(accuracy);
        fix.setSpeed(7);
        fix.setSpeedAccuracyMetersPerSecond(0.3f);
        long tick = baseNanos + second * 1_000_000_000L;
        fix.setElapsedRealtimeNanos(tick);
        fix.setTime(System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - tick) / 1_000_000);
        return fix;
    }

    private void sendBatch(PendingIntent delivery, List<Location> fixes) throws PendingIntent.CanceledException {
        delivery.send(app, 0, new Intent().putExtra(LocationManager.KEY_LOCATIONS, fixes.toArray(new Parcelable[0])));
    }

    private String shell(String command) throws Exception {
        try (ParcelFileDescriptor out = getUiAutomation().executeShellCommand(command);
                FileInputStream input = new FileInputStream(out.getFileDescriptor())) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private void fixes(int count) {
        for (int i = 0; i < count; i++) {
            Location location = new Location("gps");
            location.setLatitude(31.12);
            location.setLongitude(114.12 + 0.00010 * fixIndex++);
            location.setAccuracy(4f);
            location.setSpeed(10f);
            location.setSpeedAccuracyMetersPerSecond(0.5f);
            location.setAltitude(25d);
            location.setTime(System.currentTimeMillis());
            location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            lm.setTestProviderLocation("gps", location);
            SystemClock.sleep(1150);
        }
    }

    private static int points() {
        Trip trip = RecorderService.live.trip();
        return trip == null ? 0 : trip.pointCount();
    }

    private void block(Handler handler) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        unblock = release;
        check(handler.post(() -> {
            entered.countDown();
            try { release.await(45, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }), "test blocking task queued");
        check(entered.await(15, TimeUnit.SECONDS), "test blocking task entered");
    }

    private static long maxGap(Object recorder, String field) throws Exception {
        return ((ExecutionIntervals) field(recorder, field)).longestAt(
                SystemClock.elapsedRealtime(), SystemClock.uptimeMillis()).totalMs();
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static boolean flag(Object target, String name) {
        try { return (Boolean) field(target, name); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static void await(BooleanSupplier condition, long timeout, String message) {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(150);
        check(condition.getAsBoolean(), message);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
