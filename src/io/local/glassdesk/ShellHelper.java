package io.local.glassdesk;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 增强模式的自建助手（Shizuku 在这台 ColorOS 上拒绝授权，见 Shell.java）。
 *
 * 用 adb 以 shell 身份启动（tools/shell-helper.sh start），常驻后台：
 *   app_process -Djava.class.path=<GlassDesk 的 apk> /system/bin io.local.glassdesk.ShellHelper <信箱目录>
 * 和 GlassDesk 用「信箱」传话：信箱是 GlassDesk 自己的外部私有目录（Android/data/io.local.glassdesk/files/shell），
 * 安卓 11 起别的 App 进不去，只有 GlassDesk 和 adb/shell 能读写——所以写进来的指令一定来自 GlassDesk。
 *   GlassDesk 写 <id>.req（一行命令）→ 助手执行 → 写 <id>.res（输出）→ 删 .req
 * 只执行 Shell.allowed() 白名单里的命令，按空格拆参数直接执行，不经过 sh。
 * 每 3 秒写一次 helper.alive，GlassDesk 据此判断助手在不在；信箱里出现 helper.stop 就退出。
 * 手机重启后助手就没了，要再用 adb 启动一次。
 */
public final class ShellHelper {
    private ShellHelper() {}

    public static void main(String[] args) throws Exception {
        File dir = new File(args.length > 0 ? args[0] : "/sdcard/Android/data/io.local.glassdesk/files/shell");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File alive = new File(dir, "helper.alive"), stop = new File(dir, "helper.stop");
        //noinspection ResultOfMethodCallIgnored
        stop.delete();
        System.out.println("glassdesk shell helper on " + dir + " pid " + android.os.Process.myPid());
        long lastBeat = 0;
        while (!stop.exists()) {
            long now = System.currentTimeMillis();
            if (now - lastBeat > 3000) {
                write(alive, Long.toString(now));
                lastBeat = now;
            }
            File[] reqs = dir.listFiles((d, n) -> n.endsWith(".req"));
            if (reqs != null) for (File req : reqs) handle(req);
            Thread.sleep(120);
        }
        //noinspection ResultOfMethodCallIgnored
        alive.delete();
        //noinspection ResultOfMethodCallIgnored
        stop.delete();
    }

    private static void handle(File req) {
        String id = req.getName().substring(0, req.getName().length() - 4);
        File res = new File(req.getParentFile(), id + ".res"), tmp = new File(req.getParentFile(), id + ".res.tmp");
        String out;
        try {
            String cmd = new String(Files.readAllBytes(req.toPath()), StandardCharsets.UTF_8).trim();
            if (!Shell.allowed(cmd)) {
                out = "BLOCKED " + cmd;
            } else {
                Process p = new ProcessBuilder(cmd.split("\\s+")).redirectErrorStream(true).start();
                try (InputStream in = p.getInputStream()) { out = new String(readAll(in), StandardCharsets.UTF_8); }
                p.waitFor();
            }
        } catch (Exception e) {
            out = "ERROR " + e;
        }
        write(tmp, out);
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(res);
        //noinspection ResultOfMethodCallIgnored
        req.delete();
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    private static void write(File f, String s) {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }
}
