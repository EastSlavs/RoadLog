package app.roadlog.tracks;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.GnssMeasurementRequest;
import android.location.GnssMeasurementsEvent;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.StringJoiner;
import java.util.UUID;

public final class RecorderService extends Service {
    private static final String START = "app.roadlog.tracks.START";
    static final String STOP = "app.roadlog.tracks.STOP";
    static final String CONFIRM_STOP = "app.roadlog.tracks.CONFIRM_STOP";
    private static final String MODE = "mode";
    private static final String TRIP_ID = "trip_id";
    private static final String STARTED_AT = "started_at";
    private static final String ELAPSED_NANOS = "elapsed_nanos";

    static final String CHANNEL = "route-recording";
    private static final String LOG_TAG = "RoadLogLocation";
    private static final int NOTIFICATION = 41;
    private static final long HEARTBEAT_MS = 10_000;
    private static final int FLUSH_RECOVERY = 1;
    static final int FLUSH_FINISH = 2;
    private static final long FINAL_FLUSH_TIMEOUT_MS = 2_000;

    enum Phase { IDLE, STARTING, ACTIVE, STOPPING }

    record Background(int points, int screenOffPoints, long lastCallbackAtMs, boolean resumed,
                      int retries, long longestSampleIntervalMs, long longestCheckIntervalMs,
                      boolean gpsBroadcastActive, int gpsBroadcastFixes, boolean fullTrackingRequested) {
        static final Background EMPTY = new Background(0, 0, -1, false, 0, 0, 0, false, 0, false);
    }

    record Live(Phase phase, Trip trip, TrackPoint lastPoint, long startedElapsedMs, LocationCapture.Status capture,
                int satellites, int satellitesUsed, String enabledSources, String amapError, String error,
                String savedNotice, long event, Background background) {
        boolean running() {
            return phase != Phase.IDLE;
        }

        long elapsed() {
            return trip == null ? 0 : Math.max(0, SystemClock.elapsedRealtime() - startedElapsedMs);
        }

        boolean hasRecentFix() {
            return lastPoint != null && elapsed() - lastPoint.offsetMs() < 6_000;
        }
    }

    static volatile Live live = emptyState(Phase.IDLE, null, null, 0);
    private static volatile RecorderService activeRecorder;

    static RecorderService currentRecorder(String tripId) {
        RecorderService recorder = activeRecorder;
        return recorder != null && tripId != null && tripId.equals(recorder.recordingId)
                && !recorder.stopRequested ? recorder : null;
    }

    static RecorderService gpsRecorder(String tripId) {
        RecorderService recorder = activeRecorder;
        return recorder != null && tripId != null && tripId.equals(recorder.recordingId)
                && !recorder.done && (!recorder.stopRequested || recorder.stopOffsetMs >= 0) ? recorder : null;
    }

    static Intent startIntent(Context context, String mode) {
        return new Intent(context, RecorderService.class).setAction(START)
                .putExtra(MODE, mode)
                .putExtra(TRIP_ID, UUID.randomUUID().toString())
                .putExtra(STARTED_AT, System.currentTimeMillis())
                .putExtra(ELAPSED_NANOS, SystemClock.elapsedRealtimeNanos());
    }

    static Intent stopIntent(Context context, String id) {
        return new Intent(context, RecorderService.class).setAction(STOP).putExtra(TRIP_ID, id);
    }

    static Intent stopConfirmationIntent(Context context, String id) {
        return new Intent(context, MainActivity.class).setAction(CONFIRM_STOP)
                .setData(android.net.Uri.fromParts("roadlog-confirm-stop", id, null))
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    // Only the recording worker mutates capture, trip and the database. LocationManager
    // requests and notification IPC run on a separate control loop. A lightweight monitor
    // dispatches genuine platform fixes and checks both loops without waiting on either.
    private final ConcurrentHashMap<LocationCapture.Source, ProviderListener> listeners = new ConcurrentHashMap<>();
    private final Set<ProviderListener> registeredListeners = ConcurrentHashMap.newKeySet();
    private final Set<LocationCapture.Source> enabledSources = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<LocationCapture.Source, LocationWatchdog> locationWatches =
            new ConcurrentHashMap<>();
    private final EnumMap<LocationCapture.Source, Long> processedOffsets = new EnumMap<>(LocationCapture.Source.class);
    // Only the record worker accesses these measured intervals, in trip time.
    private final TreeMap<Long, Long> samplingGaps = new TreeMap<>();
    private final ExecutionIntervals monitorIntervals = new ExecutionIntervals();
    private final ExecutionIntervals workerIntervals = new ExecutionIntervals();
    private final ExecutionIntervals controlIntervals = new ExecutionIntervals();
    private final ExecutionIntervals gpsArrivalIntervals = new ExecutionIntervals();
    private final AtomicBoolean controlQueued = new AtomicBoolean();
    private final AtomicBoolean workerProbeQueued = new AtomicBoolean();
    private final AtomicInteger gpsBroadcastFixes = new AtomicInteger();
    private final AtomicInteger monitorChecks = new AtomicInteger();
    private final AtomicInteger gpsFixesSeen = new AtomicInteger();
    private final AtomicInteger coarseGpsFixes = new AtomicInteger();
    private final RecordingEvidence evidence = new RecordingEvidence();
    private int accuracyLimit;
    private String previousDiagnosis = "";
    private long lastDiagnosisAt;
    private volatile long stopOffsetMs = -1;
    private HandlerThread thread;
    private HandlerThread controlThread;
    private HandlerThread monitorThread;
    private Handler worker;
    private Handler control;
    private Handler monitor;
    private volatile RecordingWakeups wakeups;
    private LocationManager locationManager;
    private NotificationManager notifications;
    private PowerManager power;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean wakeLockClaimed;
    private volatile PendingIntent gpsDelivery;
    private RoadLogApp app;
    private RideStore store;
    private Trip trip;
    private LocationCapture capture;
    private AmapFixes amapFixes;
    private String amapError;
    private long startedElapsedNanos;
    private long resumeAfterOffsetMs;
    private volatile long lastCallbackAtMs = -1;
    private long lastStoredOffsetMs;
    private long longestSampleIntervalMs;
    private long lastControlRequestMs;
    private long lastNotificationMs;
    private volatile long lastGpsArrivalOffset = -1;
    private volatile int locationRetries;
    private long gpsFixAtPreviousRetry = Long.MIN_VALUE;
    private volatile boolean monitorsReady;
    private int backgroundPoints;
    private int screenOffPoints;
    private int satellites = -1;
    private int satellitesUsed;
    private int recordingStartId;
    private boolean resumed;
    private boolean needsResumeGap;
    private boolean gnssRegistered;
    private volatile boolean fullTrackingRegistered;
    private boolean started;
    private volatile boolean done;
    private String recordingId;
    private volatile boolean stopRequested;

    @Override
    public void onCreate() {
        super.onCreate();
        app = (RoadLogApp) getApplication();
        store = app.store;
        notifications = getSystemService(NotificationManager.class);
        locationManager = getSystemService(LocationManager.class);
        power = getSystemService(PowerManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel(CHANNEL, "行程记录", NotificationManager.IMPORTANCE_LOW));
        thread = new HandlerThread("roadlog-record");
        controlThread = new HandlerThread("roadlog-provider");
        monitorThread = new HandlerThread("roadlog-monitor");
        thread.start();
        controlThread.start();
        monitorThread.start();
        worker = new Handler(thread.getLooper());
        control = new Handler(controlThread.getLooper());
        monitor = new Handler(monitorThread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (STOP.equals(action)) {
            String expectedId = intent.getStringExtra(TRIP_ID);
            // A delayed action for a previous trip must never end a new trip.
            if (expectedId != null && !expectedId.equals(recordingId)) {
                if (!started) stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (started && !stopRequested) {
                stopOffsetMs = elapsed();
                stopRequested = true;
                // Consume the original start request. The newer stop command keeps this instance alive until saving ends.
                stopSelfResult(recordingStartId);
                Live old = live;
                live = new Live(Phase.STOPPING, old.trip(), old.lastPoint(), old.startedElapsedMs(), old.capture(),
                        old.satellites(), old.satellitesUsed(), old.enabledSources(), old.amapError(),
                        null, null, old.event(), old.background());
                drainAndFinish();
            } else if (!started) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }

        if (START.equals(action) && !started) {
            String mode = intent.getStringExtra(MODE);
            String id = intent.getStringExtra(TRIP_ID);
            long startedAt = intent.getLongExtra(STARTED_AT, 0);
            startedElapsedNanos = intent.getLongExtra(ELAPSED_NANOS, 0);
            if (!RideStore.isModeName(mode) || id == null || startedAt <= 0
                    || startedElapsedNanos <= 0 || startedElapsedNanos > SystemClock.elapsedRealtimeNanos()) {
                idle("记录请求已失效，请重新开始", null);
                stopSelf();
                return START_NOT_STICKY;
            }
            boolean replay = (flags & (START_FLAG_REDELIVERY | START_FLAG_RETRY)) != 0;
            Trip previous = replay ? app.interruptedRecording : null;
            app.interruptedRecording = null;
            if (replay && (previous == null || !id.equals(previous.id()) || !allowsBackgroundLocation())) {
                idle("后台记录已中断，已采到的数据可在历史中查看", null);
                stopSelf();
                return START_NOT_STICKY;
            }
            try {
                Notification first = notification((replay ? "正在接续 " : "准备记录 ") + mode, "正在请求定位", id);
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                } else {
                    startForeground(NOTIFICATION, first);
                }
            } catch (SecurityException | IllegalStateException ex) {
                idle("无法开始定位，请检查定位权限后重试", null);
                stopSelf();
                return START_NOT_STICKY;
            }
            started = true;
            recordingStartId = startId;
            recordingId = id;
            activeRecorder = this;
            holdRecordingWakeLock();
            wakeups = new RecordingWakeups(this, id, power, control, monitor,
                    () -> !stopRequested && !done, this::requestMaintenance);
            live = emptyState(Phase.STARTING, null, null, live.event());
            worker.post(() -> beginTrip(id, mode, startedAt, previous));
            return START_REDELIVER_INTENT;
        }
        return START_NOT_STICKY;
    }

    private boolean allowsBackgroundLocation() {
        return Build.VERSION.SDK_INT < 29 || checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("WakelockTimeout") // Held only by this active recording service, with both stop and destroy releasing it.
    private synchronized void holdRecordingWakeLock() {
        if (stopRequested) return;
        try {
            if (wakeLock == null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoadLog:TripRecording");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
            wakeLockClaimed = wakeLock.isHeld();
        } catch (RuntimeException ex) {
            wakeLockClaimed = false;
            Log.w(LOG_TAG, "Recording wake lock could not be acquired", ex);
        }
    }

    private synchronized void releaseRecordingWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } finally {
            wakeLockClaimed = false;
        }
    }

    static boolean hasLocationProvider(LocationManager manager) {
        if (manager == null) return false;
        List<String> providers = manager.getAllProviders();
        for (LocationCapture.Source source : LocationCapture.Source.values()) {
            if (source.provider != null && providers.contains(source.provider)) return true;
        }
        return false;
    }

    static boolean locationEnabled(LocationManager manager) {
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return manager.isLocationEnabled();
        List<String> enabled = manager.getProviders(true);
        for (LocationCapture.Source source : LocationCapture.Source.values()) {
            if (source.provider != null && enabled.contains(source.provider)) return true;
        }
        return false;
    }

    private void beginTrip(String id, String mode, long startedAt, Trip previous) {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                finishTrip("请授予精确定位权限后重新开始", false);
                return;
            }
            if (!locationEnabled(locationManager)) {
                finishTrip("请打开手机定位后重新开始", false);
                return;
            }

            capture = new LocationCapture(mode);
            accuracyLimit = LocationCapture.trackAccuracyLimit(mode);
            List<String> available = locationManager.getAllProviders();
            for (LocationCapture.Source source : LocationCapture.Source.values()) {
                if (source.provider == null || !available.contains(source.provider)) continue;
                // GPS and fused positioning are expected to return a continuous stream. A
                // network-only device also needs recovery, but ordinary network fixes are sparse.
                if (source != LocationCapture.Source.NETWORK
                        || !available.contains(LocationManager.GPS_PROVIDER) && !available.contains("fused")) {
                    locationWatches.put(source, new LocationWatchdog(elapsed()));
                }
                subscribe(source);
            }
            if (available.contains(LocationManager.GPS_PROVIDER)) {
                observeSatellites();
                requestFullTracking();
                requestGpsBroadcast();
            }
            if (listeners.isEmpty() && gpsDelivery == null) {
                finishTrip("系统无法提供定位，请检查手机的定位设置", false);
                return;
            }
            resumed = previous != null;
            if (resumed) {
                previousDiagnosis = store.diagnosis(previous.id());
                if (previousDiagnosis.length() > 6000) {
                    previousDiagnosis = previousDiagnosis.substring(previousDiagnosis.length() - 6000);
                }
                needsResumeGap = previous.pointCount() > 0;
                List<TrackPoint> savedPoints = store.points(previous.id(), 0);
                for (TrackPoint point : savedPoints) rememberRecordedOffset(point.offsetMs());
                resumeAfterOffsetMs = savedPoints.isEmpty() ? -1 : lastStoredOffsetMs;
                trip = store.checkpoint(previous, elapsed(), Trip.RECORDING);
            } else {
                trip = store.start(id, mode, startedAt);
            }
            startAmap();
            long now = SystemClock.elapsedRealtime();
            long uptime = SystemClock.uptimeMillis();
            monitorIntervals.mark(now, uptime);
            workerIntervals.mark(now, uptime);
            controlIntervals.mark(now, uptime);
            evidence.wrote(evidenceMark());
            monitorsReady = true;
            publish();
            worker.postDelayed(heartbeat, HEARTBEAT_MS);
            control.post(() -> {
                try {
                    if (wakeups != null) wakeups.start();
                } catch (RuntimeException ex) {
                    Log.w(LOG_TAG, "Optional recording wake assistance unavailable", ex);
                }
            });
            monitor.post(checkLocation);
        } catch (RuntimeException ex) {
            finishTrip("无法开始记录，请检查定位权限和可用存储空间", true);
        }
    }

    @SuppressLint("MissingPermission")
    private void requestFullTracking() {
        if (Build.VERSION.SDK_INT < 31 || fullTrackingRegistered) return;
        try {
            // Request continuous satellite tracking while recording. Raw satellite measurements
            // are not retained or used as coordinates.
            fullTrackingRegistered = locationManager.registerGnssMeasurementsCallback(
                    new GnssMeasurementRequest.Builder().setFullTracking(true).build(),
                    monitor::post, fullTrackingCallback);
        } catch (RuntimeException | LinkageError ex) {
            Log.w(LOG_TAG, "Full GNSS tracking is unavailable", ex);
        }
    }

    private final GnssMeasurementsEvent.Callback fullTrackingCallback = new GnssMeasurementsEvent.Callback() {};

    private LocationRequest systemRequest(LocationCapture.Source source, long maxDelayMs) {
        int quality = source == LocationCapture.Source.NETWORK
                ? LocationRequest.QUALITY_BALANCED_POWER_ACCURACY : LocationRequest.QUALITY_HIGH_ACCURACY;
        return new LocationRequest.Builder(1_000)
                .setMinUpdateIntervalMillis(GpsFilter.MIN_SAMPLE_INTERVAL_MS)
                .setMinUpdateDistanceMeters(0)
                .setMaxUpdateDelayMillis(maxDelayMs)
                .setQuality(quality)
                .build();
    }

    @SuppressLint("MissingPermission")
    private void requestGpsBroadcast() {
        if (stopRequested) return;
        try {
            PendingIntent delivery = GpsFixReceiver.pending(this, recordingId, PendingIntent.FLAG_UPDATE_CURRENT);
            if (Build.VERSION.SDK_INT >= 31) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        systemRequest(LocationCapture.Source.GPS, 8_000), delivery);
            } else {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, delivery);
            }
            gpsDelivery = delivery;
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                enabledSources.add(LocationCapture.Source.GPS);
            }
        } catch (RuntimeException ex) {
            Log.w(LOG_TAG, "GPS broadcast registration failed", ex);
            if (gpsDelivery == null) GpsFixReceiver.cancel(this, recordingId);
        }
    }

    void deliverGpsBroadcast(List<Location> locations) {
        if (done || stopRequested && stopOffsetMs < 0) return;
        gpsBroadcastFixes.addAndGet(locations.size());
        // Do not hold a BroadcastReceiver PendingResult until SQLite/IPC completes.
        for (Location location : locations) enqueueReading(reading(LocationCapture.Source.GPS, location));
    }

    private boolean flushGps(int requestCode) {
        PendingIntent delivery = gpsDelivery;
        if (Build.VERSION.SDK_INT < 31 || delivery == null) return false;
        try {
            locationManager.requestFlush(LocationManager.GPS_PROVIDER, delivery, requestCode);
            return true;
        } catch (RuntimeException ex) {
            Log.w(LOG_TAG, "GPS buffer could not be flushed", ex);
            return false;
        }
    }

    private void drainAndFinish() {
        if (Build.VERSION.SDK_INT < 31 || gpsDelivery == null) {
            worker.post(() -> finishTrip(null, false));
            return;
        }
        // A blocked provider must never prevent a user-confirmed stop.
        worker.postDelayed(() -> finishTrip(null, false), FINAL_FLUSH_TIMEOUT_MS);
        control.post(() -> {
            if (!done && !flushGps(FLUSH_FINISH)) gpsFlushComplete(FLUSH_FINISH);
        });
    }

    void gpsFlushComplete(int code) {
        if (code == FLUSH_FINISH && stopOffsetMs >= 0 && !done) {
            worker.post(() -> finishTrip(null, false));
        }
    }

    void onWakeCheck() {
        RecordingWakeups assist = wakeups;
        if (assist != null) assist.alarmArrived();
    }

    private void startAmap() {
        AmapSettings settings = AmapSettings.load(this);
        if (!settings.locationEnabled()) return;
        try {
            amapFixes = new AmapFixes(getApplicationContext(), settings, startedElapsedNanos, new AmapFixes.Listener() {
                @Override
                public void onReading(LocationCapture.Reading reading) {
                    enqueueReading(reading);
                }

                @Override
                public void onError(String detail) {
                    worker.post(() -> {
                        if (done || stopRequested) return;
                        amapError = detail;
                        publish();
                    });
                }
            });
            enabledSources.add(LocationCapture.Source.AMAP);
        } catch (Exception | LinkageError ex) {
            amapError = "高德定位启动失败";
            Log.w(LOG_TAG, "Amap positioning could not start: " + ex.getClass().getSimpleName());
        }
    }

    @SuppressLint("MissingPermission") // beginTrip checks precise location; SecurityException is handled below.
    private void subscribe(LocationCapture.Source source) {
        ProviderListener listener = new ProviderListener(source);
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                locationManager.requestLocationUpdates(source.provider, systemRequest(source, 0), monitor::post, listener);
            } else {
                locationManager.requestLocationUpdates(source.provider, 1_000L, 0f, listener, monitor.getLooper());
            }
        } catch (RuntimeException ex) {
            Log.w(LOG_TAG, "Location request failed for " + source.provider, ex);
            return;
        }

        // Replace only after the new request succeeds; do not create a GPS subscription gap.
        registeredListeners.add(listener);
        ProviderListener previous = listeners.put(source, listener);
        if (previous != null) {
            try {
                locationManager.removeUpdates(previous);
                registeredListeners.remove(previous);
            } catch (RuntimeException ex) {
                Log.w(LOG_TAG, "Could not remove the previous " + source.provider + " listener", ex);
            }
        }
        if (locationManager.isProviderEnabled(source.provider)) enabledSources.add(source);
        try {
            Location cached = locationManager.getLastKnownLocation(source.provider);
            if (cached != null) {
                LocationCapture.Reading preview = reading(source, cached);
                worker.post(() -> {
                    if (done || stopRequested || capture == null) return;
                    capture.previewCached(preview, elapsed());
                });
            }
        } catch (RuntimeException ex) {
            Log.d(LOG_TAG, "No cached position for " + source.provider);
        }
    }

    @SuppressLint("MissingPermission")
    private void recoverLocation(LocationCapture.Source source, LocationWatchdog watch, long now) {
        if (!locationManager.isProviderEnabled(source.provider)) {
            enabledSources.remove(source);
            return;
        }
        enabledSources.add(source);
        if (watch.shouldReadCache(now)) {
            Location cached = locationManager.getLastKnownLocation(source.provider);
            if (cached != null) {
                LocationCapture.Reading reading = reading(source, cached);
                if (reading.fix().offsetMs() > watch.lastFixMs() && reading.recent(now)) enqueueReading(reading);
            }
        }
        if (!watch.shouldRetry(now) || done || stopRequested) return;
        TrackPoint last = live.lastPoint();
        if (source != LocationCapture.Source.GPS && last != null
                && now - last.offsetMs() < GpsFilter.GAP_MS) return;

        watch.retried(now);
        locationRetries++;
        // Give the existing system delivery a chance to return buffered fixes. If the
        // next retry still sees the same fix, renew both subscriptions.
        if (source == LocationCapture.Source.GPS) {
            long lastFix = watch.lastFixMs();
            if (lastFix == gpsFixAtPreviousRetry || !flushGps(FLUSH_RECOVERY)) requestGpsBroadcast();
            gpsFixAtPreviousRetry = lastFix;
            requestFullTracking();
            if (!gnssRegistered) observeSatellites();
        }
        if (!stopRequested) subscribe(source);
        Log.i(LOG_TAG, "Refreshed stalled " + source.provider + " location request");
    }

    // No SQLite, location Binder or notification work on this monitor. Its clock measures
    // actual time between executions even if the record/control loop is blocked.
    private final Runnable checkLocation = new Runnable() {
        @Override
        public void run() {
            if (done || stopRequested || !monitorsReady) return;
            monitorChecks.incrementAndGet();
            long now = SystemClock.elapsedRealtime();
            long uptime = SystemClock.uptimeMillis();
            ExecutionIntervals.Gap gap = monitorIntervals.mark(now, uptime);
            if (gap.totalMs() >= GpsFilter.GAP_MS) {
                Log.w(LOG_TAG, "Monitor gap " + gap.totalMs() + "ms; CPU sleep "
                        + gap.sleepMs() + "ms; awake " + gap.awakeMs() + "ms");
            }
            if (workerProbeQueued.compareAndSet(false, true)) {
                if (!worker.post(() -> {
                    workerProbeQueued.set(false);
                    workerIntervals.mark(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                    if (!done && !stopRequested && trip != null) publish();
                })) workerProbeQueued.set(false);
            }
            requestMaintenance();
            monitor.postDelayed(this, LocationWatchdog.CHECK_INTERVAL_MS);
        }
    };

    /** Runs on the monitor, including after an OS wake-up. Coalesce maintenance work
     *  so a blocked location service cannot cause an unbounded queue of retries. */
    private void requestMaintenance() {
        if (done || stopRequested || !monitorsReady) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastControlRequestMs < LocationWatchdog.CHECK_INTERVAL_MS) return;
        if (!controlQueued.compareAndSet(false, true)) return;
        lastControlRequestMs = now;
        if (!control.post(() -> {
            try {
                ExecutionIntervals.Gap gap = controlIntervals.mark(
                        SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                if (gap.totalMs() >= GpsFilter.GAP_MS) {
                    Log.w(LOG_TAG, "Provider check gap " + gap.totalMs() + "ms; CPU sleep " + gap.sleepMs() + "ms");
                }
                if (done || stopRequested) return;
                if (gap.totalMs() >= GpsFilter.GAP_MS) flushGps(FLUSH_RECOVERY);
                holdRecordingWakeLock();
                try {
                    if (wakeups != null) wakeups.refresh();
                } catch (RuntimeException ex) {
                    Log.w(LOG_TAG, "Wake assistance refresh failed", ex);
                }
                for (LocationCapture.Source source : LocationCapture.Source.values()) {
                    LocationWatchdog watch = locationWatches.get(source);
                    if (watch == null || stopRequested || done) continue;
                    try {
                        recoverLocation(source, watch, elapsed());
                    } catch (RuntimeException ex) {
                        Log.w(LOG_TAG, "Location recovery failed for " + source.provider, ex);
                    }
                }
                refreshNotification();
            } finally {
                controlQueued.set(false);
            }
        })) controlQueued.set(false);
    }

    private void refreshNotification() {
        long now = SystemClock.elapsedRealtime();
        if (stopRequested || now - lastNotificationMs < HEARTBEAT_MS) return;
        lastNotificationMs = now;
        Live state = live;
        Trip current = state.trip();
        if (current == null || !current.id().equals(recordingId)) return;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        String status = state.hasRecentFix() ? " · 正在记录" : " · 等待有效定位";
        try {
            notifications.notify(NOTIFICATION, notification(current.mode() + status,
                    Formatting.elapsed(elapsed()) + "   ·   "
                            + Formatting.kilometers(current.distanceM()) + " km", current.id()));
        } catch (RuntimeException ex) {
            Log.w(LOG_TAG, "Recording notification could not be refreshed", ex);
        }
    }

    @SuppressLint("MissingPermission") // beginTrip checks precise location; this diagnostic is optional.
    private void observeSatellites() {
        try {
            gnssRegistered = locationManager.registerGnssStatusCallback(gnssStatus, monitor);
        } catch (RuntimeException ex) {
            Log.d(LOG_TAG, "Satellite status is unavailable");
        }
    }

    private final GnssStatus.Callback gnssStatus = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            if (done || stopRequested) return;
            int count = status.getSatelliteCount();
            int used = 0;
            for (int i = 0; i < count; i++) {
                if (status.usedInFix(i)) used++;
            }
            final int usedCount = used;
            worker.post(() -> {
                if (done || trip == null) return;
                satellites = count;
                satellitesUsed = usedCount;
                publish();
            });
        }

        @Override
        public void onStopped() {
            worker.post(() -> {
                satellites = -1;
                satellitesUsed = 0;
                if (!done && trip != null) publish();
            });
        }
    };

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (done || stopRequested || trip == null) return;
            try {
                trip = store.checkpoint(trip, elapsed(), Trip.RECORDING);
            } catch (RuntimeException ex) {
                finishTrip("记录中断，请检查手机可用存储空间", true);
                return;
            }
            if (elapsed() - lastDiagnosisAt >= 30_000) {
                store.saveDiagnosis(trip.id(), recordingDiagnosis());
                lastDiagnosisAt = elapsed();
            }
            publish();
            worker.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private boolean trackedReading(LocationCapture.Reading reading) {
        return !reading.previewOnly() && reading.hasAccuracy()
                && Geo.validCoordinates(reading.fix().latitude(), reading.fix().longitude());
    }

    private void enqueueReading(LocationCapture.Reading reading) {
        if (done || stopRequested && (stopOffsetMs < 0 || reading.fix().offsetMs() > stopOffsetMs)) return;
        lastCallbackAtMs = SystemClock.elapsedRealtime();
        LocationWatchdog watch = locationWatches.get(reading.source());
        if (watch != null && trackedReading(reading)) {
            long offset = reading.fix().offsetMs();
            if (reading.source() == LocationCapture.Source.GPS) observeGpsArrival(reading.fix());
            watch.observe(offset, elapsed());
        }
        RecordingWakeups assist = wakeups;
        boolean screenOff = assist != null && assist.screenOff();
        boolean background = screenOff || !app.activityVisible;
        worker.post(() -> receive(reading, background, screenOff));
    }

    private void observeGpsArrival(GpsFilter.Fix fix) {
        synchronized (gpsArrivalIntervals) {
            long offset = fix.offsetMs();
            if (offset < 0 || offset <= lastGpsArrivalOffset || offset > elapsed() + 1_000) return;
            lastGpsArrivalOffset = offset;
            gpsFixesSeen.incrementAndGet();
            if (fix.accuracyM() > accuracyLimit) coarseGpsFixes.incrementAndGet();
            gpsArrivalIntervals.mark(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
        }
    }

    private void receive(LocationCapture.Reading reading, boolean background, boolean screenOff) {
        if (done || trip == null || stopOffsetMs >= 0 && reading.fix().offsetMs() > stopOffsetMs) return;
        if (reading.source() == LocationCapture.Source.AMAP) amapError = null;
        LocationWatchdog watch = locationWatches.get(reading.source());
        long offset = reading.fix().offsetMs();
        if (watch != null && trackedReading(reading) && offset >= 0) {
            Long processed = processedOffsets.get(reading.source());
            if (processed != null && offset == processed) return;
            if (processed == null || offset > processed) processedOffsets.put(reading.source(), offset);
        }
        TrackPoint next = resumed && reading.fix().offsetMs() <= resumeAfterOffsetMs
                ? null : capture.accept(reading, elapsed());
        try {
            if (next != null) {
                trip = store.addPoint(trip, needsResumeGap ? next.afterGap() : next,
                        reading.source() == LocationCapture.Source.GPS);
                needsResumeGap = false;
                rememberRecordedOffset(next.offsetMs());
                evidence.wrote(evidenceMark());
                if (background) backgroundPoints++;
                if (screenOff) screenOffPoints++;
            } else if (reading.source() == LocationCapture.Source.GPS && !reading.previewOnly()
                    && insideSamplingGap(offset)
                    && DelayedGps.usable(reading.fix(), accuracyLimit)) {
                DelayedGpsStore.stage(store.getWritableDatabase(), trip.id(), reading.fix());
            }
            publish();
        } catch (RuntimeException ex) {
            finishTrip("轨迹写入中断，请检查手机可用存储空间", true);
        }
    }

    private void rememberRecordedOffset(long offsetMs) {
        if (offsetMs - lastStoredOffsetMs >= GpsFilter.GAP_MS) {
            samplingGaps.put(lastStoredOffsetMs, offsetMs);
        }
        longestSampleIntervalMs = Math.max(longestSampleIntervalMs, offsetMs - lastStoredOffsetMs);
        lastStoredOffsetMs = offsetMs;
    }

    private boolean insideSamplingGap(long offsetMs) {
        Map.Entry<Long, Long> gap = samplingGaps.floorEntry(offsetMs);
        return gap != null && gap.getValue() - offsetMs >= GpsFilter.MIN_SAMPLE_INTERVAL_MS;
    }

    private LocationCapture.Reading reading(LocationCapture.Source source, Location location) {
        long offset = Math.floorDiv(location.getElapsedRealtimeNanos() - startedElapsedNanos, 1_000_000L);
        boolean hasSpeed = source != LocationCapture.Source.NETWORK && location.hasSpeed();
        return new LocationCapture.Reading(source, new GpsFilter.Fix(offset, location.getLatitude(), location.getLongitude(),
                location.hasAccuracy() ? location.getAccuracy() : TrackPoint.UNKNOWN,
                hasSpeed ? location.getSpeed() : TrackPoint.UNKNOWN,
                hasSpeed && location.hasSpeedAccuracy() ? location.getSpeedAccuracyMetersPerSecond() : TrackPoint.UNKNOWN));
    }

    private final class ProviderListener implements LocationListener {
        private final LocationCapture.Source source;

        ProviderListener(LocationCapture.Source source) {
            this.source = source;
        }

        @Override
        public void onLocationChanged(Location location) {
            // A real fix already in the delivery queue is still useful after a resubscription.
            enqueueReading(reading(source, location));
        }

        @Override
        public void onLocationChanged(List<Location> locations) {
            for (Location location : locations) enqueueReading(reading(source, location));
        }

        @Override
        public void onProviderEnabled(String provider) {
            if (listeners.get(source) != this) return;
            enabledSources.add(source);
            worker.post(() -> {
                if (!done && trip != null) publish();
            });
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (listeners.get(source) != this) return;
            enabledSources.remove(source);
            worker.post(() -> {
                if (source == LocationCapture.Source.GPS) {
                    satellites = -1;
                    satellitesUsed = 0;
                }
                if (!done && trip != null) publish();
            });
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}
    }

    private void publish() {
        Live old = live;
        StringJoiner enabled = new StringJoiner(" / ");
        for (LocationCapture.Source source : LocationCapture.Source.values()) {
            if (enabledSources.contains(source)) enabled.add(source.label);
        }
        live = new Live(stopRequested ? Phase.STOPPING : Phase.ACTIVE, trip, capture.last(),
                startedElapsedNanos / 1_000_000, capture.status(), satellites, satellitesUsed, enabled.toString(),
                amapError, null, null, old.event(), new Background(backgroundPoints, screenOffPoints,
                        lastCallbackAtMs, resumed, locationRetries,
                        Math.max(longestSampleIntervalMs, elapsed() - lastStoredOffsetMs),
                        monitorIntervals.longestAt(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis()).totalMs(),
                        gpsDelivery != null, gpsBroadcastFixes.get(), fullTrackingRegistered));
    }

    static String healthSummary() {
        RecorderService recorder = activeRecorder;
        return recorder == null ? "记录服务已退出" : recorder.describeHealth();
    }

    private RecordingEvidence.Mark evidenceMark() {
        return new RecordingEvidence.Mark(elapsed(), SystemClock.uptimeMillis(), monitorChecks.get(),
                gpsFixesSeen.get(), coarseGpsFixes.get());
    }

    private String recordingDiagnosis() {
        LocationCapture.Status status = capture.status();
        String session = "RoadLog V1.13 · 诊断截至 " + Formatting.clock(trip.startedAt() + elapsed())
                + "\nGPS " + status.gps() + " · 融合 " + status.fused() + " · 网络 " + status.network()
                + " · 高德 " + status.amap() + "\n后台入轨 " + backgroundPoints + " · 熄屏 " + screenOffPoints
                + "\n定位重新请求 " + locationRetries + " 次 · GPS 备用回调 " + gpsBroadcastFixes.get() + " 点"
                + "\n" + describeHealth() + evidence.summary(trip.startedAt(), evidenceMark());
        return previousDiagnosis.isEmpty() ? session : previousDiagnosis + "\n服务重建后\n" + session;
    }

    private String describeHealth() {
        long now = SystemClock.elapsedRealtime();
        long uptime = SystemClock.uptimeMillis();
        return gapLine("独立监控", monitorIntervals.longestAt(now, uptime)) + "\n"
                + gapLine("写库线程", workerIntervals.longestAt(now, uptime)) + "\n"
                + gapLine("定位维护", controlIntervals.longestAt(now, uptime)) + "\n"
                + (lastGpsArrivalOffset < 0 ? "GPS 到达 尚无有效回调"
                    : gapLine("GPS 到达", gpsArrivalIntervals.longestAt(now, uptime))) + "\n"
                + "CPU 唤醒锁（本地）" + (wakeLockClaimed ? "已持有" : "未持有") + "\n"
                + (wakeups == null ? "唤醒辅助未初始化" : wakeups.summary());
    }

    private static String gapLine(String label, ExecutionIntervals.Gap gap) {
        return label + "最长间隔 " + Formatting.elapsed(gap.totalMs())
                + "（休眠 " + Formatting.elapsed(gap.sleepMs())
                + " · 清醒 " + Formatting.elapsed(gap.awakeMs()) + "）";
    }

    private long elapsed() {
        return Math.max(0, (SystemClock.elapsedRealtimeNanos() - startedElapsedNanos) / 1_000_000);
    }

    private void finishTrip(String notice, boolean interrupted) {
        if (done) return;
        done = true;
        stopRequested = true;
        String health = trip == null ? "" : recordingDiagnosis();
        worker.removeCallbacks(heartbeat);
        monitor.removeCallbacksAndMessages(null);
        monitorThread.quitSafely();
        control.removeCallbacksAndMessages(null);
        // This runs after any in-flight location request. A slow system call cannot
        // prevent the recording worker from committing the trip.
        control.post(this::closeProviders);
        controlThread.quitSafely();

        String savedNotice = null;
        if (trip != null) {
            try {
                long end = stopOffsetMs >= 0 ? stopOffsetMs : elapsed();
                trip = store.finishRecording(trip, end, interrupted ? Trip.INTERRUPTED : Trip.COMPLETE,
                        health);
                if (!interrupted && notice == null && trip.pointCount() == 0) {
                    savedNotice = "已保存本次用时。尚未采到有效轨迹点。";
                }
            } catch (RuntimeException ex) {
                notice = "保存行程失败。请腾出存储空间后重新打开 App";
            }
        }
        if (amapFixes != null) {
            try {
                amapFixes.close();
            } catch (RuntimeException | LinkageError ex) {
                Log.w(LOG_TAG, "Amap positioning could not close");
            }
        }
        String error = notice;
        String saved = savedNotice;
        main.post(() -> {
            releaseRecordingWakeLock();
            if (started) stopForeground(STOP_FOREGROUND_REMOVE);
            idle(error, saved);
            stopSelf();
        });
    }

    private void closeProviders() {
        if (wakeups != null) wakeups.close();
        if (gpsDelivery != null && recordingId != null) {
            GpsFixReceiver.cancel(this, recordingId);
            gpsDelivery = null;
        }
        for (ProviderListener listener : registeredListeners) {
            try {
                locationManager.removeUpdates(listener);
            } catch (RuntimeException ignored) {
                // System location can become unavailable during shutdown.
            }
        }
        if (gnssRegistered) {
            try {
                locationManager.unregisterGnssStatusCallback(gnssStatus);
            } catch (RuntimeException ignored) {
                // The system may already have removed the registration.
            }
        }
        if (fullTrackingRegistered) {
            try {
                locationManager.unregisterGnssMeasurementsCallback(fullTrackingCallback);
            } catch (RuntimeException ex) {
                Log.w(LOG_TAG, "GNSS measurement registration could not be removed", ex);
            }
            fullTrackingRegistered = false;
        }

        listeners.clear();
        registeredListeners.clear();
    }

    private static Live emptyState(Phase phase, String error, String savedNotice, long event) {
        return new Live(phase, null, null, 0, LocationCapture.Status.EMPTY, -1, 0, "",
                null, error, savedNotice, event, Background.EMPTY);
    }

    private static void idle(String error, String savedNotice) {
        live = emptyState(Phase.IDLE, error, savedNotice, live.event() + 1);
    }

    private Notification notification(String title, String detail, String id) {
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), pendingFlags);
        // Launch the confirmation UI directly (including when the activity is not open).
        // Its data URI is unique per trip, so an old notification is never retargeted.
        PendingIntent stop = PendingIntent.getActivity(this, 1,
                stopConfirmationIntent(this, id), pendingFlags);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_recording)
                .setContentTitle(title)
                .setContentText(detail)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "结束记录", stop).build());
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (activeRecorder == this) activeRecorder = null;
        releaseRecordingWakeLock();
        if (started) {
            worker.post(() -> finishTrip(null, true));
        } else {
            monitorThread.quitSafely();
            controlThread.quitSafely();
        }
        thread.quitSafely();
        super.onDestroy();
    }
}
