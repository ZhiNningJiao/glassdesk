package io.local.glassdesk;

import android.content.Context;
import android.graphics.Rect;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 增强模式：以 shell（和 adb 一样的）身份跑少数几条命令，做普通 App / 无障碍做不到的事。
 * 来源只有一个：GlassDesk 自己当 adb 客户端，连手机本机的 127.0.0.1:5555（见 AdbClient）。
 * 没有它 GlassDesk 照常工作，只是少了这些增强（见 PRODUCT.md「增强模式」）。
 *
 * 为什么不用 Shizuku / 常驻助手（2026-11-14 在一加 13 / ColorOS 16.0.9 上试过）：
 *  - Shizuku 授权框一闪就退（「设备制造商限制了 adb 权限」）；
 *  - 两者都是 adb 启动的常驻进程，USB 口一切换（插拔眼镜）adb 服务重启，它们就被清掉——
 *    偏偏拔眼镜那一刻最需要修窗口。本机 adb 端口在 adb 服务重启后会自己开回来，所以每次现连最稳。
 *
 * 只放行白名单里的命令，而且只允许字母、数字和 ._/:=- 这几个符号：
 * adb 的 shell: 服务会经过 sh，所以引号、分号、换行、$ 这类能拼出别的命令的字符一律拒绝。
 * GlassDesk 就算出了问题，也只能查/改窗口和这几项显示设置，不是一个能随便跑命令的后门。
 */
final class Shell {
    static final String TAG = "GlassDesk.Shell";

    /** 允许的命令前缀（完整匹配到参数之前）。新增命令先想清楚再加。 */
    private static final String[] ALLOWED = {
            "am stack list",
            "am stack remove ",
            "am task resize ",
            "am task set-windowing-mode ",
            "am start --display ",
            "settings get system show_touches",
            "settings put system show_touches ",
            "wm density ",
            // 工作模式连飞连：看现在是谁的 VPN（只读）、点一下飞连自己的下拉快捷开关（和你手点一样）
            "dumpsys vpn_management",
            // 「回到会议」：把飞书会议的任务挪进眼镜窗口的虚拟屏
            "am display move-stack ",
            // 飞书会议还在不在开：会议期间飞书挂着一个会议前台服务（只读，输出只有飞书自己的服务）
            "dumpsys activity services com.ss.android.lark",
            "cmd statusbar click-tile com.volcengine.corplink/com.bytedance.topgo.widget.QSTileService",
    };
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9 ._/:=-]+");

    /** 能不能原样拼进命令（组件名带 $ 之类的不行） */
    static boolean safe(String arg) { return arg != null && SAFE.matcher(arg).matches(); }

    static boolean allowed(String cmd) {
        if (cmd == null || !SAFE.matcher(cmd).matches()) return false;
        for (String a : ALLOWED) if (cmd.equals(a.trim()) || cmd.startsWith(a)) return true;
        return false;
    }

    private static volatile Context app;
    /** 本机 adb（127.0.0.1:5555）端口开着吗：后台线程定期查（主线程不许碰网络） */
    private static volatile boolean adbPort;
    private static volatile boolean portChecked;

    /** GlassService / MainActivity 启动时调一次 */
    static void init(Context c) {
        if (app == null) app = c.getApplicationContext();
        refreshAdb(null);
    }

    /** 后台查一次本机 adb 端口；done 在查完后（后台线程上）调用 */
    static void refreshAdb(Runnable done) {
        new Thread(() -> {
            adbPort = AdbClient.portOpen();
            portChecked = true;
            if (done != null) done.run();
        }, "glassdesk-adbcheck").start();
    }

    static boolean trusted() {
        Context c = app;
        return c != null && c.getSharedPreferences("glassdesk", Context.MODE_PRIVATE).getBoolean("adb_trusted", false);
    }

    /** 增强模式此刻能用（信任过 + 端口开着） */
    static boolean ready() { return adbPort && trusted(); }

    /** 信任过，但端口关了：手机重启过（tcpip 模式重启就没），要连一次 Mac */
    static boolean needsMac() { return portChecked && trusted() && !adbPort; }

    /** 第一次连本机 adb：手机弹「允许 USB 调试吗？」，勾「始终允许」。成功返回 true。不要在主线程调用。 */
    static boolean trustAdb() {
        Context c = app;
        if (c == null) return false;
        String out = AdbClient.run(c, "echo glassdesk-ok", 60_000);
        boolean ok = out != null && out.contains("glassdesk-ok");
        c.getSharedPreferences("glassdesk", Context.MODE_PRIVATE).edit().putBoolean("adb_trusted", ok).apply();
        adbPort = ok || AdbClient.portOpen();
        portChecked = true;
        Log.i(TAG, "本机 adb " + (ok ? "已信任" : "没连上/没被允许"));
        return ok;
    }

    /** 拔眼镜时 adb 服务会重启：等端口重新开起来（最多 ms 毫秒）。不要在主线程调用。 */
    static boolean waitAdb(long ms) {
        if (!trusted()) return false;
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (AdbClient.portOpen()) { adbPort = true; return true; }
            try { Thread.sleep(500); } catch (InterruptedException e) { return false; }
        }
        adbPort = false;
        return false;
    }

    static String status() {
        if (ready()) return "✅ 已开启（本机 adb）";
        if (needsMac()) return "⚠️ 暂停：本机 adb 端口关了（多半是手机重启过）。连 Mac 跑 tools/enhance.sh 就恢复";
        if (adbPort) return "端口开着，点这里连接（手机会问「允许 USB 调试」，勾「始终允许」再点允许）";
        return "未开启：手机连 Mac 跑 tools/enhance.sh，再点这里";
    }

    /** 跑一条白名单里的命令，返回输出；不在白名单或失败返回 null。不要在主线程调用。 */
    static String run(String cmd) {
        if (!allowed(cmd)) { Log.w(TAG, "blocked: " + cmd); return null; }
        Context c = app;
        if (c == null || !trusted()) return null;
        String out = AdbClient.run(c, cmd, 0);
        adbPort = out != null || AdbClient.portOpen();
        return out;
    }

    // ---------------- 拔眼镜后修卡尺寸的窗口 ----------------

    static final class StuckTask {
        int rootId, taskId;
        String pkg, component;
        /** 窗口模式：fullscreen / freeform / …（am stack list 的 configuration 行里的 mWindowingMode） */
        String mode;
        final Rect bounds = new Rect();
        /** 干净的全屏：不是小窗，并且铺满 w x h（竖屏 App 加黑边时任务本身也是铺满的） */
        boolean cleanFull(int w, int h) {
            return !"freeform".equals(mode) && bounds.left == 0 && bounds.top == 0 && bounds.right == w && bounds.bottom == h;
        }
        @Override public String toString() { return pkg + "#" + taskId + " " + mode + " " + bounds.toShortString(); }
    }

    private static final Pattern MODE = Pattern.compile("mWindowingMode=(\\w+)");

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
     * 刚挪到眼镜上的小窗，尺寸不合适时拉回眼镜里面：
     *  - 超出屏幕（有些 App 记着手机上的小窗位置，比如 [276,684][804,1764]，眼镜只有 1080 高，标题栏可能看不见）；
     *  - 几乎占满整屏（占满的小窗和全屏在无障碍里分不出来，GlassDesk 会以为已经全屏，拔出就卡）。
     * 改成 [36,36][w-130,h-57]，标题栏一定看得见，GlassDesk 再点最大化。全屏的任务 am task resize 不生效，无害。
     */
    static void fitOnDisplay(String pkg, int displayId, int w, int h) {
        String out = run("am stack list");
        if (out == null) return;
        int rootDisplay = -1;
        Rect b = new Rect();
        for (String line : out.split("\n")) {
            Matcher m = ROOT.matcher(line);
            if (m.find()) {
                rootDisplay = Integer.parseInt(m.group(6));
                b.set(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                        Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
                continue;
            }
            Matcher tm = TASK.matcher(line);
            if (!tm.find()) continue;                     // RootTask 和 taskId 之间还有一行 configuration=…
            if (rootDisplay != displayId || !pkg.equals(tm.group(2))) { rootDisplay = -1; continue; }
            boolean outside = b.left < 0 || b.top < 0 || b.right > w || b.bottom > h;
            boolean nearlyFull = b.width() >= w - 8 && b.height() >= h - 8;
            if (outside || nearlyFull) {
                run("am task resize " + tm.group(1) + " 36 36 " + (w - 130) + " " + (h - 57));
                Log.i(TAG, "fit " + pkg + " " + b.toShortString() + " → 小窗拉回眼镜里");
            }
            return;
        }
    }

    /**
     * App 窗口的虚拟屏上：从手机挪过来的任务会是「全屏 + 旧小窗尺寸」，缩在一角。
     * 和拔眼镜修窗口同一套：改小窗 → 拉满这块屏 → 改回全屏。已经铺满的不动。
     * @return true = 铺满了（本来就满或修好了）
     */
    static boolean fillDisplay(String pkg, int displayId, int w, int h) {
        for (int attempt = 0; attempt < 2; attempt++) {
            StuckTask t = taskOn(pkg, displayId);
            if (t == null) return false;
            if (t.cleanFull(w, h)) return true;
            if (!safe(t.component)) return false;
            Log.i(TAG, "fill " + t + " on display " + displayId);
            run("am start --display " + displayId + " --windowingMode 5 -n " + t.component);
            sleep(300);
            run("am task resize " + t.taskId + " 0 0 " + w + " " + h);
            sleep(300);
            run("am start --display " + displayId + " --windowingMode 1 -n " + t.component);
            sleep(400);
        }
        StuckTask t = taskOn(pkg, displayId);
        return t != null && t.cleanFull(w, h);
    }

    private static final Pattern TOP_ACT = Pattern.compile("topActivity=ComponentInfo\\{([\\w.]+)/([\\w.$]+)\\}");

    /**
     * 找某个包里「顶上 Activity 或根 Activity 的类名含 clsPart」的任务，所有屏都找。
     * @return {RootTask id, 所在屏, taskId}；没有返回 null
     */
    static int[] findTaskWith(String pkg, String clsPart) {
        String out = run("am stack list");
        if (out == null) return null;
        int root = -1, disp = -1;
        for (String line : out.split("\n")) {
            Matcher m = ROOT.matcher(line);
            if (m.find()) { root = Integer.parseInt(m.group(1)); disp = Integer.parseInt(m.group(6)); continue; }
            Matcher tm = TASK.matcher(line);
            if (!tm.find() || root < 0) continue;
            if (pkg.equals(tm.group(2))) {
                Matcher top = TOP_ACT.matcher(line);
                String topCls = top.find() ? top.group(2) : "";
                if (tm.group(3).contains(clsPart) || topCls.contains(clsPart)) {
                    return new int[]{root, disp, Integer.parseInt(tm.group(1))};
                }
            }
            root = -1;
        }
        return null;
    }

    /** 某块屏上某个包的任务（第一个） */
    static StuckTask taskOn(String pkg, int displayId) {
        String out = run("am stack list");
        if (out == null) return null;
        StuckTask cur = null;
        int disp = -1;
        for (String line : out.split("\n")) {
            Matcher m = ROOT.matcher(line);
            if (m.find()) {
                cur = new StuckTask();
                cur.rootId = Integer.parseInt(m.group(1));
                cur.bounds.set(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                        Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
                disp = Integer.parseInt(m.group(6));
                continue;
            }
            Matcher mm = MODE.matcher(line);
            if (cur != null && cur.mode == null && mm.find()) { cur.mode = mm.group(1); continue; }
            Matcher tm = TASK.matcher(line);
            if (tm.find() && cur != null) {
                if (disp == displayId && pkg.equals(tm.group(2))) {
                    cur.taskId = Integer.parseInt(tm.group(1));
                    cur.pkg = tm.group(2);
                    cur.component = cur.pkg + "/" + tm.group(3);
                    return cur;
                }
                cur = null;
            }
        }
        return null;
    }

    /**
     * 不关掉 App 地修好一个卡尺寸的任务（ColorOS 16.0.9 上用 adb 验证过的组合）：
     * 改成手机上的小窗 → 小窗拉满手机竖屏 → 改回全屏。修不好才从多任务里移除（相当于你划掉它）。
     * 已知限制：修好的任务会记着「手机竖屏整屏」这个尺寸（系统只有标题栏的最大化键能清掉它，shell 清不掉：
     * am task resize 不收空尺寸，am display move-stack 不许挪到当前屏）。竖屏用没问题；这个 App 以后要横屏全屏时
     * 可能不对，在多任务里划掉重开就好。
     * @return true = 修好且 App 还在；false = 只能移除
     */
    static boolean repair(StuckTask t, int w, int h) {
        String r = run("am task set-windowing-mode " + t.taskId + " 5");
        boolean viaStart = r == null || r.toLowerCase().matches("(?s).*(unknown|error|exception|usage).*");
        if (viaStart) run("am start --display 0 --windowingMode 5 -n " + t.component);   // 类名带 $ 会被拒，走到最后的移除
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
