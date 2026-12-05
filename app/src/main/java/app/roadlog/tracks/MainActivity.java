package app.roadlog.tracks;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.pm.PackageManager;
import android.database.SQLException;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.function.BooleanSupplier;

public final class MainActivity extends Activity {
    private static final int LOCATION_PERMISSION = 20;
    private static final int NOTIFICATION_PERMISSION = 21;
    private static final int LIVE_LIGHT = 0xFFB9D9CE;
    private static final int LIVE_SIGNAL = 0xFFB7F4D2;
    private static final int LIVE_WAIT = 0xFFFFD18E;
    private static final String MODE_PREF = "selected_mode";

    private enum Tab { RECORD, HISTORY, BACKUP }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private RoadLogApp app;
    private Ui ui;
    private BackupScreen backup;
    private RecordingSettings recordingSettings;
    private SharedPreferences preferences;
    private FrameLayout content;
    private LinearLayout nav;
    private Tab tab = Tab.RECORD;
    private String tripId;
    private String selectedMode;
    private Trip lastTrip;
    private int renderId;
    private long seenRecorderEvent;
    private long pendingStartAt;
    private boolean activeLayout;
    private LinearLayout modeGrid;
    private TextView modeHint;
    private LinearLayout recordButton;
    private AlertDialog stopConfirmation;
    private String confirmingStopId;
    private String pendingStopId;
    private TextView liveTitle;
    private TextView liveTime;
    private TextView liveDistance;
    private TextView liveStatus;
    private TextView liveDiagnostics;
    private TextView liveSpeed;
    private TripMap liveMap;
    private TripMap displayedMap;
    private boolean resumed;
    private String liveMapTrip;
    private int liveMapCount;
    private boolean liveMapLoading;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        app = (RoadLogApp) getApplication();
        ui = new Ui(this);
        backup = new BackupScreen(this, app, ui);
        recordingSettings = new RecordingSettings(this, ui);
        preferences = getSharedPreferences("interface", MODE_PRIVATE);
        selectedMode = preferences.getString(MODE_PREF, RideStore.BUILT_IN.get(0));
        if (state != null) {
            tab = Tab.valueOf(state.getString("tab", Tab.RECORD.name()));
            tripId = state.getString("trip_id");
            pendingStartAt = state.getLong("pending_start");
        }
        seenRecorderEvent = RecorderService.live.event();
        installLayout();
        render();
        readLatest();
        if (state != null && state.getBoolean("recording_settings")) recordingSettings.show();
        handleStopAction(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleStopAction(intent);
    }

    private void handleStopAction(Intent intent) {
        if (intent == null || !RecorderService.CONFIRM_STOP.equals(intent.getAction())) return;
        // Consume this one-shot UI request. Activity recreation must not redisplay it.
        setIntent(new Intent(this, MainActivity.class));
        Uri target = intent.getData();
        if (target == null || !"roadlog-confirm-stop".equals(target.getScheme())) return;
        String id = target.getSchemeSpecificPart();
        if (RecorderService.currentRecorder(id) == null) return;
        switchTo(Tab.RECORD);
        pendingStopId = id;
        updateStopConfirmation(RecorderService.live);
    }

    private void installLayout() {
        Window window = getWindow();
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (Build.VERSION.SDK_INT >= 29) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
        }
        window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        LinearLayout root = ui.column();
        root.setBackgroundColor(Ui.BACKGROUND);
        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));
        nav = ui.row();
        nav.setBackgroundColor(Ui.SURFACE);
        ui.padding(nav, 12, 4, 12, 5);
        View divider = new View(this);
        divider.setBackgroundColor(Ui.BORDER);
        root.addView(divider, new LinearLayout.LayoutParams(Ui.MATCH, ui.dp(1)));
        root.addView(nav, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP));

        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, inset) -> {
                android.graphics.Insets bars = inset.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return inset;
            });
        }
        setContentView(root);
        root.requestApplyInsets();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        render();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("tab", tab.name());
        state.putString("trip_id", tripId);
        state.putLong("pending_start", pendingStartAt);
        state.putBoolean("recording_settings", recordingSettings.isShowing());
    }

    @Override
    protected void onStart() {
        super.onStart();
        app.activityVisible = true;
        handler.post(update);
    }

    @Override
    protected void onStop() {
        app.activityVisible = false;
        handler.removeCallbacks(update);
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (displayedMap != null) displayedMap.resume();
        recordingSettings.refresh();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (displayedMap != null) displayedMap.pause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        pendingStopId = null;
        if (stopConfirmation != null) stopConfirmation.dismiss();
        releaseMap();
        recordingSettings.close();
        backup.close();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (tripId != null) {
            tripId = null;
            render();
        } else if (tab != Tab.RECORD) {
            switchTo(Tab.RECORD);
        } else {
            super.onBackPressed();
        }
    }

    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            RecorderService.Live state = RecorderService.live;
            updateStopConfirmation(state);
            if (state.running()) pendingStartAt = 0;
            if (pendingStartAt != 0 && !startPending()) {
                pendingStartAt = 0;
                if (state.event() == seenRecorderEvent) message("未开始记录", "请检查定位设置后重试。");
            }
            if (state.event() != seenRecorderEvent) {
                seenRecorderEvent = state.event();
                pendingStartAt = 0;
                readLatest();
                if (tab == Tab.HISTORY && tripId == null) render();
                if (state.error() != null) message("记录状态", state.error());
                else if (state.savedNotice() != null) message("行程已保存", state.savedNotice());
            }
            if (tab == Tab.RECORD) {
                if ((state.running() || startPending()) != activeLayout) render();
                if (activeLayout) updateRecord(state);
            }
            handler.postDelayed(this, 500);
        }
    };

    private void switchTo(Tab next) {
        if (tab == next && tripId == null) return;
        tab = next;
        tripId = null;
        render();
    }

    private void render() {
        int request = ++renderId;
        releaseMap();
        content.removeAllViews();
        nav.removeAllViews();
        tabButton(Tab.RECORD, Ui.Icon.ROUTE, "记录");
        tabButton(Tab.HISTORY, Ui.Icon.CLOCK, "历史");
        tabButton(Tab.BACKUP, Ui.Icon.BACKUP, "备份");
        if (tab == Tab.RECORD) renderRecord();
        else if (tab == Tab.BACKUP) content.addView(backup.page(), fill());
        else if (tripId == null) renderHistory(request);
        else renderDetail(request, tripId);
    }

    private void tabButton(Tab target, Ui.Icon icon, String label) {
        boolean selected = tab == target;
        LinearLayout item = ui.column();
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(ui.dp(56));
        item.setSelected(selected);
        item.setFocusable(true);
        item.setBackground(ui.ripple(selected ? Ui.SOFT : Ui.WHITE, 15, 0));
        int color = selected ? Ui.ACCENT : Ui.SECONDARY;
        item.addView(ui.symbol(icon, color), new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        ui.gap(item, 4);
        item.addView(ui.text(label, 12, color, selected),
                new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP));
        item.setOnClickListener(v -> switchTo(target));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, Ui.WRAP, 1);
        params.leftMargin = ui.dp(3);
        params.rightMargin = ui.dp(3);
        nav.addView(item, params);
    }

    private void renderRecord() {
        RecorderService.Live state = RecorderService.live;
        activeLayout = state.running() || startPending();
        liveMap = null;
        liveMapTrip = null;
        liveMapCount = 0;
        liveMapLoading = false;

        LinearLayout page = ui.column();
        ui.padding(page, 18, 10, 18, 10);
        LinearLayout header = ui.row();
        header.addView(ui.badge(Ui.Icon.ROUTE, Ui.ACCENT, Ui.WHITE, 43, 23));
        ui.space(header, 11);
        LinearLayout heading = ui.column();
        heading.addView(ui.title("行程轨迹", 26));
        ui.gap(heading, 3);
        heading.addView(ui.text(activeLayout ? "行程数据保存在手机上" : "V1.12 · 无需设置目的地",
                12.5f, Ui.SECONDARY, false));
        header.addView(heading, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        header.addView(ui.button("设置", null, Ui.MINT, Ui.ACCENT, this::showSettings));
        page.addView(header);
        ui.gap(page, 14);

        LinearLayout stack = ui.column();
        stack.addView(recordPanel());
        ui.gap(stack, 14);
        if (activeLayout) {
            liveMap = createMap(true);
            int height = Math.max(216, Math.min(440, getResources().getConfiguration().screenHeightDp - 390));
            stack.addView(mapFrame(liveMap, true), new LinearLayout.LayoutParams(Ui.MATCH, ui.dp(height)));
        } else {
            LinearLayout modeHeading = ui.row();
            modeHeading.addView(ui.title("出行方式", 19),
                    new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
            modeHint = ui.text("长按自定义方式可删除", 12, Ui.SECONDARY, false);
            modeHeading.addView(modeHint);
            stack.addView(modeHeading);
            ui.gap(stack, 8);
            modeGrid = ui.column();
            stack.addView(modeGrid);
            fillModes();
            if (lastTrip != null) {
                ui.gap(stack, 14);
                stack.addView(lastTripCard(lastTrip));
            }
        }
        page.addView(ui.scroll(stack), new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));
        ui.gap(page, 9);
        recordButton = ui.button(activeLayout ? "结束并保存" : "开始记录",
                activeLayout ? Ui.Icon.STOP : Ui.Icon.PLAY, activeLayout ? Ui.DANGER : Ui.ACCENT, Ui.WHITE,
                activeLayout ? this::stopRecording : this::prepareStart);
        recordButton.setMinimumHeight(ui.dp(54));
        page.addView(recordButton, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        content.addView(page, fill());
        if (activeLayout) updateRecord(state);
    }

    private LinearLayout recordPanel() {
        LinearLayout panel = ui.column();
        panel.setBackground(ui.gradient(0xFF185044, 0xFF14312C, 21));
        ui.padding(panel, 17, 15, 17, 14);
        LinearLayout titleRow = ui.row();
        liveTitle = ui.text(activeLayout ? "正在准备记录" : "本次出行", 16, Ui.WHITE, true);
        titleRow.addView(liveTitle, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        liveSpeed = ui.text("", 12, LIVE_SIGNAL, true);
        titleRow.addView(liveSpeed);
        panel.addView(titleRow);
        ui.gap(panel, 13);
        LinearLayout quantities = ui.row();
        liveTime = ui.number("00:00:00", 34, Ui.WHITE);
        liveDistance = ui.number("0.00 km", 34, Ui.WHITE);
        quantities.addView(metric("总用时", liveTime, LIVE_LIGHT), new LinearLayout.LayoutParams(0, Ui.WRAP, 1.1f));
        quantities.addView(metric("总距离", liveDistance, LIVE_LIGHT), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        panel.addView(quantities);
        if (activeLayout) {
            ui.gap(panel, 9);
            liveStatus = ui.text("正在启动定位…", 12, LIVE_WAIT, false);
            panel.addView(liveStatus);
            ui.gap(panel, 5);
            liveDiagnostics = ui.text("", 11.5f, LIVE_LIGHT, false);
            liveDiagnostics.setOnClickListener(v -> showRecordingDiagnostics());
            panel.addView(liveDiagnostics);
        } else {
            liveStatus = null;
            liveDiagnostics = null;
        }
        return panel;
    }

    private LinearLayout metric(String label, TextView value, int labelColor) {
        LinearLayout box = ui.column();
        box.addView(ui.text(label, 12, labelColor, true));
        ui.gap(box, 4);
        box.addView(value);
        return box;
    }

    private void fillModes() {
        List<String> modes = app.store.modes();
        if (!modes.contains(selectedMode)) selectMode(RideStore.BUILT_IN.get(0));
        modeHint.setVisibility(modes.size() > RideStore.BUILT_IN.size() ? View.VISIBLE : View.GONE);
        modeGrid.removeAllViews();
        int items = modes.size() + 1;
        for (int i = 0; i < items; i += 3) {
            if (i > 0) ui.gap(modeGrid, 7);
            LinearLayout row = ui.row();
            for (int j = 0; j < 3; j++) {
                if (j > 0) ui.space(row, 7);
                int index = i + j;
                View item;
                if (index < modes.size()) item = modeTile(modes.get(index), false);
                else if (index == modes.size()) item = modeTile("自定义", true);
                else item = new View(this);
                row.addView(item, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
            }
            modeGrid.addView(row);
        }
    }

    private LinearLayout modeTile(String name, boolean add) {
        boolean selected = !add && selectedMode.equals(name);
        LinearLayout item = ui.column();
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(ui.dp(68));
        item.setBackground(ui.ripple(selected ? Ui.MINT : Ui.SURFACE, 16,
                selected ? 0xFF9DCDB5 : Ui.BORDER));
        ui.padding(item, 5, 7, 5, 7);
        item.setFocusable(true);
        item.setSelected(selected);
        item.addView(ui.symbol(add ? Ui.Icon.PLUS : Ui.modeIcon(name), selected ? Ui.ACCENT : Ui.SECONDARY),
                new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        ui.gap(item, 4);
        TextView label = ui.text(name, 13.5f, selected ? Ui.ACCENT : Ui.INK, selected);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setMaxLines(1);
        label.setGravity(Gravity.CENTER);
        item.addView(label, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        item.setOnClickListener(v -> {
            if (add) {
                customMode();
            } else {
                selectMode(name);
                fillModes();
            }
        });
        if (!add && !RideStore.BUILT_IN.contains(name)) {
            item.setOnLongClickListener(v -> {
                confirmModeRemoval(name);
                return true;
            });
        }
        return item;
    }

    private void selectMode(String mode) {
        selectedMode = mode;
        preferences.edit().putString(MODE_PREF, mode).apply();
    }

    private void confirmModeRemoval(String name) {
        new AlertDialog.Builder(this)
                .setTitle("删除出行方式")
                .setMessage("从列表中删除「" + name + "」？历史行程会保留原来的出行方式。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> {
                    try {
                        app.store.removeMode(name);
                    } catch (SQLException ex) {
                        Toast.makeText(this, "无法删除出行方式，请重试", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    fillModes();
                })
                .show();
    }

    private void customMode() {
        LinearLayout fields = ui.column();
        ui.padding(fields, 22, 5, 22, 10);
        EditText input = backup.field(fields, "出行方式名称", "", InputType.TYPE_CLASS_TEXT, "例如 跑步");
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("添加出行方式").setView(fields)
                .setPositiveButton("添加", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (!RideStore.isModeName(name)) {
                input.setError("请输入 1–12 个字");
                return;
            }
            try {
                app.store.addMode(name);
                selectMode(name);
                fillModes();
                dialog.dismiss();
            } catch (RuntimeException ex) {
                input.setError("无法保存出行方式，请检查手机存储空间");
            }
        }));
        dialog.show();
    }

    private LinearLayout lastTripCard(Trip trip) {
        LinearLayout card = ui.row();
        card.setBackground(ui.ripple(Ui.SURFACE, 16, Ui.BORDER));
        ui.padding(card, 12, 11, 12, 11);
        card.setFocusable(true);
        card.addView(ui.badge(Ui.Icon.CLOCK, Ui.SOFT, Ui.ACCENT, 38, 21));
        ui.space(card, 10);
        LinearLayout details = ui.column();
        TextView name = ui.text("上次出行 · " + trip.displayName(), 14, Ui.INK, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(name);
        ui.gap(details, 4);
        details.addView(ui.text(Formatting.elapsed(trip.elapsedMs()) + "   ·   "
                + Formatting.kilometers(trip.distanceM()) + " km", 12, Ui.SECONDARY, false));
        card.addView(details, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        card.addView(ui.symbol(Ui.Icon.NEXT, Ui.SECONDARY), new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
        card.setOnClickListener(v -> openTrip(trip.id()));
        return card;
    }

    private void readLatest() {
        app.reads.execute(() -> {
            Trip latest = app.store.latest();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (!java.util.Objects.equals(lastTrip, latest)) {
                    lastTrip = latest;
                    if (tab == Tab.RECORD && !activeLayout) render();
                }
            });
        });
    }

    private void updateRecord(RecorderService.Live state) {
        Trip trip = state.trip();
        boolean recentFix = state.hasRecentFix();
        String activity = recentFix ? " · 记录中" : " · 计时中";
        setText(liveTitle, trip == null ? "正在准备记录" : trip.mode() + activity);
        setText(liveTime, Formatting.elapsed(state.elapsed()));
        setText(liveDistance, Formatting.kilometers(trip == null ? 0 : trip.distanceM()) + " km");
        TrackPoint point = state.lastPoint();
        setText(liveSpeed, recentFix && point.hasSpeed() ? "约 " + Formatting.speed(point.speedMps()) : "");
        setText(liveStatus, locationStatus(state));
        liveStatus.setTextColor(recentFix ? LIVE_SIGNAL : LIVE_WAIT);

        LocationCapture.Status capture = state.capture();
        if (trip != null) {
            String counts = "GPS " + capture.gps() + " · 融合 " + capture.fused() + " · 网络 " + capture.network();
            if (state.enabledSources().contains("高德")) counts += " · 高德 " + capture.amap();
            String error = state.amapError() == null ? "" : "\n" + state.amapError();
            RecorderService.Background background = state.background();
            String backgroundCounts = (background.resumed() ? "已接续 · " : "")
                    + "后台入轨 " + background.points() + " · 熄屏 " + background.screenOffPoints();
            String recovery = "最长间隔 " + Formatting.elapsed(background.longestSampleIntervalMs())
                    + " · 重试 " + background.retries() + " · 诊断";
            setText(liveDiagnostics, counts + "  |  入轨 " + trip.pointCount() + " 点"
                    + "\n" + backgroundCounts + "\n" + recovery + error);
        } else {
            setText(liveDiagnostics, "");
        }
        liveMap.showPosition(recentFix ? null : capture.preview());
        boolean canStop = state.phase() == RecorderService.Phase.ACTIVE;
        recordButton.setEnabled(canStop);
        recordButton.setAlpha(canStop ? 1f : 0.65f);
        if (trip != null && trip.pointCount() > liveMapCount && !liveMapLoading) {
            updateLiveMap(trip);
        }
    }

    private void showRecordingDiagnostics() {
        RecorderService.Live state = RecorderService.live;
        if (state.trip() == null) return;
        RecorderService.Background background = state.background();
        LocationCapture.Status capture = state.capture();
        long samplingGap = Math.max(background.longestSampleIntervalMs(),
                state.elapsed() - (state.lastPoint() == null ? 0 : state.lastPoint().offsetMs()));
        String detail = "RoadLog V1.12\n"
                + "用时 " + Formatting.elapsed(state.elapsed()) + " · 入轨 " + state.trip().pointCount() + " 点\n"
                + "GPS " + capture.gps() + " · 融合 " + capture.fused()
                + " · 高德 " + capture.amap() + " · 网络 " + capture.network() + "\n"
                + "后台入轨 " + background.points() + " · 熄屏 " + background.screenOffPoints() + "\n"
                + "最长采样间隔 " + Formatting.elapsed(samplingGap) + "\n"
                + "服务重建接续 " + (background.resumed() ? "是" : "否") + "\n"
                + RecorderService.healthSummary() + "\n"
                + "定位重新请求 " + background.retries() + " 次\n"
                + "GPS 备用回调 " + (background.gpsBroadcastActive() ? "已注册" : "未注册")
                + " · " + background.gpsBroadcastFixes() + " 点\n"
                + "持续卫星追踪 " + (background.fullTrackingRequested() ? "已请求" : "未启用") + "\n"
                + recordingSettings.statusSummary();
        showDiagnosis(detail, true);
    }

    private void showDiagnosis(String detail, boolean live) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("定位诊断").setMessage(detail)
                .setPositiveButton("复制诊断", (dialog, which) ->
                        getSystemService(ClipboardManager.class).setPrimaryClip(
                                ClipData.newPlainText("RoadLog 定位诊断", detail)))
                .setNegativeButton("关闭", null);
        if (live) builder.setNeutralButton("后台设置", (dialog, which) -> recordingSettings.show());
        builder.show();
    }

    private void showSavedDiagnosis(Trip trip) {
        int request = renderId;
        app.reads.execute(() -> {
            try {
                List<TrackPoint> points = app.store.points(trip.id(), 0);
                String health = app.store.diagnosis(trip.id());
                String detail = Geo.describeSampling(trip, points) + "\n\n"
                        + (health.isEmpty() ? "这条行程没有保存运行诊断，只能查看采样时间。" : health);
                runOnUiThread(() -> { if (current(request)) showDiagnosis(detail, false); });
            } catch (SQLException ex) {
                runOnUiThread(() -> { if (current(request)) message("无法读取诊断", "请重新打开这条行程。"); });
            }
        });
    }

    private String locationStatus(RecorderService.Live state) {
        if (state.phase() == RecorderService.Phase.STOPPING) return "正在保存行程…";
        if (state.trip() == null) return "正在请求系统定位…";
        if (state.enabledSources().isEmpty()) return "手机定位源不可用 · 请检查系统定位开关";
        LocationCapture.Status capture = state.capture();
        if (state.hasRecentFix()) {
            return capture.trackSource().label + " 定位 · 误差半径约 "
                    + Math.round(state.lastPoint().accuracyM()) + " m";
        }
        LocationCapture.Reading report = capture.latest();
        if (report != null && report.recent(state.elapsed()) && report.fix().offsetMs() >= 0) {
            String accuracy = report.hasAccuracy() ? "精度约 " + Math.round(report.fix().accuracyM()) + " m" : "精度未知";
            return report.source().label + " · " + accuracy + " · 仅预览，等待有效定位";
        }
        long lastCallback = state.background().lastCallbackAtMs();
        long withoutCallback = SystemClock.elapsedRealtime()
                - (lastCallback >= 0 ? lastCallback : state.startedElapsedMs());
        if (withoutCallback >= GpsFilter.GAP_MS) return withoutCallback / 1_000 + " 秒未收到新定位回调";
        if (state.satellites() >= 0) {
            return "卫星可见 " + state.satellites() + " 颗 · 定位使用 " + state.satellitesUsed() + " 颗";
        }
        if (capture.gps() + capture.amap() + capture.fused() + capture.network() > 0) {
            return "已收到定位回调 · 等待新的可用坐标";
        }
        return "等待坐标 · 已请求 " + state.enabledSources();
    }

    private void updateLiveMap(Trip trip) {
        if (!trip.id().equals(liveMapTrip)) {
            liveMapTrip = trip.id();
            liveMapCount = 0;
        }
        TripMap map = liveMap;
        int first = liveMapCount;
        int request = renderId;
        liveMapLoading = true;
        app.reads.execute(() -> {
            try {
                List<TrackPoint> points = app.store.points(trip.id(), first);
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    liveMapLoading = false;
                    map.append(points);
                    liveMapCount = first + points.size();
                });
            } catch (RuntimeException ex) {
                runOnUiThread(() -> {
                    if (current(request)) liveMapLoading = false;
                });
            }
        });
    }

    private void prepareStart() {
        if (RecorderService.live.running() || startPending()) return;
        if (app.restoring) {
            message("恢复进行中", "恢复完成后即可开始新行程。");
            return;
        }
        if (!hasPreciseLocation()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_PERMISSION);
            return;
        }
        maybeAskNotifications();
    }

    boolean hasPreciseLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void maybeAskNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !preferences.getBoolean("asked_notifications", false)) {
            preferences.edit().putBoolean("asked_notifications", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
        } else {
            maybeShowRecordingSetup();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == LOCATION_PERMISSION) {
            if (hasPreciseLocation()) maybeAskNotifications();
            else new AlertDialog.Builder(this).setTitle("需要精确定位")
                    .setMessage("开启精确定位后，App 才能记录路线、距离和速度。")
                    .setPositiveButton("打开设置", (dialog, which) -> openSettings(new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("稍后", null).show();
        } else if (code == NOTIFICATION_PERMISSION) {
            maybeShowRecordingSetup();
        }
    }

    private void maybeShowRecordingSetup() {
        if (!recordingSettings.needsSetup() || preferences.getBoolean("shown_recording_setup_v19", false)) {
            startRecording();
            return;
        }
        preferences.edit().putBoolean("shown_recording_setup_v19", true).apply();
        new AlertDialog.Builder(this).setTitle("后台记录设置")
                .setMessage("要在切换应用或锁屏后继续记录，可检查始终定位和后台电池限制。")
                .setPositiveButton("去设置", (dialog, which) -> recordingSettings.show())
                .setNegativeButton("先开始记录", (dialog, which) -> startRecording())
                .show();
    }

    private void startRecording() {
        if (RecorderService.live.running() || startPending() || !hasPreciseLocation() || app.restoring) return;
        LocationManager manager = getSystemService(LocationManager.class);
        if (!RecorderService.hasLocationProvider(manager)) {
            message("定位不可用", "这台设备目前没有可用的定位服务。");
            return;
        }
        if (!RecorderService.locationEnabled(manager)) {
            new AlertDialog.Builder(this).setTitle("请打开定位服务").setMessage("打开手机定位后即可开始记录。")
                    .setPositiveButton("定位设置", (dialog, which) ->
                            openSettings(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .setNegativeButton("稍后", null).show();
            return;
        }
        try {
            startForegroundService(RecorderService.startIntent(this, selectedMode));
            pendingStartAt = SystemClock.elapsedRealtime();
            if (tab == Tab.RECORD) render();
        } catch (RuntimeException ex) {
            message("未开始记录", "请确认精确定位权限已开启后重试。");
        }
    }

    boolean startPending() {
        long age = SystemClock.elapsedRealtime() - pendingStartAt;
        return pendingStartAt != 0 && age >= 0 && age < 12_000;
    }

    private static boolean isActiveTrip(RecorderService.Live state, String id) {
        return id != null && state.phase() == RecorderService.Phase.ACTIVE
                && state.trip() != null && id.equals(state.trip().id())
                && RecorderService.currentRecorder(id) != null;
    }

    private void updateStopConfirmation(RecorderService.Live state) {
        if (stopConfirmation != null && !isActiveTrip(state, confirmingStopId)) {
            stopConfirmation.dismiss();
        }
        if (pendingStopId == null) return;
        if (RecorderService.currentRecorder(pendingStopId) == null) {
            pendingStopId = null;
        } else if (isActiveTrip(state, pendingStopId)) {
            String id = pendingStopId;
            pendingStopId = null;
            showStopConfirmation(id);
        }
    }

    private void stopRecording() {
        RecorderService.Live state = RecorderService.live;
        if (state.trip() != null) showStopConfirmation(state.trip().id());
    }

    private void showStopConfirmation(String id) {
        if (!isActiveTrip(RecorderService.live, id) || isFinishing() || isDestroyed()) return;
        if (stopConfirmation != null && stopConfirmation.isShowing()) return;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("结束并保存？")
                .setMessage("确定结束本次行程并保存记录吗？")
                .setNegativeButton("继续记录", null)
                .setPositiveButton("确认结束", (ignored, which) -> {
                    // A dialog left open during an interruption must not stop another trip.
                    if (!isActiveTrip(RecorderService.live, id)) return;
                    if (recordButton != null) recordButton.setEnabled(false);
                    startService(RecorderService.stopIntent(this, id));
                })
                .create();
        confirmingStopId = id;
        stopConfirmation = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (stopConfirmation == dialog) {
                stopConfirmation = null;
                confirmingStopId = null;
            }
        });
        dialog.show();
        dialog.setCanceledOnTouchOutside(true);
    }

    private void renderHistory(int request) {
        LinearLayout page = ui.column();
        ui.padding(page, 18, 12, 18, 5);
        LinearLayout heading = ui.row();
        heading.addView(ui.title("历史行程", 28), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        TextView count = ui.text("", 13, Ui.SECONDARY, true);
        heading.addView(count);
        page.addView(heading);
        ui.gap(page, 12);
        FrameLayout listSpace = new FrameLayout(this);
        listSpace.addView(centered("正在读取行程…"), fill());
        page.addView(listSpace, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));
        content.addView(page, fill());
        app.reads.execute(() -> {
            try {
                List<Trip> trips = app.store.history();
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    count.setText(trips.size() + " 次出行");
                    listSpace.removeAllViews();
                    if (trips.isEmpty()) {
                        listSpace.addView(emptyHistory(), fill());
                        return;
                    }
                    ListView list = new ListView(this);
                    list.setDivider(new ColorDrawable(Color.TRANSPARENT));
                    list.setDividerHeight(ui.dp(8));
                    list.setAdapter(new HistoryAdapter(trips));
                    list.setOnItemClickListener((parent, view, position, id) -> openTrip(trips.get(position).id()));
                    list.setOnItemLongClickListener((parent, view, position, id) -> {
                        showTripActions(trips.get(position));
                        return true;
                    });
                    listSpace.addView(list, fill());
                });
            } catch (RuntimeException ex) {
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    listSpace.removeAllViews();
                    listSpace.addView(centered("无法读取历史行程"), fill());
                });
            }
        });
    }

    private LinearLayout emptyHistory() {
        LinearLayout empty = ui.column();
        empty.setGravity(Gravity.CENTER);
        empty.addView(ui.badge(Ui.Icon.MAP, Ui.MINT, Ui.ACCENT, 60, 31));
        ui.gap(empty, 13);
        empty.addView(ui.title("还没有出行记录", 19));
        ui.gap(empty, 8);
        empty.addView(ui.text("保存行程后，就能在这里回看路线。", 13, Ui.SECONDARY, false));
        ui.gap(empty, 16);
        empty.addView(ui.button("去记录", Ui.Icon.PLAY, Ui.ACCENT, Ui.WHITE, () -> switchTo(Tab.RECORD)));
        return empty;
    }

    private final class HistoryAdapter extends BaseAdapter {
        private final List<Trip> trips;

        HistoryAdapter(List<Trip> trips) {
            this.trips = trips;
        }

        @Override public int getCount() { return trips.size(); }
        @Override public Trip getItem(int position) { return trips.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View reused, ViewGroup parent) {
            Trip trip = trips.get(position);
            LinearLayout row;
            HistoryRow fields;
            if (reused instanceof LinearLayout && reused.getTag() instanceof HistoryRow) {
                row = (LinearLayout) reused;
                fields = (HistoryRow) row.getTag();
            } else {
                row = ui.row();
                row.setBackground(ui.shape(Ui.SURFACE, 16, Ui.BORDER));
                ui.padding(row, 12, 12, 12, 12);
                FrameLayout icon = new FrameLayout(MainActivity.this);
                row.addView(icon, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));
                ui.space(row, 10);
                LinearLayout left = ui.column();
                TextView name = ui.text("", 16, Ui.INK, true);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.END);
                TextView date = ui.text("", 12, Ui.SECONDARY, false);
                left.addView(name);
                ui.gap(left, 5);
                left.addView(date);
                row.addView(left, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
                ui.space(row, 5);
                LinearLayout right = ui.column();
                right.setGravity(Gravity.END);
                TextView distance = ui.number("", 21, Ui.ACCENT);
                TextView time = ui.text("", 12, Ui.SECONDARY, false);
                right.addView(distance);
                ui.gap(right, 4);
                right.addView(time);
                row.addView(right);
                ui.space(row, 5);
                row.addView(ui.symbol(Ui.Icon.NEXT, Ui.SECONDARY),
                        new LinearLayout.LayoutParams(ui.dp(19), ui.dp(19)));
                fields = new HistoryRow(icon, name, date, distance, time);
                row.setTag(fields);
            }
            fields.icon().removeAllViews();
            fields.icon().addView(ui.badge(Ui.modeIcon(trip.mode()), Ui.MINT, Ui.ACCENT, 40, 23), fill());
            fields.name().setText(trip.displayName());
            fields.date().setText(Formatting.dateTime(trip.startedAt()));
            fields.distance().setText(Formatting.kilometers(trip.distanceM()) + " km");
            fields.time().setText(Formatting.elapsed(trip.elapsedMs()));
            return row;
        }
    }

    private record HistoryRow(FrameLayout icon, TextView name, TextView date, TextView distance, TextView time) {}

    private void openTrip(String id) {
        tab = Tab.HISTORY;
        tripId = id;
        render();
    }

    private void showTripActions(Trip trip) {
        new AlertDialog.Builder(this).setTitle(trip.displayName())
                .setItems(new String[]{"重命名", "定位诊断", "删除行程"}, (dialog, which) -> {
                    if (which == 0) renameTrip(trip);
                    else if (which == 1) showSavedDiagnosis(trip);
                    else confirmTripRemoval(trip);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renameTrip(Trip trip) {
        LinearLayout fields = ui.column();
        ui.padding(fields, 22, 4, 22, 10);
        EditText input = backup.field(fields, trip.mode() + " - 自定义名称", trip.customName(),
                InputType.TYPE_CLASS_TEXT, "去万达广场");
        fields.addView(ui.text("留空可恢复默认名称。", 12, Ui.SECONDARY, false));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("重命名行程")
                .setView(fields).setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (!Trip.isCustomName(name)) {
                input.setError("请输入 " + Trip.MAX_NAME_LENGTH + " 字以内的单行名称");
                return;
            }
            dialog.dismiss();
            saveHistoryChange(trip.id(), false, () -> app.store.renameTrip(trip.id(), name));
        }));
        dialog.show();
    }

    private void confirmTripRemoval(Trip trip) {
        new AlertDialog.Builder(this)
                .setTitle("删除行程")
                .setMessage("删除「" + trip.displayName() + "」？\n"
                        + Formatting.dateTime(trip.startedAt()) + " 的行程和轨迹点会一起删除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) ->
                        saveHistoryChange(trip.id(), true, () -> app.store.deleteTrip(trip.id())))
                .show();
    }

    private void saveHistoryChange(String id, boolean deleting, BooleanSupplier write) {
        // Use the backup executor to serialize history changes with imports and exports.
        app.transfers.execute(() -> {
            try {
                boolean changed = write.getAsBoolean();
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    if ((deleting || !changed) && id.equals(tripId)) tripId = null;
                    readLatest();
                    if (tab == Tab.HISTORY && (tripId == null || id.equals(tripId))) render();
                    if (!changed) message("行程暂时无法修改", "请从历史列表重新打开这条行程。");
                });
            } catch (RuntimeException ex) {
                runOnUiThread(() -> message("无法保存更改", "请重试，或检查手机的可用存储空间。"));
            }
        });
    }

    private void renderDetail(int request, String id) {
        content.addView(centered("正在加载轨迹…"), fill());
        app.reads.execute(() -> {
            try {
                Trip trip = app.store.trip(id);
                List<TrackPoint> points = app.store.points(id, 0);
                Geo.SpeedSummary speeds = trip == null ? null : Geo.summarizeSpeed(trip, points);
                Geo.SamplingSummary sampling = trip == null ? null : Geo.summarizeSampling(trip, points);
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    if (trip == null) {
                        tripId = null;
                        render();
                        message("行程不存在", "可返回历史列表查看其余记录。");
                    } else {
                        showDetail(trip, points, speeds, sampling);
                    }
                });
            } catch (RuntimeException ex) {
                runOnUiThread(() -> {
                    if (!current(request)) return;
                    tripId = null;
                    render();
                    message("无法读取轨迹", "请重新打开这次行程。");
                });
            }
        });
    }

    private void showDetail(Trip trip, List<TrackPoint> points, Geo.SpeedSummary speeds, Geo.SamplingSummary sampling) {
        content.removeAllViews();
        LinearLayout page = ui.column();
        ui.padding(page, 15, 8, 15, 8);
        LinearLayout header = ui.row();
        header.addView(ui.iconButton(Ui.Icon.BACK, "返回历史", Ui.SURFACE, Ui.ACCENT, () -> {
            tripId = null;
            render();
        }), new LinearLayout.LayoutParams(ui.dp(45), ui.dp(45)));
        ui.space(header, 10);
        LinearLayout text = ui.column();
        TextView title = ui.title(trip.customName().isEmpty() ? trip.mode() + "记录" : trip.displayName(), 23);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(title);
        ui.gap(text, 3);
        String day = Formatting.date(trip.startedAt(), "yyyy/MM/dd");
        text.addView(ui.text(trip.state() == Trip.INTERRUPTED ? day + " · 上次记录中断" : day,
                12.5f, Ui.SECONDARY, false));
        header.addView(text, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        ui.space(header, 6);
        header.addView(ui.button("管理", null, Ui.SOFT, Ui.ACCENT, () -> showTripActions(trip)));
        page.addView(header);
        ui.gap(page, 8);
        page.addView(tripSummary(trip, speeds, sampling));
        ui.gap(page, 8);

        TripMap map = createMap(false);
        map.append(points);
        boolean compact = getResources().getConfiguration().screenHeightDp < 570;
        page.addView(mapFrame(map, false), new LinearLayout.LayoutParams(Ui.MATCH, compact ? ui.dp(260) : 0,
                compact ? 0 : 1));
        ui.gap(page, 8);
        boolean gaps = points.stream().anyMatch(TrackPoint::gapBefore);
        page.addView(inspectionPanel(map, trip, points.isEmpty(), gaps));
        content.addView(compact ? ui.scroll(page) : page, fill());
        map.fit();
    }

    private LinearLayout tripSummary(Trip trip, Geo.SpeedSummary speeds, Geo.SamplingSummary sampling) {
        LinearLayout card = ui.card(11);
        ui.padding(card, 14, 10, 14, 10);
        LinearLayout row = ui.row();
        row.addView(metric("总用时", ui.number(Formatting.elapsed(trip.elapsedMs()), 25, Ui.INK), Ui.SECONDARY),
                new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        row.addView(metric("总距离", ui.number(Formatting.kilometers(trip.distanceM()) + " km", 25, Ui.ACCENT),
                Ui.SECONDARY), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        card.addView(row);
        ui.gap(card, 8);
        View divider = new View(this);
        divider.setBackgroundColor(Ui.BORDER);
        card.addView(divider, new LinearLayout.LayoutParams(Ui.MATCH, ui.dp(1)));
        ui.gap(card, 8);

        LinearLayout speedRow = ui.row();
        addSpeedMetric(speedRow, "最高速度", speeds.highestMps());
        addSpeedMetric(speedRow, "平均速度", speeds.averageMps());
        card.addView(speedRow);
        ui.gap(card, 6);
        String end = Formatting.date(trip.startedAt(), "yyyyMMdd").equals(Formatting.date(trip.endedAt(), "yyyyMMdd"))
                ? Formatting.clock(trip.endedAt()) : Formatting.date(trip.endedAt(), "MM/dd HH:mm:ss");
        card.addView(ui.text("出发 " + Formatting.clock(trip.startedAt()) + "  →  结束 " + end,
                11.5f, Ui.SECONDARY, false));
        if (sampling.gaps() > 0) {
            ui.gap(card, 5);
            TextView gapInfo = ui.text("采样间隔 ≥15秒 " + sampling.gaps() + " 段 · 合计 "
                    + Formatting.elapsed(sampling.totalGapMs()) + " · 最长 "
                    + Formatting.elapsed(sampling.longestMs()) + " · 查看诊断", 11.5f, Ui.DANGER, false);
            gapInfo.setOnClickListener(v -> showSavedDiagnosis(trip));
            card.addView(gapInfo);
        }
        return card;
    }

    private void addSpeedMetric(LinearLayout row, String label, double mps) {
        String value = mps >= 0 && Double.isFinite(mps) ? Formatting.speed(mps) : "—";
        row.addView(metric(label, ui.number(value, 19, Ui.INK), Ui.SECONDARY),
                new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
    }

    private LinearLayout inspectionPanel(TripMap map, Trip trip, boolean empty, boolean gaps) {
        LinearLayout panel = ui.card(10);
        ui.padding(panel, 12, 9, 12, 9);
        panel.setMinimumHeight(ui.dp(83));
        TextView value = ui.text(empty ? "无可查询的速度" : "点路线查看速度", 17, Ui.INK, true);
        panel.addView(value);
        ui.gap(panel, 4);
        TextView time = ui.text(empty ? "本次行程没有采到可用定位点。"
                : "可点起终点之间的任意位置。", 12.5f, Ui.SECONDARY, false);
        panel.addView(time);
        ui.gap(panel, 3);
        TextView hint = ui.text(gaps ? "灰色虚线表示定位中断或来源切换" : "", 11, Ui.SECONDARY, false);
        panel.addView(hint);
        map.setInspectionListener((item, multiple) -> {
            if (item.gap()) {
                value.setText("定位中断");
                time.setText("这段没有可用的速度数据。");
                hint.setText("虚线连接未连续采样的两个位置");
            } else {
                Geo.Speed speed = item.speed();
                value.setText(speed.available() ? "约 " + Formatting.speed(speed.metersPerSecond()) : "速度数据不足");
                time.setText("经过 " + Formatting.clock(trip.startedAt() + item.offsetMs())
                        + "   ·   出发后 " + Formatting.elapsed(item.offsetMs()));
                String label = speed.available()
                        ? (speed.calculated() ? "根据附近轨迹估算" : "根据定位速度估算") : "";
                hint.setText(multiple ? (label.isEmpty() ? "" : label + " · ") + "再点一次可切换经过时间" : label);
            }
        });
        return panel;
    }

    private FrameLayout mapFrame(TripMap map, boolean live) {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(ui.shape(Ui.SOFT, 18, Ui.BORDER));
        frame.setClipToOutline(true);
        frame.addView(map.view(), fill());
        if (resumed) map.resume();

        LinearLayout controls = ui.column();
        controls.addView(ui.iconButton(Ui.Icon.PLUS, "放大地图", Ui.WHITE, Ui.INK, () -> map.zoomBy(1)),
                new LinearLayout.LayoutParams(ui.dp(43), ui.dp(43)));
        ui.gap(controls, 5);
        controls.addView(ui.iconButton(Ui.Icon.MINUS, "缩小地图", Ui.WHITE, Ui.INK, () -> map.zoomBy(-1)),
                new LinearLayout.LayoutParams(ui.dp(43), ui.dp(43)));
        ui.gap(controls, 5);
        controls.addView(ui.iconButton(Ui.Icon.TARGET, live ? "回到当前位置" : "查看完整路线",
                        Ui.WHITE, Ui.ACCENT, map::fitOrFollow),
                new LinearLayout.LayoutParams(ui.dp(43), ui.dp(43)));
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP | Gravity.END);
        top.topMargin = ui.dp(8);
        top.rightMargin = ui.dp(8);
        frame.addView(controls, top);

        String label = map instanceof AmapTripMap ? "地图设置" : MapSource.load(this).credit() + " · 设置";
        TextView attribution = ui.text(label, 10.5f, Ui.INK, true);
        attribution.setMaxWidth(ui.dp(215));
        attribution.setMaxLines(2);
        attribution.setEllipsize(TextUtils.TruncateAt.END);
        ui.padding(attribution, 7, 5, 7, 5);
        attribution.setBackground(ui.ripple(0xF4FFFFFF, 7, 0));
        attribution.setOnClickListener(v -> configureMap());
        attribution.setFocusable(true);
        FrameLayout.LayoutParams foot = new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM | Gravity.END);
        foot.bottomMargin = ui.dp(5);
        foot.rightMargin = ui.dp(5);
        frame.addView(attribution, foot);
        return frame;
    }

    private TripMap createMap(boolean live) {
        AmapSettings settings = AmapSettings.load(this);
        if (settings.mapEnabled()) {
            try {
                displayedMap = new AmapTripMap(this, settings, live, this::retryMap);
                return displayedMap;
            } catch (RuntimeException | LinkageError ex) {
                Toast.makeText(this, "高德底图启动失败，正在使用备用底图", Toast.LENGTH_LONG).show();
            }
        }
        displayedMap = new TrackMapView(this, app.tiles, live);
        return displayedMap;
    }

    private void releaseMap() {
        if (displayedMap == null) return;
        displayedMap.close();
        displayedMap = null;
    }

    private void retryMap() {
        app.tiles.retryFailures(MapSource.load(this));
        render();
    }

    private void showSettings() {
        new AlertDialog.Builder(this).setTitle("设置")
                .setItems(new String[]{"后台记录设置", "地图设置"}, (dialog, index) -> {
                    if (index == 0) recordingSettings.show();
                    else configureMap();
                })
                .setNegativeButton("关闭", null).show();
    }

    private void configureMap() {
        new AlertDialog.Builder(this).setTitle("地图与定位")
                .setItems(new String[]{"高德地图与定位", "备用底图设置", "重试当前底图"}, (dialog, index) -> {
                    switch (index) {
                        case 0 -> new AmapSetup(this, ui, backup).show(this::retryMap,
                                uri -> openSettings(new Intent(Intent.ACTION_VIEW, Uri.parse(uri))));
                        case 1 -> configureBackupMap();
                        case 2 -> retryMap();
                    }
                })
                .setNegativeButton("关闭", null).show();
    }

    private void configureBackupMap() {
        MapSource current = MapSource.load(this);
        LinearLayout fields = ui.column();
        ui.padding(fields, 22, 5, 22, 10);
        fields.addView(ui.text("未开启高德底图时，使用这里配置的 OpenStreetMap 或 WGS84 XYZ 底图。",
                13, Ui.SECONDARY, false));
        EditText url = backup.field(fields, "HTTPS 瓦片地址", current.template(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, "");
        EditText credit = backup.field(fields, "底图署名", current.credit(), InputType.TYPE_CLASS_TEXT, "");
        ui.gap(fields, 7);
        LinearLayout copyright = ui.button("OpenStreetMap 版权与署名", Ui.Icon.MAP, Ui.SOFT, Ui.ACCENT,
                () -> openSettings(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))));
        fields.addView(copyright);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("备用底图设置").setView(ui.scroll(fields))
                .setPositiveButton("保存", null).setNegativeButton("取消", null)
                .setNeutralButton("恢复默认", (d, which) -> {
                    MapSource.OPEN_STREET_MAP.save(this);
                    render();
                }).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                MapSource source = MapSource.validate(url.getText().toString(), credit.getText().toString());
                source.save(this);
                dialog.dismiss();
                render();
            } catch (IllegalArgumentException ex) {
                url.setError("请核对 HTTPS 地址、{z}/{x}/{y} 和底图署名");
            }
        }));
        dialog.show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && data != null && data.getData() != null
                && (request == BackupScreen.EXPORT_FILE || request == BackupScreen.IMPORT_FILE)) {
            backup.chosen(request, data.getData());
        }
    }

    void restoreCompleted() {
        readLatest();
        if (tab == Tab.RECORD || (tab == Tab.HISTORY && tripId == null)) render();
    }

    void refreshBackup() {
        if (tab == Tab.BACKUP) render();
    }

    void message(String title, String detail) {
        if (!isDestroyed() && !isFinishing()) {
            new AlertDialog.Builder(this).setTitle(title).setMessage(detail).setPositiveButton("确定", null).show();
        }
    }

    void openSettings(Intent... destinations) {
        for (Intent destination : destinations) {
            try {
                startActivity(destination);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // A manufacturer may move or restrict a settings page.
            }
        }
        Toast.makeText(this, "找不到可打开的设置页面", Toast.LENGTH_SHORT).show();
    }

    private TextView centered(String label) {
        TextView view = ui.text(label, 14, Ui.SECONDARY, false);
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private boolean current(int request) {
        return !isDestroyed() && renderId == request;
    }

    private static void setText(TextView view, String value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private static FrameLayout.LayoutParams fill() {
        return new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH);
    }
}
