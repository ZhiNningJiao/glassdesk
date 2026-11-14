package io.local.glassdesk;

import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import rikka.shizuku.Shizuku;

/**
 * 增强模式：以 shell（和 adb 一样的）身份跑少数几条命令，做普通 App / 无障碍做不到的事。
 * 现在的来源是 Shizuku。没有它 GlassDesk 照常工作，只是少了这些增强（见 PRODUCT.md「增强模式」）。
 *
 * 只放行白名单里的命令，而且不经过 sh 解释（按空格拆成参数直接执行），
 * 所以 GlassDesk 就算出了问题，也只能查/改窗口和这几项显示设置，不是一个能随便跑命令的后门。
 *
 * 清单里必须声明 moe.shizuku.manager.permission.API_V23：Shizuku 服务靠它认出客户端、把 binder 送过来。
 * 2026-11-13 在 ColorOS 16.0.9 上 Shizuku 自己弹的授权框一闪就退（「设备制造商限制了 adb 权限」，
 * 开发者选项里也没有「禁止权限监控」）；备选入口是在 Shizuku App 的「已授权应用」列表里直接打开 GlassDesk。
 */
final class Shell {
    static final String TAG = "GlassDesk.Shell";
    static final int REQ = 7301;

    /** 允许的命令前缀（完整匹配到参数之前）。新增命令先想清楚再加。 */
    private static final String[] ALLOWED = {
            "am stack list",
            "am stack remove ",
            "am task resize ",
            "am task set-windowing-mode ",
            "am start --display 0 --windowingMode ",
            "settings get system show_touches",
            "settings put system show_touches ",
            "wm density ",
    };

    static boolean allowed(String cmd) {
        if (cmd == null || cmd.matches(".*[;&|`$<>\\\\'\"].*")) return false;
        for (String a : ALLOWED) if (cmd.equals(a.trim()) || cmd.startsWith(a)) return true;
        return false;
    }

    // ---------------- 两个来源：Shizuku，或自建助手（ShellHelper，adb 启动，信箱传话） ----------------

    private static volatile java.io.File mailbox;
    private static volatile android.content.Context app;
    /** 本机 adb（127.0.0.1:5555）端口开着吗：后台线程定期查（主线程不许碰网络） */
    private static volatile boolean adbPort;

    /** GlassService / MainActivity 启动时调一次：信箱 = 自己的外部私有目录（别的 App 进不去） */
    static void init(android.content.Context c) {
        if (app == null) app = c.getApplicationContext();
        if (mailbox == null) mailbox = c.getExternalFilesDir("shell");
        refreshAdb();
    }

    /** 后台查一次本机 adb 端口 */
    static void refreshAdb() {
        new Thread(() -> adbPort = AdbClient.portOpen(), "glassdesk-adbcheck").start();
    }

    static boolean adbTrusted() {
        android.content.Context c = app;
        return c != null && c.getSharedPreferences("glassdesk", android.content.Context.MODE_PRIVATE).getBoolean("adb_trusted", false);
    }

    static boolean adbReady() { return adbPort && adbTrusted(); }

    /** 第一次连本机 adb：手机弹「允许 USB 调试吗？」，勾「始终允许」。成功返回 true。不要在主线程调用。 */
    static boolean trustAdb() {
        android.content.Context c = app;
        if (c == null) return false;
        String out = AdbClient.run(c, "echo glassdesk-ok", 60_000);
        boolean ok = out != null && out.contains("glassdesk-ok");
        c.getSharedPreferences("glassdesk", android.content.Context.MODE_PRIVATE).edit().putBoolean("adb_trusted", ok).apply();
        adbPort = ok || AdbClient.portOpen();
        Log.i(TAG, "本机 adb " + (ok ? "已信任" : "没连上/没被允许"));
        return ok;
    }

    /** 拔眼镜时 adb 服务会重启：等端口重新开起来（最多 ms 毫秒）。不要在主线程调用。 */
    static boolean waitAdb(long ms) {
        if (!adbTrusted()) return false;
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (AdbClient.portOpen()) { adbPort = true; return true; }
            try { Thread.sleep(500); } catch (InterruptedException e) { return false; }
        }
        adbPort = false;
        return false;
    }

    static boolean shizukuAvailable() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    static boolean shizukuGranted() {
        try {
            return shizukuAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 助手每 3 秒写一次 helper.alive；10 秒内写过就算在 */
    static boolean helperAlive() {
        java.io.File d = mailbox;
        if (d == null) return false;
        java.io.File f = new java.io.File(d, "helper.alive");
        return f.exists() && System.currentTimeMillis() - f.lastModified() < 10_000;
    }

    static boolean available() { return shizukuAvailable() || adbPort || helperAlive(); }

    static boolean granted() { return shizukuGranted() || adbReady() || helperAlive(); }

    /** 弹 Shizuku 的授权框（你点「允许」一次，之后 Shizuku 记住） */
    static void requestPermission() {
        try {
            if (shizukuAvailable() && !shizukuGranted()) Shizuku.requestPermission(REQ);
        } catch (Throwable t) {
            Log.w(TAG, "request failed " + t);
        }
    }

    static String status() {
        if (shizukuGranted()) return "✅ 已开启（Shizuku）";
        if (adbReady()) return "✅ 已开启（本机 adb）";
        if (adbPort && !adbTrusted()) return "本机 adb 端口开着，点这里连接（手机会问「允许 USB 调试」）";
        if (helperAlive()) return "✅ 已开启（adb 助手）";
        if (shizukuAvailable()) return "Shizuku 在运行但这台手机不让它授权；用 adb 助手（tools/shell-helper.sh start）";
        return "未开启（手机重启后要用 adb 启动助手：tools/shell-helper.sh start）";
    }

    /** 跑一条白名单里的命令，返回 stdout+stderr；不在白名单或失败返回 null。不要在主线程调用。 */
    static String run(String cmd) {
        if (!allowed(cmd)) { Log.w(TAG, "blocked: " + cmd); return null; }
        if (!shizukuGranted()) {
            if (adbTrusted() && app != null) {
                String out = AdbClient.run(app, cmd, 0);
                if (out != null) { adbPort = true; return out; }
            }
            return helperAlive() ? runViaHelper(cmd) : null;
        }
        try {
            // Shizuku 13 把 newProcess 收成了 private（官方推荐 UserService）；这里只跑几条短命令，反射最省事
            Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, cmd.trim().split("\\s+"), null, null);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "run failed: " + cmd + " " + t);
            return null;
        }
    }

    /** 信箱：写 <id>.req，等助手写回 <id>.res（最多 8 秒） */
    private static String runViaHelper(String cmd) {
        java.io.File d = mailbox;
        String id = Long.toHexString(System.nanoTime());
        java.io.File tmp = new java.io.File(d, id + ".tmp"), req = new java.io.File(d, id + ".req"), res = new java.io.File(d, id + ".res");
        try {
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) { o.write(cmd.getBytes(StandardCharsets.UTF_8)); }
            if (!tmp.renameTo(req)) return null;
            for (int i = 0; i < 160 && !res.exists(); i++) Thread.sleep(50);
            if (!res.exists()) { Log.w(TAG, "helper timeout: " + cmd); req.delete(); return null; }
            String out = new String(java.nio.file.Files.readAllBytes(res.toPath()), StandardCharsets.UTF_8);
            res.delete();
            return out;
        } catch (Exception e) {
            Log.w(TAG, "helper failed: " + cmd + " " + e);
            return null;
        }
    }

    // ---------------- 拔眼镜后修卡尺寸的窗口 ----------------

    static final class StuckTask {
        int rootId, taskId;
        String pkg, component;
        final Rect bounds = new Rect();
        @Override public String toString() { return pkg + "#" + taskId + bounds.toShortString(); }
    }

    private static final Pattern ROOT = Pattern.compile(
            "^RootTask id=(\\d+) bounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\] displayId=(\\d+)");
    private static final Pattern TASK = Pattern.compile("^\\s+taskId=(\\d+): ([\\w.]+)/([\\w.$]+)");

    /** 手机上尺寸不对的任务（不等于手机整屏，横竖都算）；pkgs 为 null 时不按包名过滤 */
    static List<StuckTask> findStuck(Set<String> pkgs, int w, int h) {
        String out = run("am stack list");
        List<StuckTask> list = new ArrayList<>();
        if (out == null) return list;
        StuckTask cur = null;
        boolean curOnPhone = false;
        for (String line : out.split("\n")) {
            Matcher m = ROOT.matcher(line);
            if (m.find()) {
                cur = new StuckTask();
                cur.rootId = Integer.parseInt(m.group(1));
                cur.bounds.set(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                        Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
                curOnPhone = "0".equals(m.group(6));
                continue;
            }
            Matcher tm = TASK.matcher(line);
            if (tm.find() && cur != null) {
                cur.taskId = Integer.parseInt(tm.group(1));
                cur.pkg = tm.group(2);
                String act = tm.group(3);
                cur.component = cur.pkg + "/" + act;
                Rect b = cur.bounds;
                boolean full = (b.left == 0 && b.top == 0)
                        && ((b.right == w && b.bottom == h) || (b.right == h && b.bottom == w));
                if (curOnPhone && !full && !b.isEmpty() && (pkgs == null || pkgs.contains(cur.pkg))) list.add(cur);
                cur = null;                                  // 一个 RootTask 只看它的第一个 task
            }
        }
        return list;
    }

    /**
     * 不关掉 App 地修好一个卡尺寸的任务（今天在 ColorOS 16.0.9 上用 adb 验证过的组合）：
     * 改成手机上的小窗 → 小窗拉满手机屏 → 改回全屏。修不好才从多任务里移除（相当于你划掉它）。
     * @return true = 修好且 App 还在；false = 只能移除
     */
    static boolean repair(StuckTask t, int w, int h) {
        String r = run("am task set-windowing-mode " + t.taskId + " 5");
        boolean viaStart = r == null || r.toLowerCase().matches("(?s).*(unknown|error|exception|usage).*");
        if (viaStart) run("am start --display 0 --windowingMode 5 -n " + t.component);
        sleep(400);
        run("am task resize " + t.taskId + " 0 0 " + w + " " + h);
        sleep(400);
        if (viaStart) run("am start --display 0 --windowingMode 1 -n " + t.component);
        else run("am task set-windowing-mode " + t.taskId + " 1");
        sleep(500);
        for (StuckTask s : findStuck(null, w, h)) {
            if (s.taskId == t.taskId) {
                run("am stack remove " + t.rootId);
                Log.i(TAG, "repair failed, removed " + t);
                return false;
            }
        }
        Log.i(TAG, "repaired " + t + (viaStart ? " (via am start)" : ""));
        return true;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
