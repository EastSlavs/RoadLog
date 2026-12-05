package app.roadlog.tracks;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.DialogInterface;
import android.content.Intent;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public final class StopConfirmationCheck extends Instrumentation {
    private RoadLogApp app;
    private LocationManager manager;
    private String activeId;
    private final StringBuilder report = new StringBuilder();
    private int index;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        boolean passed = false;
        try {
            app = (RoadLogApp) getTargetContext().getApplicationContext();
            manager = app.getSystemService(LocationManager.class);
            check("1.13".equals(app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName),
                    "version 1.13 installed");

            manager.addTestProvider("gps", false, true, false, false, true, true, true,
                    Criteria.POWER_HIGH, Criteria.ACCURACY_FINE);
            manager.setTestProviderEnabled("gps", true);
            MainActivity activity = (MainActivity) startActivitySync(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            begin();
            await(() -> clickable(activity), 15_000, "record button enabled");
            injectFix();
            await(() -> RecorderService.live.trip().pointCount() >= 1, 10_000, "first GPS fix saved");

            clickRecord(activity);
            AlertDialog dialog = awaitDialog(activity);
            runOnMainSync(() -> {
                // Repeated taps must keep a single confirmation dialog.
                button(activity).performClick();
                check(dialog == dialogOf(activity), "no duplicate dialog");
            });
            assertRecording();
            line("TAP_OK: recording remains active before confirmation");
            clickDialog(dialog, DialogInterface.BUTTON_NEGATIVE);
            await(() -> !dialogShown(activity), 8_000, "cancel dismissed dialog");
            assertRecording();
            int points = RecorderService.live.trip().pointCount();
            SystemClock.sleep(1_200);
            injectFix();
            await(() -> RecorderService.live.trip().pointCount() > points, 10_000, "GPS continues after cancellation");
            line("CANCEL_OK: GPS points continue to be saved");

            clickRecord(activity);
            AlertDialog backDialog = awaitDialog(activity);
            runOnMainSync(backDialog::cancel);
            await(() -> !dialogShown(activity), 8_000, "dialog cancellation");
            assertRecording();
            line("DISMISS_OK: cancelling dialog does not stop trip");

            PendingIntent notificationAction = notificationStopAction();
            notificationAction.send();
            AlertDialog notificationDialog = awaitDialog(activity);
            assertRecording();
            clickDialog(notificationDialog, DialogInterface.BUTTON_NEGATIVE);
            await(() -> !dialogShown(activity), 8_000, "notification cancel");
            assertRecording();
            line("NOTIFICATION_OK: actual notification action opens confirmation without stopping");

            String previousId = activeId;
            runOnMainSync(activity::finish);
            await(activity::isDestroyed, 12_000, "activity closed");
            MainActivity reopened = (MainActivity) startActivitySync(
                    RecorderService.stopConfirmationIntent(app, previousId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            AlertDialog coldDialog = awaitDialog(reopened);
            assertRecording();
            line("REOPEN_OK: confirmation works when the activity was closed");
            clickDialog(coldDialog, DialogInterface.BUTTON_POSITIVE);
            await(() -> RecorderService.live.phase() == RecorderService.Phase.IDLE, 20_000, "confirmed stop");
            Trip saved = app.store.trip(previousId);
            check(saved != null && saved.state() == Trip.COMPLETE && saved.pointCount() >= 2,
                    "trip saved completely");
            line("CONFIRM_OK: saved trip with " + saved.pointCount() + " actual points");
            // Wait for destruction of the previous service before beginning another trip.
            SystemClock.sleep(800);
            begin();
            await(() -> clickable(reopened), 12_000, "new record button");
            notificationAction.send();
            SystemClock.sleep(1_500);
            check(!dialogShown(reopened), "old notification must not prompt for the new trip");
            assertRecording();
            line("STALE_OK: prior notification cannot end a later trip");
            clickRecord(reopened);
            clickDialog(awaitDialog(reopened), DialogInterface.BUTTON_POSITIVE);
            await(() -> RecorderService.live.phase() == RecorderService.Phase.IDLE, 20_000, "second trip ended");
            runOnMainSync(reopened::finish);
            passed = true;
        } catch (Throwable e) {
            line("FAILED: " + Log.getStackTraceString(e));
        } finally {
            try {
                if (app != null && activeId != null && RecorderService.currentRecorder(activeId) != null) {
                    runOnMainSync(() -> app.startService(RecorderService.stopIntent(app, activeId)));
                }
            } catch (Throwable ignored) {}
            try { if (manager != null) manager.removeTestProvider("gps"); } catch (Throwable ignored) {}
            result.putString("stream", "\n" + report + (passed ? "STOP_CONFIRMATION_OK\n" : "STOP_CONFIRMATION_FAILED\n"));
            finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    private void begin() {
        Intent start = RecorderService.startIntent(app, "骑行");
        activeId = start.getStringExtra("trip_id");
        runOnMainSync(() -> app.startForegroundService(start));
        await(() -> RecorderService.live.phase() == RecorderService.Phase.ACTIVE
                && RecorderService.live.trip() != null && activeId.equals(RecorderService.live.trip().id()),
                35_000, "service active for new trip");
    }

    private void assertRecording() {
        check(RecorderService.live.phase() == RecorderService.Phase.ACTIVE
                && RecorderService.currentRecorder(activeId) != null
                && app.store.trip(activeId).state() == Trip.RECORDING, "trip is still recording");
    }

    private void injectFix() {
        Location l = new Location("gps");
        l.setLatitude(31.12);
        l.setLongitude(114.12 + 0.00005 * index++);
        l.setAccuracy(4f);
        l.setSpeed(4f);
        l.setSpeedAccuracyMetersPerSecond(0.5f);
        l.setAltitude(25d);
        l.setTime(System.currentTimeMillis());
        l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        manager.setTestProviderLocation("gps", l);
    }

    private PendingIntent notificationStopAction() {
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        AtomicReference<PendingIntent> action = new AtomicReference<>();
        await(() -> {
            for (StatusBarNotification status : notifications.getActiveNotifications()) {
                Notification.Action[] actions = status.getNotification().actions;
                if (actions == null) continue;
                for (Notification.Action a : actions) {
                    if ("结束记录".contentEquals(a.title)) action.set(a.actionIntent);
                }
            }
            return action.get() != null;
        }, 15_000, "notification stop action present");
        return action.get();
    }

    private void clickRecord(MainActivity activity) {
        runOnMainSync(() -> check(button(activity).performClick(), "record action dispatched"));
    }

    private boolean clickable(MainActivity activity) {
        AtomicReference<Boolean> enabled = new AtomicReference<>();
        runOnMainSync(() -> {
            View view = button(activity);
            enabled.set(view != null && view.isEnabled()
                    && RecorderService.live.phase() == RecorderService.Phase.ACTIVE);
        });
        return enabled.get();
    }

    private boolean dialogShown(MainActivity activity) {
        AtomicReference<Boolean> visible = new AtomicReference<>();
        runOnMainSync(() -> {
            AlertDialog dialog = dialogOf(activity);
            visible.set(dialog != null && dialog.isShowing());
        });
        return visible.get();
    }

    private AlertDialog awaitDialog(MainActivity activity) {
        await(() -> dialogShown(activity), 15_000, "stop confirmation shown");
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        runOnMainSync(() -> dialog.set(dialogOf(activity)));
        return dialog.get();
    }

    private void clickDialog(AlertDialog dialog, int which) {
        runOnMainSync(() -> check(dialog.getButton(which).performClick(), "dialog action dispatched"));
    }

    private static View button(MainActivity activity) {
        return (View) readField(activity, "recordButton");
    }

    private static AlertDialog dialogOf(MainActivity activity) {
        return (AlertDialog) readField(activity, "stopConfirmation");
    }

    private static Object readField(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private void line(String message) {
        report.append(message).append('\n');
        Log.i("RoadLogStopCheck", message);
    }

    private static void await(BooleanSupplier predicate, long timeout, String message) {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (!predicate.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(150);
        check(predicate.getAsBoolean(), message);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
