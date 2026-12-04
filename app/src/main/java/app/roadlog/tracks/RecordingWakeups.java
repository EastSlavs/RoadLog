package app.roadlog.tracks;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Best-effort hardware motion wake-ups and an inexact OS alarm while a trip
 *  is active and the screen is off. Never reconstruct coordinates from motion. */
final class RecordingWakeups {
    static final long ALARM_AFTER_MS = 90_000;
    private static final String TAG = "RoadLogLocation";

    private final Context context;
    private final String tripId;
    private final PowerManager power;
    private final Handler control;
    private final Handler monitor;
    private final BooleanSupplier active;
    private final Runnable check;
    private final SensorManager sensors;
    private final AlarmManager alarms;
    private final AtomicInteger sensorEvents = new AtomicInteger();
    private final AtomicInteger alarmSchedules = new AtomicInteger();
    private final AtomicInteger alarmEvents = new AtomicInteger();
    private volatile boolean screenOff;
    private volatile boolean alarmArmed;
    private volatile boolean alarmFailed;
    private volatile String sensorStatus = "等待检测";
    private volatile boolean closed;
    private boolean screenReceiverRegistered;
    private Sensor accelerometer;
    private Sensor significantMotion;
    private boolean accelRegistered;
    private volatile boolean triggerRegistered;

    RecordingWakeups(Context context, String tripId, PowerManager power, Handler control,
                     Handler monitor, BooleanSupplier active, Runnable check) {
        this.context = context;
        this.tripId = tripId;
        this.power = power;
        this.control = control;
        this.monitor = monitor;
        this.active = active;
        this.check = check;
        sensors = context.getSystemService(SensorManager.class);
        alarms = context.getSystemService(AlarmManager.class);
    }

    // All registration changes happen on the control thread, including close().
    void start() {
        if (!active.getAsBoolean()) return;
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(screenReceiver, filter, null, monitor, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(screenReceiver, filter, null, monitor);
            }
            screenReceiverRegistered = true;
        } catch (RuntimeException ex) {
            Log.w(TAG, "Screen-state receiver unavailable", ex);
        }
        screenOff = !power.isInteractive();
        try {
            if (sensors != null) {
                accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true);
                significantMotion = sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION, true);
            }
        } catch (RuntimeException ex) {
            Log.w(TAG, "Wake-up motion sensor detection failed", ex);
        }
        update();
    }

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ignored, Intent intent) {
            if (closed || !active.getAsBoolean()) return;
            screenOff = Intent.ACTION_SCREEN_OFF.equals(intent.getAction());
            control.post(RecordingWakeups.this::update);
            check.run();
        }
    };

    boolean screenOff() {
        return screenOff;
    }

    /** Called during maintenance to catch a missed screen-state notification. */
    void refresh() {
        if (closed || !active.getAsBoolean()) return;
        screenOff = !power.isInteractive();
        update();
    }

    private void update() {
        if (closed || !active.getAsBoolean()) return;
        if (screenOff) {
            armAlarm();
            armSensors();
        } else {
            disarmAlarm();
            disarmSensors();
        }
    }

    private void armAlarm() {
        if (alarmArmed || alarms == null) return;
        try {
            // Inexact and subject to Android's idle quotas. No exact-alarm permission.
            PendingIntent delivery = RecordingWakeReceiver.pending(context, tripId, PendingIntent.FLAG_UPDATE_CURRENT);
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + ALARM_AFTER_MS, delivery);
            alarmArmed = true;
            alarmSchedules.incrementAndGet();
            alarmFailed = false;
        } catch (RuntimeException ex) {
            alarmFailed = true;
            Log.w(TAG, "Idle wake-up check unavailable", ex);
        }
    }

    void alarmArrived() {
        if (closed || !active.getAsBoolean()) return;
        alarmEvents.incrementAndGet();
        monitor.post(check);
        control.post(() -> {
            alarmArmed = false;
            update();
        });
    }

    private void disarmAlarm() {
        if (!alarmArmed && !alarmFailed) return;
        RecordingWakeReceiver.cancel(context, tripId);
        alarmArmed = false;
    }

    private void armSensors() {
        if (accelRegistered || triggerRegistered || sensors == null) return;
        try {
            if (accelerometer != null && accelerometer.isWakeUpSensor()) {
                accelRegistered = sensors.registerListener(accelListener, accelerometer,
                        1_000_000, 3_000_000, monitor);
                if (accelRegistered) {
                    sensorStatus = "唤醒型加速度计";
                    return;
                }
            }
            if (significantMotion != null && significantMotion.isWakeUpSensor()) {
                triggerRegistered = true;
                if (sensors.requestTriggerSensor(motionListener, significantMotion)) {
                    sensorStatus = "显著运动唤醒";
                    return;
                }
                triggerRegistered = false;
            }
            sensorStatus = accelerometer == null && significantMotion == null ? "设备不支持" : "注册未成功";
        } catch (RuntimeException ex) {
            triggerRegistered = false;
            sensorStatus = "注册失败";
            Log.w(TAG, "Wake-up motion registration failed", ex);
        }
    }

    private void disarmSensors() {
        if (sensors != null) {
            if (accelRegistered) sensors.unregisterListener(accelListener);
            if (triggerRegistered) sensors.cancelTriggerSensor(motionListener, significantMotion);
        }
        accelRegistered = false;
        triggerRegistered = false;
        sensorStatus = accelerometer != null ? "唤醒型加速度计（亮屏暂停）"
                : significantMotion != null ? "显著运动唤醒（亮屏暂停）" : "设备不支持";
    }

    private final SensorEventListener accelListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (closed || !screenOff || !active.getAsBoolean()) return;
            sensorEvents.incrementAndGet();
            check.run(); // Values are discarded; only the OS wake-up event is used.
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    private final TriggerEventListener motionListener = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent event) {
            if (closed || !active.getAsBoolean()) return;
            triggerRegistered = false; // One-shot sensor unregisters itself.
            if (!screenOff) return;
            sensorEvents.incrementAndGet();
            monitor.post(check);
            control.post(RecordingWakeups.this::update);
        }
    };

    String summary() {
        return "运动唤醒 " + sensorStatus + " · " + sensorEvents.get() + " 次\n"
                + "系统唤醒检查 " + (alarmArmed ? "已安排" : alarmFailed ? "安排失败" : "未安排")
                + " · 已安排 " + alarmSchedules.get() + " 次 · 已触发 " + alarmEvents.get() + " 次";
    }

    void close() {
        closed = true;
        try {
            disarmSensors();
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not unregister motion wake-ups", ex);
        }
        RecordingWakeReceiver.cancel(context, tripId);
        alarmArmed = false;
        if (screenReceiverRegistered) {
            try {
                context.unregisterReceiver(screenReceiver);
            } catch (RuntimeException ignored) {
                // Receiver was already removed by the system.
            }
            screenReceiverRegistered = false;
        }
    }
}
