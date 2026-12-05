package app.roadlog.tracks;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

final class BackupScreen {
    static final int EXPORT_FILE = 51;
    static final int IMPORT_FILE = 52;

    private final MainActivity activity;
    private final RoadLogApp app;
    private final Ui ui;
    private final BackupPreferences preferences;
    private final BackupCodec codec;
    private AlertDialog progress;

    BackupScreen(MainActivity activity, RoadLogApp app, Ui ui) {
        this.activity = activity;
        this.app = app;
        this.ui = ui;
        preferences = new BackupPreferences(activity);
        codec = new BackupCodec(app.store);
    }

    View page() {
        LinearLayout page = ui.column();
        ui.padding(page, 16, 12, 16, 22);
        page.addView(ui.title("备份与恢复", 24));
        ui.gap(page, 12);

        LinearLayout phone = ui.card(14);
        phone.addView(section(Ui.Icon.PHONE, "手机文件", "导出文件可在重装或换手机后恢复"));
        ui.gap(phone, 12);
        LinearLayout actions = ui.row();
        actions.addView(ui.button("导出备份", Ui.Icon.OUT, Ui.ACCENT, Ui.ON_ACCENT, this::chooseExportFile),
                new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        ui.space(actions, 8);
        actions.addView(ui.button("导入备份", Ui.Icon.IN, Ui.SOFT, Ui.ACCENT, this::chooseImportFile),
                new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        phone.addView(actions);
        page.addView(phone);

        ui.gap(page, 22);
        page.addView(ui.title("局域网服务器", 17));
        ui.gap(page, 5);
        page.addView(ui.text("备份和恢复时，手机需能访问你的服务器。", 13, Ui.SECONDARY, false));
        ui.gap(page, 11);
        page.addView(server(RemoteBackup.Protocol.SMB));
        ui.gap(page, 9);
        page.addView(server(RemoteBackup.Protocol.FTP));
        ui.gap(page, 12);
        page.addView(ui.text("备份包含已保存的行程、轨迹点和自定义出行方式。", 12, Ui.SECONDARY, false));
        return ui.scroll(page);
    }

    private LinearLayout section(Ui.Icon icon, String title, String subtitle) {
        LinearLayout row = ui.row();
        row.addView(ui.badge(icon, Ui.GOLD_TINT, Ui.ACCENT, 42, 22));
        ui.space(row, 10);
        LinearLayout texts = ui.column();
        texts.addView(ui.title(title, 17));
        ui.gap(texts, 4);
        texts.addView(ui.text(subtitle, 12.5f, Ui.SECONDARY, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        return row;
    }

    private LinearLayout server(RemoteBackup.Protocol protocol) {
        RemoteBackup.Profile profile = preferences.load(protocol);
        LinearLayout server = ui.card(13);
        String title = protocol == RemoteBackup.Protocol.SMB ? "SMB 共享文件夹" : "FTP 服务器";
        String subtitle = profile == null ? "尚未配置" : profile.address();
        LinearLayout row = section(Ui.Icon.SERVER, title, subtitle);
        ui.space(row, 6);
        LinearLayout configure = ui.button("设置", null, Ui.SOFT, Ui.ACCENT, () -> edit(protocol, title));
        row.addView(configure, new LinearLayout.LayoutParams(ui.dp(58), Ui.WRAP));
        server.addView(row);
        if (profile != null) {
            ui.gap(server, 10);
            LinearLayout actions = ui.row();
            actions.addView(ui.button("备份到服务器", Ui.Icon.OUT, Ui.ACCENT, Ui.ON_ACCENT, () -> upload(profile)),
                    new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
            ui.space(actions, 8);
            actions.addView(ui.button("从服务器恢复", Ui.Icon.IN, Ui.SOFT, Ui.ACCENT, () -> list(profile)),
                    new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
            server.addView(actions);
        }
        return server;
    }

    private void edit(RemoteBackup.Protocol protocol, String title) {
        boolean smb = protocol == RemoteBackup.Protocol.SMB;
        RemoteBackup.Profile prior = preferences.load(protocol);
        LinearLayout fields = ui.column();
        ui.padding(fields, 22, 4, 22, 10);
        EditText host = field(fields, "服务器 IP 或主机名", prior == null ? "" : prior.host(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, "192.168.1.10");
        EditText port = field(fields, "端口", prior == null ? "" : Integer.toString(prior.port()),
                InputType.TYPE_CLASS_NUMBER, Integer.toString(protocol.port));
        EditText user = field(fields, smb ? "用户名" : "用户名（留空为匿名）",
                prior == null ? "" : prior.user(), InputType.TYPE_CLASS_TEXT, "");
        EditText password = field(fields, "密码", prior == null ? "" : prior.password(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "");
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        EditText share = smb ? field(fields, "共享名", prior == null ? "" : prior.share(),
                InputType.TYPE_CLASS_TEXT, "例如 Backup") : null;
        EditText folder = field(fields, "备份目录（留空用根目录）", prior == null ? "" : prior.folder(),
                InputType.TYPE_CLASS_TEXT, "目录需预先创建，例如 phone/roadlog");
        EditText domain = smb ? field(fields, "域或计算机名（可留空）", prior == null ? "" : prior.domain(),
                InputType.TYPE_CLASS_TEXT, "") : null;
        ui.gap(fields, 7);
        fields.addView(ui.text(smb ? "支持 SMB 2 和 SMB 3。"
                : "FTP 传输为明文，适用于你信任的局域网。", 12, Ui.SECONDARY, false));

        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(title + "设置")
                .setView(ui.scroll(fields))
                .setPositiveButton("保存", null).setNegativeButton("取消", null)
                .setNeutralButton("测试连接", null).create();
        dialog.setOnShowListener(event -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    RemoteBackup.Profile value = profile(protocol, host, port, user, password, share, folder, domain);
                    preferences.save(value);
                    dialog.dismiss();
                    activity.refreshBackup();
                } catch (IllegalArgumentException ex) {
                    activity.message("请检查设置", ex.getMessage());
                } catch (Exception ex) {
                    activity.message("未保存", "无法保存服务器设置，请重试。");
                }
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                try {
                    RemoteBackup.Profile value = profile(protocol, host, port, user, password, share, folder, domain);
                    run("正在测试连接…", () -> {
                        try (RemoteBackup client = RemoteBackup.connect(value)) {
                            client.listBackups();
                        }
                        return value.address();
                    }, address -> activity.message("连接成功", "已能读取 " + address));
                } catch (IllegalArgumentException ex) {
                    activity.message("请检查设置", ex.getMessage());
                }
            });
        });
        dialog.show();
    }

    private RemoteBackup.Profile profile(RemoteBackup.Protocol protocol, EditText host,
                                         EditText port, EditText user, EditText password,
                                         EditText share, EditText folder, EditText domain) {
        return RemoteBackup.Profile.create(protocol, value(host), value(port), value(user), value(password),
                value(share), value(folder), value(domain));
    }

    EditText field(LinearLayout parent, String title, String value, int type, String hint) {
        ui.gap(parent, 9);
        TextView label = ui.text(title, 13, Ui.SECONDARY, true);
        parent.addView(label);
        EditText input = new EditText(activity);
        input.setId(View.generateViewId());
        label.setLabelFor(input.getId());
        input.setInputType(type);
        input.setSingleLine(true);
        input.setTextSize(15);
        input.setText(value);
        input.setHint(hint);
        ui.styleInput(input);
        if (input.length() > 0) input.setSelection(input.length());
        ui.gap(parent, 5);
        parent.addView(input, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        return input;
    }

    private static String value(EditText field) {
        return field == null ? "" : field.getText().toString();
    }

    private void chooseExportFile() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/gzip");
        intent.putExtra(Intent.EXTRA_TITLE, BackupCodec.newName());
        choose(intent, EXPORT_FILE);
    }

    private void chooseImportFile() {
        if (!canRestore()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        choose(intent, IMPORT_FILE);
    }

    private void choose(Intent intent, int requestCode) {
        try {
            activity.startActivityForResult(intent, requestCode);
        } catch (ActivityNotFoundException ex) {
            activity.message("文件选择器不可用", "请启用系统文件管理器后重试。");
        }
    }

    void chosen(int requestCode, Uri document) {
        if (requestCode == EXPORT_FILE) {
            run("正在导出备份…", () -> withTemp(file -> {
                int trips = codec.writeTo(file);
                try (InputStream in = new FileInputStream(file);
                     OutputStream out = activity.getContentResolver().openOutputStream(document, "wt")) {
                    if (out == null) throw new IOException("无法写入所选文件");
                    BackupCodec.copy(in, out);
                }
                return trips;
            }), count -> activity.message("备份已导出", "已保存 " + count + " 次行程及出行方式。"));
        } else if (requestCode == IMPORT_FILE && canRestore()) {
            restore("正在导入备份…", () -> {
                try (InputStream in = activity.getContentResolver().openInputStream(document)) {
                    if (in == null) throw new IOException("无法打开所选文件");
                    return codec.restore(in);
                }
            });
        }
    }

    private void upload(RemoteBackup.Profile profile) {
        run("正在备份到 " + profile.protocol() + "…", () -> withTemp(file -> {
            int count = codec.writeTo(file);
            String name = BackupCodec.newName();
            try (RemoteBackup client = RemoteBackup.connect(profile)) {
                client.upload(name, file);
            }
            return count;
        }), count -> activity.message("服务器备份完成",
                "已将 " + count + " 次行程备份到\n" + profile.address()));
    }

    private void list(RemoteBackup.Profile profile) {
        if (!canRestore()) return;
        run("正在读取服务器备份…", () -> {
            try (RemoteBackup client = RemoteBackup.connect(profile)) {
                return client.listBackups();
            }
        }, files -> pickBackup(profile, files));
    }

    private void pickBackup(RemoteBackup.Profile profile, List<String> files) {
        if (files.isEmpty()) {
            activity.message("没有找到备份", "服务器目录中还没有行程轨迹备份文件。");
            return;
        }
        String[] labels = new String[files.size()];
        for (int i = 0; i < files.size(); i++) {
            String name = files.get(i);
            labels[i] = name.substring(8, 12) + "/" + name.substring(12, 14) + "/" + name.substring(14, 16)
                    + "  " + name.substring(17, 19) + ":" + name.substring(19, 21) + ":" + name.substring(21, 23)
                    + "  ·  " + name.substring(24, 32);
        }
        new AlertDialog.Builder(activity).setTitle("选择服务器备份")
                .setItems(labels, (dialog, which) -> download(profile, files.get(which)))
                .setNegativeButton("取消", null).show();
    }

    private void download(RemoteBackup.Profile profile, String name) {
        if (!canRestore()) return;
        restore("正在从 " + profile.protocol() + " 恢复…", () -> withTemp(file -> {
            try (RemoteBackup client = RemoteBackup.connect(profile)) {
                client.download(name, file);
            }
            try (InputStream in = new FileInputStream(file)) {
                return codec.restore(in);
            }
        }));
    }

    private boolean canRestore() {
        if (RecorderService.live.running() || activity.startPending() || app.restoring) {
            activity.message("请先结束本次记录", "行程保存后即可恢复备份。");
            return false;
        }
        return true;
    }

    private void restore(String title, Callable<BackupCodec.ImportResult> work) {
        app.restoring = true;
        run(title, () -> {
            try {
                return work.call();
            } finally {
                app.restoring = false;
            }
        }, result -> {
            activity.restoreCompleted();
            activity.message("恢复完成", "新增 " + result.added() + " 次行程，跳过 "
                    + result.existing() + " 次已有行程，新增 " + result.modes() + " 种出行方式。");
        });
    }

    private <T> T withTemp(FileWork<T> work) throws Exception {
        File file = File.createTempFile("roadlog-", ".json.gz", activity.getCacheDir());
        try {
            return work.run(file);
        } finally {
            file.delete();
        }
    }

    private <T> void run(String title, Callable<T> work, Consumer<T> done) {
        LinearLayout contents = ui.row();
        ui.padding(contents, 20, 18, 20, 18);
        contents.setGravity(Gravity.CENTER_VERTICAL);
        contents.addView(new ProgressBar(activity), new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
        ui.space(contents, 14);
        contents.addView(ui.text(title, 15, Ui.INK, true), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        progress = new AlertDialog.Builder(activity).setView(contents).setCancelable(false).show();
        app.transfers.execute(() -> {
            try {
                T result = work.call();
                activity.runOnUiThread(() -> finish(() -> done.accept(result)));
            } catch (Exception ex) {
                String error = RemoteBackup.message(ex);
                activity.runOnUiThread(() -> finish(() -> activity.message("操作未完成", error)));
            }
        });
    }

    private void finish(Runnable action) {
        close();
        if (!activity.isFinishing() && !activity.isDestroyed()) action.run();
    }

    void close() {
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
    }

    private interface FileWork<T> {
        T run(File file) throws Exception;
    }
}
