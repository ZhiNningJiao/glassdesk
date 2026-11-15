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
