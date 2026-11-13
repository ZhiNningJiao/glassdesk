package io.local.glassdesk;

import android.content.pm.PackageManager;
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
 * 通过 Shizuku 以 shell（adb 同等）身份跑命令。
 * 用途只有一个：拔眼镜后把卡在眼镜尺寸的任务关掉（am stack remove），这件事普通 App / 无障碍都做不到
 * （ColorOS 的多任务界面不认注入的上划）。
 * Shizuku 手机重启后要在 Shizuku App 里用「无线调试」启动一次。
 */
final class Shell {
    static final String TAG = "GlassDesk.Shell";
    static final int REQ = 7301;

    static boolean available() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    static boolean granted() {
        try {
            return available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 弹 Shizuku 的授权框（用户点「允许」一次，之后记住） */
    static void requestPermission() {
        try {
            if (available() && !granted()) Shizuku.requestPermission(REQ);
        } catch (Throwable t) {
            Log.w(TAG, "request failed " + t);
        }
    }

    static String status() {
        if (!available()) return "未运行（重启后要在 Shizuku 里启动一次）";
        return granted() ? "已授权" : "已运行，未授权 GlassDesk";
    }

    /** 跑一条 shell 命令，返回 stdout+stderr；失败返回 null。不要在主线程调用。 */
    static String run(String cmd) {
        if (!granted()) return null;
        try {
            // Shizuku 13 把 newProcess 收成了 private（官方推荐 UserService），这里只跑几条 am 命令，反射调用最省事
            Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd + " 2>&1"}, null, null);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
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

    /**
     * 关掉手机上「卡在眼镜尺寸」的任务：displayId=0、尺寸不等于手机全屏、而且是这次在眼镜上用过的 App。
     * 用户自己在手机上开的小窗不在眼镜用过的名单里，不会被误关。
     * @return 关掉的 包名 列表；Shizuku 不可用返回 null
     */
    static List<String> removeStuckTasks(Set<String> pkgs, int phoneW, int phoneH) {
        String out = run("am stack list");
        if (out == null) return null;
        List<String> removed = new ArrayList<>();
        Pattern root = Pattern.compile("^RootTask id=(\\d+) bounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\] displayId=(\\d+)");
        Pattern task = Pattern.compile("^\\s+taskId=\\d+: ([\\w.]+)/");
        String curId = null;
        boolean curStuck = false;
        for (String line : out.split("\n")) {
            Matcher m = root.matcher(line);
            if (m.find()) {
                curId = m.group(1);
                int l = Integer.parseInt(m.group(2)), t = Integer.parseInt(m.group(3));
                int r = Integer.parseInt(m.group(4)), b = Integer.parseInt(m.group(5));
                boolean onPhone = "0".equals(m.group(6));
                curStuck = onPhone && !(l == 0 && t == 0 && r == phoneW && b == phoneH);
                continue;
            }
            Matcher tm = task.matcher(line);
            if (tm.find() && curId != null) {
                String pkg = tm.group(1);
                if (curStuck && pkgs.contains(pkg) && !removed.contains(pkg)) {
                    run("am stack remove " + curId);
                    removed.add(pkg);
                    Log.i(TAG, "removed stuck task " + curId + " " + pkg);
                }
                curId = null;          // 一个 RootTask 只看它的第一个 task
            }
        }
        return removed;
    }
}
