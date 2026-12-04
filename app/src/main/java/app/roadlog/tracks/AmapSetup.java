package app.roadlog.tracks;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.security.MessageDigest;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.function.Consumer;

final class AmapSetup {
    private final MainActivity activity;
    private final Ui ui;
    private final BackupScreen form;

    AmapSetup(MainActivity activity, Ui ui, BackupScreen form) {
        this.activity = activity;
        this.ui = ui;
        this.form = form;
    }

    void show(Runnable saved, Consumer<String> openLink) {
        if (!AmapSettings.available()) {
            activity.message("高德 SDK 不可用", "此地图组件支持 ARM 安卓手机。可使用备用地图和系统定位。");
            return;
        }
        AmapSettings prior = AmapSettings.load(activity);
        LinearLayout fields = ui.column();
        ui.padding(fields, 22, 8, 22, 12);
        fields.addView(ui.text("高德底图和高德辅助定位共用 Android 平台 SDK Key。申请时填写下方包名和发布版 SHA1。",
                13, Ui.SECONDARY, false));
        EditText key = form.field(fields, "高德 Android Key", prior.key(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "粘贴 Android 平台 SDK Key");
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);

        CheckBox baseMap = checkbox("使用高德底图（国内网络）", prior.key().isEmpty() || prior.useMap());
        CheckBox location = checkbox("使用高德高精度辅助定位", prior.useLocation());
        fields.addView(baseMap);
        fields.addView(location);
        ui.gap(fields, 6);
        fields.addView(ui.text("地图与定位服务由北京高德图强科技有限公司提供。启用后，高德 SDK 可能使用设备和网络信息、地图视野及所在地。"
                + "辅助定位会使用经纬度、Wi‑Fi、基站和传感器等信息。出行历史和备份由你保管。",
                12.5f, Ui.SECONDARY, false));
        ui.gap(fields, 9);
        fields.addView(ui.button("高德隐私权政策", null, Ui.SOFT, Ui.ACCENT,
                () -> openLink.accept("https://lbs.amap.com/home/privacy/")));
        ui.gap(fields, 6);
        fields.addView(ui.button("复制包名和发布版 SHA1", null, Ui.SOFT, Ui.ACCENT, this::copyBinding));
        ui.gap(fields, 6);
        fields.addView(ui.button("打开高德 Key 申请说明", null, Ui.SOFT, Ui.ACCENT,
                () -> openLink.accept("https://lbs.amap.com/api/android-location-sdk/guide/create-project/get-key")));
        ui.gap(fields, 9);
        fields.addView(ui.text("启用服务并确认后即同意上面的高德隐私说明。辅助定位设置从下一次记录起生效。",
                12, Ui.SECONDARY, false));

        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("高德地图与定位")
                .setView(ui.scroll(fields)).setPositiveButton("确认保存", null)
                .setNegativeButton("取消", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = key.getText().toString().trim();
            boolean enabled = baseMap.isChecked() || location.isChecked();
            if ((enabled || !value.isEmpty()) && !value.matches("[a-zA-Z0-9]{32}")) {
                key.setError("请粘贴 32 位 Android 平台 SDK Key");
                return;
            }
            new AmapSettings(value, baseMap.isChecked(), location.isChecked()).save(activity);
            dialog.dismiss();
            saved.run();
        }));
        dialog.show();
    }

    private CheckBox checkbox(String title, boolean checked) {
        CheckBox view = new CheckBox(activity);
        view.setTextColor(Ui.INK);
        view.setTextSize(14);
        view.setText(title);
        view.setChecked(checked);
        view.setMinHeight(ui.dp(43));
        return view;
    }

    private void copyBinding() {
        try {
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("高德 Android Key 绑定信息",
                    "包名 " + activity.getPackageName() + "\n发布版 SHA1 " + sha1()));
            Toast.makeText(activity, "已复制包名和发布版 SHA1", Toast.LENGTH_SHORT).show();
        } catch (Exception ex) {
            activity.message("无法获取签名信息", "请重新安装签名版 APK 后重试。");
        }
    }

    @SuppressWarnings("deprecation")
    private String sha1() throws Exception {
        PackageManager pm = activity.getPackageManager();
        Signature[] certificates;
        if (Build.VERSION.SDK_INT >= 28) {
            PackageInfo info = pm.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            certificates = info.signingInfo.getApkContentsSigners();
        } else {
            certificates = pm.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
        }
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(certificates[0].toByteArray());
        StringJoiner hex = new StringJoiner(":");
        for (byte b : digest) hex.add(String.format(Locale.ROOT, "%02X", b & 0xff));
        return hex.toString();
    }
}
