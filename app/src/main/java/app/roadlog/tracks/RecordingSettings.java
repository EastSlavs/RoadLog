package app.roadlog.tracks;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.LinearLayout;

final class RecordingSettings {
    private final MainActivity activity;
    private final Ui ui;
    private final PowerManager power;
    private final ActivityManager processes;
    private final NotificationManager notifications;
    private AlertDialog dialog;
    private LinearLayout content;

    RecordingSettings(MainActivity activity, Ui ui) {
        this.activity = activity;
        this.ui = ui;
        power = activity.getSystemService(PowerManager.class);
        processes = activity.getSystemService(ActivityManager.class);
        notifications = activity.getSystemService(NotificationManager.class);
    }

    boolean needsSetup() {
        return !hasAlwaysLocation() || !ignoresBatteryOptimization()
                || isBackgroundRestricted() || power.isPowerSaveMode() || lowPowerStandbyRestricted();
    }

    String statusSummary() {
        return "后台定位 " + (hasAlwaysLocation() ? "已允许" : "未允许")
                + "\n电池优化 " + (ignoresBatteryOptimization() ? "已解除" : "未解除")
                + "\n系统后台限制 " + (isBackgroundRestricted() ? "已限制" : "未报告限制")
                + "\n省电模式 " + (power.isPowerSaveMode() ? "开启" : "关闭")
                + "\n低功耗待机 " + lowPowerStandbyStatus()
                + "\n当前系统休眠模式 " + (power.isDeviceIdleMode() ? "Doze" : "未进入 Doze")
                + (isVivo() ? "\nvivo 后台高耗电与自启动 需在手机设置核实" : "");
    }

    boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    void show() {
        if (isShowing()) return;
        content = ui.column();
        ui.padding(content, 22, 8, 22, 8);
        render();
        dialog = new AlertDialog.Builder(activity)
                .setTitle("后台记录设置")
                .setView(ui.scroll(content))
                .setPositiveButton("完成", null)
                .create();
        dialog.show();
    }

    void refresh() {
        if (isShowing()) render();
    }

    void close() {
        if (dialog != null) dialog.dismiss();
    }

    private void render() {
        content.removeAllViews();
        content.addView(ui.text("开始记录后，切到其他 App 或锁屏时也需要持续定位。", 13, Ui.SECONDARY, false));
        ui.gap(content, 5);
        content.addView(ui.text("记录时会请求持续卫星追踪，通过独立线程监控定位，熄屏时使用设备支持的运动唤醒及系统唤醒检查，耗电会增加。",
                13, Ui.SECONDARY, false));

        String locationStatus = "请开启精确定位";
        if (activity.hasPreciseLocation()) {
            locationStatus = hasAlwaysLocation() ? "已授权后台精确定位" : "已授权精确定位，待开启后台定位";
        }
        String locationPath = Build.VERSION.SDK_INT >= 29
                ? "在权限 → 位置信息中开启精确定位，并选择「" + alwaysLocationLabel() + "」。"
                : "在权限中允许位置信息。";
        section("定位权限", locationStatus + "\n" + locationPath, "打开定位权限",
                () -> activity.openSettings(appDetails()));

        boolean unrestrictedBattery = ignoresBatteryOptimization();
        section("电池优化", unrestrictedBattery ? "已解除 Android 电池优化" : "可解除此 App 的电池优化",
                unrestrictedBattery ? "查看电池优化" : "解除电池优化", this::openBatteryOptimization);

        String backgroundStatus = isBackgroundRestricted() ? "Android 报告后台运行受限。\n" : "";
        section("后台运行", backgroundStatus + "在应用信息的电池设置里选择「不受限制」或允许后台运行。",
                "打开应用信息", () -> activity.openSettings(appDetails()));

        if (isVivo()) {
            section("vivo / iQOO 后台耗电管理",
                    "设置 → 电池 → 后台耗电管理 → 行程轨迹，允许后台高耗电。\n应用与权限 → 权限管理 → 自启动，开启本 App。\n多任务界面锁定本 App，避免被一键清理。", "打开手机设置",
                    () -> activity.openSettings(new Intent(Settings.ACTION_SETTINGS)));
        }
        if (lowPowerStandbyRestricted()) {
            section("低功耗待机", "当前系统低功耗待机开启且本 App 未确认豁免，锁屏时唤醒锁可能被系统忽略。若手机提供睡眠或待机优化开关，可核实该选项。",
                    "打开手机设置", () -> activity.openSettings(new Intent(Settings.ACTION_SETTINGS)));
        }
        if (power.isPowerSaveMode()) {
            section("省电模式", "手机当前开启了省电模式。", "打开省电设置",
                    () -> activity.openSettings(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
                            new Intent(Settings.ACTION_SETTINGS)));
        }

        NotificationChannel channel = notifications.getNotificationChannel(RecorderService.CHANNEL);
        boolean visible = notifications.areNotificationsEnabled()
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
        section("记录通知", visible ? "已允许，可从通知栏返回行程或结束记录。"
                : "通知已关闭，可在系统设置里开启行程记录通知。", "打开通知设置",
                () -> activity.openSettings(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()), appDetails()));
    }

    private void section(String title, String detail, String action, Runnable open) {
        ui.gap(content, 12);
        ui.divider(content);
        ui.gap(content, 12);
        content.addView(ui.title(title, 15));
        ui.gap(content, 4);
        content.addView(ui.text(detail, 13, Ui.SECONDARY, false));
        ui.gap(content, 6);
        content.addView(ui.button(action, null, Ui.SOFT, Ui.ACCENT, open));
    }

    private boolean hasAlwaysLocation() {
        return activity.hasPreciseLocation() && (Build.VERSION.SDK_INT < 29
                || activity.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    == PackageManager.PERMISSION_GRANTED);
    }

    private String alwaysLocationLabel() {
        return Build.VERSION.SDK_INT >= 30
                ? activity.getPackageManager().getBackgroundPermissionOptionLabel().toString() : "始终允许";
    }

    private boolean ignoresBatteryOptimization() {
        return power.isIgnoringBatteryOptimizations(activity.getPackageName());
    }

    private boolean isBackgroundRestricted() {
        return Build.VERSION.SDK_INT >= 28 && processes.isBackgroundRestricted();
    }

    private boolean lowPowerStandbyRestricted() {
        return Build.VERSION.SDK_INT >= 33 && power.isLowPowerStandbyEnabled()
                && (Build.VERSION.SDK_INT < 34 || !power.isExemptFromLowPowerStandby());
    }

    private String lowPowerStandbyStatus() {
        if (Build.VERSION.SDK_INT < 33) return "系统不支持";
        if (!power.isLowPowerStandbyEnabled()) return "关闭";
        if (Build.VERSION.SDK_INT < 34) return "开启（豁免状态未知）";
        return power.isExemptFromLowPowerStandby() ? "开启 · 本应用豁免" : "开启 · 本应用未豁免";
    }

    private void openBatteryOptimization() {
        Intent batteryList = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        if (ignoresBatteryOptimization()) {
            activity.openSettings(batteryList, appDetails());
        } else {
            activity.openSettings(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                    batteryList, appDetails());
        }
    }

    private Intent appDetails() {
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri());
    }

    private Uri packageUri() {
        return Uri.fromParts("package", activity.getPackageName(), null);
    }

    private static boolean isVivo() {
        return "vivo".equalsIgnoreCase(Build.MANUFACTURER) || "vivo".equalsIgnoreCase(Build.BRAND)
                || "iqoo".equalsIgnoreCase(Build.BRAND);
    }
}
