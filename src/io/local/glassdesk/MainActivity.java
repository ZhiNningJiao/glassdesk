package io.local.glassdesk;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 状态页：权限是否齐、眼镜状态、上次窗口记录，加几个手动按钮。 */
public class MainActivity extends Activity {
    private TextView status;
    private Button setupBtn, mirrorBtn, modeBtn, shellBtn;

    // ---------------- 映射到眼镜的 App ----------------
    //  这些 App 在眼镜上画得不对（比如微信按手机的 480 dpi 画，放大三倍），改成留在手机上跑、把手机画面映射过去。

    private java.util.Set<String> mirrorSet() {
        return new java.util.HashSet<>(getSharedPreferences("glassdesk", MODE_PRIVATE)
                .getStringSet("mirror_pkgs", GlassService.DEFAULT_MIRROR));
    }

    private String label(String pkg) {
        try { return String.valueOf(getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0))); }
        catch (Exception e) { return pkg; }
    }

    private void pickMirrorApps() {
        android.content.pm.PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        java.util.TreeMap<String, String> apps = new java.util.TreeMap<>();      // 名字 → 包名，按名字排
        for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            String pkg = ri.activityInfo.packageName;
            if (!pkg.equals(getPackageName())) apps.put(String.valueOf(ri.loadLabel(pm)) + " ", pkg);
        }
        String[] names = apps.keySet().toArray(new String[0]);
        String[] pkgs = apps.values().toArray(new String[0]);
        java.util.Set<String> sel = mirrorSet();
        boolean[] checked = new boolean[pkgs.length];
        for (int i = 0; i < pkgs.length; i++) checked[i] = sel.contains(pkgs[i]);
        new android.app.AlertDialog.Builder(this)
                .setTitle("映射到眼镜的 App（在手机上运行）")
                .setMultiChoiceItems(names, checked, (d, i, on) -> { if (on) sel.add(pkgs[i]); else sel.remove(pkgs[i]); })
                .setPositiveButton("保存", (d, w) -> {
                    getSharedPreferences("glassdesk", MODE_PRIVATE).edit().putStringSet("mirror_pkgs", sel).apply();
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------- 一键设置向导 ----------------
    //  安卓不让 App 自己打开无障碍/悬浮窗/通知，只能把用户送到对应页面拨开关。
    //  向导按顺序打开缺的那一项；用户拨完按返回，onResume 自动接着打开下一项。
    //  某一项回来时还是没开（用户不想开），向导就停下，不反复弹。

    private static final int STEP_NONE = 0, STEP_NOTIF = 1, STEP_OVERLAY = 2, STEP_A11Y = 3;
    private int wizardStep = STEP_NONE;

    private boolean notifOk() {
        return checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    private boolean overlayOk() { return Settings.canDrawOverlays(this); }
    private boolean a11yOk() {
        String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return s != null && s.contains(getPackageName() + "/");
    }
    private boolean stepOk(int step) {
        return step == STEP_NOTIF ? notifOk() : step == STEP_OVERLAY ? overlayOk() : step == STEP_A11Y ? a11yOk() : true;
    }

    /** 打开下一项还没开的；全开了就收尾 */
    private void runWizard() {
        if (!notifOk()) {
            wizardStep = STEP_NOTIF;
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else if (!overlayOk()) {
            wizardStep = STEP_OVERLAY;
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } else if (!a11yOk() || GlassService.instance == null) {      // 没开，或者开着但服务停了（崩了要关掉再打开）
            wizardStep = STEP_A11Y;
            // 自己的无障碍服务可以直接打开它那一页（别人的不行）；不认就退回无障碍总列表
            Intent i = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME,
                            new android.content.ComponentName(this, GlassService.class).flattenToString());
            try { startActivity(i); } catch (Exception e) { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        } else {
            wizardStep = STEP_NONE;
        }
        refresh();
    }

    /** 从某一项的页面/弹框回来：开好了就接着下一项，没开就停 */
    private void wizardReturned() {
        if (wizardStep == STEP_NONE) return;
        if (stepOk(wizardStep)) runWizard(); else { wizardStep = STEP_NONE; refresh(); }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        wizardReturned();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Shell.init(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        col.setPadding(pad, pad * 2, pad, pad);

        status = new TextView(this);
        status.setTextSize(15);
        col.addView(status);

        setupBtn = addButton(col, "", this::runWizard);
        mirrorBtn = addButton(col, "", this::pickMirrorApps);
        shellBtn = addButton(col, "", () -> {
            if (Shell.trusted()) { Shell.refreshAdb(() -> runOnUiThread(this::refresh)); return; }
            shellBtn.setText("增强模式：正在连接本机 adb……手机弹「允许 USB 调试吗？」就勾「始终允许」再点允许");
            new Thread(() -> { Shell.trustAdb(); runOnUiThread(this::refresh); }, "glassdesk-trust").start();
        });
        modeBtn = addButton(col, "", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.setModeOn(!ModeTile.modeOn(this));
            else getSharedPreferences("glassdesk", MODE_PRIVATE).edit().putBoolean("mode_on", !ModeTile.modeOn(this)).apply();
            ModeTile.refresh(this);
            refresh();
        });
        addButton(col, "把「眼镜模式」开关加到下拉快捷栏", () -> {
            try {
                getSystemService(android.app.StatusBarManager.class).requestAddTileService(
                        new android.content.ComponentName(this, ModeTile.class), "眼镜模式",
                        android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_view),
                        getMainExecutor(), r -> { });
            } catch (Exception e) {
                android.widget.Toast.makeText(this, "请在下拉快捷栏的编辑里手动添加「眼镜模式」", android.widget.Toast.LENGTH_LONG).show();
            }
        });
        addButton(col, "在眼镜上恢复上次的窗口", () -> {
            GlassService s = GlassService.instance;
            if (s != null && s.glassesId() != -1) s.restore(s.glassesId());
            refresh();
        });
        addButton(col, "手机黑屏 开/关", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.toggleBlackout();
            refresh();
        });
        addButton(col, "光标：陀螺仪 ⇄ 触控板（眼镜上四指轻点也能切）", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.setGyroMode(!s.gyroMode());
            refresh();
        });
        addButton(col, "清空窗口记录", () -> {
            getSharedPreferences("glassdesk", MODE_PRIVATE).edit()
                    .remove("session").apply();
            refresh();
        });
        addButton(col, "导出诊断日志（出问题时点，回家让 Claude 用 adb 拉）", this::exportLogs);
        addButton(col, "刷新", this::refresh);

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        setContentView(sv);
    }

    private String batteryLog() {
        StringBuilder sb = new StringBuilder();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(getSharedPreferences("glassdesk", MODE_PRIVATE).getString("battery_log", "[]"));
            for (int i = arr.length() - 1; i >= 0 && i >= arr.length() - 3; i--) {
                org.json.JSONObject o = arr.getJSONObject(i);
                long min = o.optLong("min");
                int from = o.optInt("from"), to = o.optInt("to");
                sb.append(new java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.CHINA).format(new java.util.Date(o.optLong("at"))))
                        .append("  ").append(min).append(" 分钟  ").append(from).append("% → ").append(to).append('%')
                        .append(o.optBoolean("chg") ? "（充着电）" : "（每小时约 " + Math.round((from - to) * 60f / Math.max(1, min)) + "%）")
                        .append('\n');
            }
        } catch (Exception ignored) { }
        return sb.length() == 0 ? "（还没有，插拔一次眼镜就有）\n" : sb.toString();
    }

    /** 自己进程的 logcat + 状态快照，写到 Android/data/io.local.glassdesk/files/logs/ */
    private void exportLogs() {
        new Thread(() -> {
            String path;
            try {
                java.io.File dir = getExternalFilesDir("logs");
                String ts = new java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.ROOT).format(new java.util.Date());
                java.io.File f = new java.io.File(dir, "glassdesk-" + ts + ".txt");
                Process p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "time"});
                byte[] logs;
                try (java.io.InputStream in = p.getInputStream()) { logs = in.readAllBytes(); }
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                    o.write(("=== 状态 ===\n" + status.getText() + "\n=== logcat（GlassDesk 自己的进程）===\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    o.write(logs);
                }
                path = f.getAbsolutePath();
            } catch (Exception e) {
                path = "失败：" + e;
            }
            String msg = path;
            runOnUiThread(() -> android.widget.Toast.makeText(this, "已导出：" + msg, android.widget.Toast.LENGTH_LONG).show());
        }, "glassdesk-export").start();
    }

    private Button addButton(LinearLayout col, String label, Runnable r) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setOnClickListener(v -> r.run());
        col.addView(btn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return btn;
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        Shell.refreshAdb(() -> runOnUiThread(this::refresh));
        // 通知权限是弹框，结果走 onRequestPermissionsResult；设置页回来走这里
        if (wizardStep == STEP_OVERLAY || wizardStep == STEP_A11Y) wizardReturned();
    }

    private void refresh() {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (!notifOk()) missing.add("通知");
        if (!overlayOk()) missing.add("悬浮窗");
        if (!a11yOk()) missing.add("无障碍");
        boolean dead = missing.isEmpty() && GlassService.instance == null;   // 无障碍开着，服务却没在跑
        setupBtn.setText(dead ? "⚠️ GlassDesk 服务停了（多半是出错崩了）：点这里，把 GlassDesk 关掉再打开"
                : missing.isEmpty() ? "✅ 权限都已就绪"
                : "一键设置：还差 " + String.join("、", missing) + "（每页拨一个开关、按返回，自动跳下一项）");
        setupBtn.setEnabled(!missing.isEmpty() || dead);
        modeBtn.setText(ModeTile.modeOn(this) ? "眼镜模式：开（点这里关闭，手机马上恢复原样）" : "眼镜模式：关（点这里打开）");
        shellBtn.setText("增强模式：" + Shell.status());
        shellBtn.setEnabled(true);
        StringBuilder mm = new StringBuilder();
        for (String p : mirrorSet()) { if (mm.length() > 0) mm.append("、"); mm.append(label(p)); }
        mirrorBtn.setText("映射到眼镜的 App：" + (mm.length() == 0 ? "无" : mm) + "（点此修改）");
        GlassService s = GlassService.instance;
        StringBuilder sb = new StringBuilder("GlassDesk\n\n");
        sb.append("无障碍服务：").append(s != null ? "✅ 运行中"
                : a11yOk() ? "⚠️ 开关开着但服务没在跑（刚打开就等几秒；一直这样是崩了，去无障碍里关掉再打开）" : "❌ 未开启").append('\n');
        sb.append("悬浮窗权限：").append(overlayOk() ? "✅" : "❌").append('\n');
        sb.append("通知权限：").append(notifOk() ? "✅" : "❌").append('\n');
        if (s != null) {
            sb.append("眼镜：").append(s.glassesId() == -1 ? "未连接" : "display " + s.glassesId()
                    + (s.exited() ? "（眼镜模式关着）" : "")).append('\n');
            sb.append("黑屏：").append(s.blackoutOn() ? "开" : "关").append('\n');
            sb.append("最近：").append(s.lastEvent).append('\n');
        }
        sb.append("增强模式：").append(Shell.status()).append('\n');
        sb.append("\n眼镜耗电（最近几次）：\n").append(batteryLog());
        sb.append("\n最近事件：\n");
        java.util.List<String> ev;
        synchronized (GlassService.EVENTS) { ev = new java.util.ArrayList<>(GlassService.EVENTS); }
        if (ev.isEmpty()) sb.append("（无）\n");
        for (int i = ev.size() - 1; i >= 0 && i >= ev.size() - 15; i--) sb.append(ev.get(i));
        sb.append("\n上次的窗口：\n").append(getSharedPreferences("glassdesk", MODE_PRIVATE)
                .getString("session", "（无）")).append('\n');
        status.setText(sb);
    }
}
