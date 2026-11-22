package io.local.glassdesk;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;

import java.io.FileDescriptor;
import java.net.InetAddress;

/**
 * 调试工具：探眼镜的 USB 网卡（XREAL 1 Pro+ 插上后手机多出 eth0=169.254.2.10、eth1=169.254.1.10）。
 * 普通 socket 会按默认网络（Wi-Fi）路由，连不到眼镜，所以先 SO_BINDTODEVICE 绑到网卡上。
 * 只连接、只读，不往眼镜写任何东西。在 Mac 上：
 *   adb shell CLASSPATH=$(adb shell pm path io.local.glassdesk | cut -d: -f2) app_process /system/bin io.local.glassdesk.NetProbe scan eth0 169.254.2.1 1 65535
 *   ... NetProbe read eth0 169.254.2.1 52998 [字节数] [毫秒]
 */
public final class NetProbe {
    private static final int SO_BINDTODEVICE = 25;

    public static void main(String[] a) throws Exception {
        String mode = a[0], iface = a[1];
        InetAddress host = InetAddress.getByName(a[2]);
        if ("scan".equals(mode)) {
            int from = Integer.parseInt(a[3]), to = Integer.parseInt(a[4]);
            int open = 0;
            for (int p = from; p <= to; p++) {
                FileDescriptor fd = open(iface, 400);
                try {
                    Os.connect(fd, host, p);
                    System.out.println("open " + p);
                    open++;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ECONNREFUSED) System.out.println("port " + p + " " + OsConstants.errnoName(e.errno));
                } finally {
                    Os.close(fd);
                }
            }
            System.out.println("scan done " + from + "-" + to + ", open " + open);
            return;
        }
        if ("watch".equals(mode)) {   // watch eth0 169.254.2.1 秒数 端口...：同时挂几个端口，打印 IMU 以外的一切
            int secs = Integer.parseInt(a[3]);
            for (int i = 4; i < a.length; i++) {
                final int p = Integer.parseInt(a[i]);
                Thread t = new Thread(() -> watch(iface, host, p, secs));
                t.setDaemon(true);
                t.start();
            }
            Thread.sleep(secs * 1000L + 500);
            System.out.println("watch done");
            return;
        }
        int port = Integer.parseInt(a[3]);
        int max = a.length > 4 ? Integer.parseInt(a[4]) : 512;
        int ms = a.length > 5 ? Integer.parseInt(a[5]) : 3000;
        FileDescriptor fd = open(iface, 1500);
        Os.connect(fd, host, port);
        System.out.println("connected " + a[2] + ":" + port);
        byte[] buf = new byte[8192];
        StringBuilder hex = new StringBuilder();
        long t0 = System.nanoTime(), total = 0;
        int reads = 0;
        while ((System.nanoTime() - t0) / 1_000_000 < ms) {
            int n;
            try { n = Os.read(fd, buf, 0, buf.length); } catch (ErrnoException e) { System.out.println("read " + OsConstants.errnoName(e.errno)); break; }
            if (n <= 0) { System.out.println("closed by peer"); break; }
            reads++;
            for (int i = 0; i < n && total + i < max; i++) hex.append(String.format("%02x", buf[i] & 0xff)).append((total + i + 1) % 32 == 0 ? "\n" : " ");
            total += n;
        }
        long el = Math.max(1, (System.nanoTime() - t0) / 1_000_000);
        System.out.println(total + " bytes in " + reads + " reads, " + el + "ms (" + (total * 1000 / el) + " B/s)");
        System.out.println(hex);
        Os.close(fd);
    }

    /** 52998 是 134 字节一帧、以 28 36 00 00 00 80 开头的 IMU 流：只报帧头不对的数据、加速度突变、每 5 秒一行统计；其它端口原样打印。 */
    private static void watch(String iface, InetAddress host, int port, int secs) {
        String tag = "[" + port + "] ";
        long t0 = System.currentTimeMillis();
        try {
            FileDescriptor fd = open(iface, 1000);
            Os.connect(fd, host, port);
            System.out.println(tag + "connected");
            byte[] buf = new byte[65536];
            java.io.ByteArrayOutputStream pend = new java.io.ByteArrayOutputStream();
            long frames = 0, odd = 0, lastStat = t0;
            while (System.currentTimeMillis() - t0 < secs * 1000L) {
                int n;
                try { n = Os.read(fd, buf, 0, buf.length); }
                catch (ErrnoException e) { if (e.errno == OsConstants.EAGAIN) continue; System.out.println(tag + "read " + OsConstants.errnoName(e.errno)); break; }
                if (n <= 0) { System.out.println(tag + "closed by peer"); break; }
                long now = System.currentTimeMillis();
                if (port != 52998) { System.out.println(tag + ts(now) + " " + n + "B " + hex(buf, 0, Math.min(n, 96))); continue; }
                pend.write(buf, 0, n);
                byte[] s = pend.toByteArray();
                int i = 0;
                while (s.length - i >= 134) {
                    if (imuHead(s, i)) {
                        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(s).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        float ax = b.getFloat(i + 46), ay = b.getFloat(i + 50), az = b.getFloat(i + 54);
                        double g = Math.sqrt(ax * ax + ay * ay + az * az);
                        if (Math.abs(g - 9.8) > 2.5) System.out.println(tag + ts(now) + String.format(" accel |a|=%.1f (%.1f %.1f %.1f)", g, ax, ay, az));
                        frames++;
                        i += 134;
                    } else {
                        int j = i + 1;
                        while (j + 6 <= s.length && !imuHead(s, j)) j++;
                        if (j + 6 > s.length) break;   // 等更多数据
                        odd++;
                        System.out.println(tag + ts(now) + " non-IMU " + (j - i) + "B " + hex(s, i, Math.min(j - i, 96)));
                        i = j;
                    }
                }
                pend.reset();
                pend.write(s, i, s.length - i);
                if (now - lastStat >= 5000) { System.out.println(tag + ts(now) + " imu frames " + frames + ", non-IMU " + odd); lastStat = now; }
            }
            Os.close(fd);
        } catch (Exception e) {
            System.out.println(tag + "error " + e);
        }
    }

    private static boolean imuHead(byte[] s, int i) {
        return (s[i] & 0xff) == 0x28 && (s[i + 1] & 0xff) == 0x36 && s[i + 2] == 0 && s[i + 3] == 0 && s[i + 4] == 0 && (s[i + 5] & 0xff) == 0x80;
    }

    private static String ts(long ms) { return new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date(ms)); }

    private static String hex(byte[] b, int off, int n) {
        StringBuilder h = new StringBuilder();
        for (int k = 0; k < n; k++) h.append(String.format("%02x", b[off + k] & 0xff)).append(' ');
        return h.toString();
    }

    private static FileDescriptor open(String iface, int timeoutMs) throws Exception {
        FileDescriptor fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0);
        Os.class.getMethod("setsockoptIfreq", FileDescriptor.class, int.class, int.class, String.class)
                .invoke(null, fd, OsConstants.SOL_SOCKET, SO_BINDTODEVICE, iface);
        StructTimeval tv = StructTimeval.fromMillis(timeoutMs);
        Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, tv);
        Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, tv);   // 也管 connect 的超时
        return fd;
    }
}
