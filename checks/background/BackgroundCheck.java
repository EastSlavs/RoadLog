package app.roadlog.tracks;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.FileInputStream;
import java.lang.reflect.Field;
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
            check("1.10".equals(version), "Version 1.10 installed");
            shell("input keyevent 224");
            shell("wm dismiss-keyguard");
            lm.addTestProvider("gps", false, true, false, false, true, true, true,
                    Criteria.POWER_HIGH, Criteria.ACCURACY_FINE);
            lm.setTestProviderEnabled("gps", true);
            Activity activity = startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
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
            check(((AtomicInteger) field(recorder, "gpsBroadcastFixes")).get() >= beforeBroadcast + 12,
                    "backup GPS arrivals continued while record worker blocked");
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
