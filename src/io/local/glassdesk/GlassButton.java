package io.local.glassdesk;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * 眼镜右上角的「快捷键」（XREAL 叫 Quick Button；连过空间之眼后被眼镜自动设成拍照/录像，没有空间之眼就弹「XREAL Eye 未连接」）。
 * 眼镜菜单「设置 → 快捷键」里单击/长按/双击都设成「无」后不再弹框，按下/松开照样发（2026-11-22 实测）。
 *
 * 这个键不走安卓输入（眼镜那个 HID 键盘设备按了没有任何事件，2026-11-22 getevent 实测），
 * 而是眼镜固件通过 USB 网卡（eth0，眼镜 169.254.2.1）的 52999 端口往外推事件。连上就推，GlassDesk 只读不写：
 *   帧 = 0x27, 类型(1 字节), 长度(4 字节大端), 内容
 *   类型 0x2e：按下/松开（内容 int 小端：[0]=键号：快捷键 = 4，红色 X = 3（双击开菜单），+/− = 1、2，[1]=1 按下 / 2 松开）← 用这个
 *   类型 0x12：眼镜自己判的手势（[0]=1 单击 / 2 双击 / 3 长按，[1]=键号）；它的大框弹着时不发，不能用
 *   类型 0x8a：每 10 秒一次的温度之类；0x3d：2 字节，含义不明。都不管
 * GlassDesk 自己判：松开后 0.32 秒内没再按 = 单击，0.32 秒内又按 = 双击（第二下松开时触发），按住 0.7 秒 = 长按。
 */
final class GlassButton {
    private static final String TAG = "GlassDesk.Button";
    static final int SINGLE = 1, DOUBLE = 2, LONG = 3;
    static final int KEY_QUICK = 4;

    private static boolean started;

    private GlassButton() { }

    /**
     * 起一个常驻线程（整个进程只一个；ColorOS 会重建无障碍服务，所以每次都现取 GlassService.instance）：
     * 插着眼镜、眼镜模式开着时保持连接，拔了就断，插回来再连。
     */
    static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(GlassButton::loop, "glassdesk-xbutton");
        t.setDaemon(true);
        t.start();
    }

    private static boolean plugged() {
        GlassService s = GlassService.instance;
        return s != null && s.glassesPlugged();
    }

    private static void loop() {
        boolean warned = false;
        while (true) {
            if (!plugged()) { sleep(3000); continue; }
            Network net = glassesNet();
            if (net == null) {
                if (!warned) { Log.i(TAG, "没找到眼镜的 USB 网卡（169.254.2.x）"); warned = true; }
                sleep(3000);
                continue;
            }
            warned = false;
            try (Socket s = new Socket()) {
                net.bindSocket(s);                     // 不绑的话按默认网络（Wi-Fi）走，连不到眼镜
                s.connect(new InetSocketAddress("169.254.2.1", 52999), 2000);
                s.setSoTimeout(5000);
                Log.i(TAG, "已连上眼镜按键通道");
                read(new DataInputStream(s.getInputStream()));
            } catch (IOException e) {
                Log.i(TAG, "按键通道断开：" + e.getMessage());
            }
            sleep(2000);
        }
    }

    private static void read(DataInputStream in) throws IOException {
        byte[] body = new byte[256];
        while (true) {
            int magic;
            try { magic = in.readUnsignedByte(); }
            catch (SocketTimeoutException e) {         // 眼镜 10 秒一帧温度，5 秒没东西也正常：顺便看看还插着没
                if (!plugged()) return;
                continue;
            }
            if (magic != 0x27) continue;               // 不认识就一个字节一个字节往后找帧头
            int type = in.readUnsignedByte();
            int len = in.readInt();
            if (len < 0 || len > 4096) continue;
            if (len > body.length) body = new byte[len];
            in.readFully(body, 0, len);
            if (type == 0x2e && len >= 8) {            // 按下/松开：自己判单击/双击/长按
                int key = le(body, 0), state = le(body, 4);
                if (state == 1 || state == 2) main.post(() -> onRaw(key, state == 1));
            } else if (type == 0x12 && len >= 8) {     // 眼镜自己判的手势：它的「装空间之眼」大框弹着时就不发，只记日志
                Log.i(TAG, "眼镜判的手势 key=" + le(body, 4) + " gesture=" + le(body, 0));
            } else if (type != 0x8a) {
                Log.i(TAG, "眼镜帧 type=0x" + Integer.toHexString(type) + " len=" + len);
            }
        }
    }

    // ---------------- 自己判手势（主线程） ----------------
    //  眼镜判的单击/双击/长按（0x12）在它自己的「装空间之眼」大框弹着时一个都不发（2026-11-22 实测：
    //  大框弹着的十来秒里按了 6 下，按下/松开 6 对都到了，手势 0 个），所以只用按下/松开自己判。

    static final long DOUBLE_MS = 320, LONG_MS = 700;
    private static final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private static int curKey = -1;
    private static boolean down, secondPress, longFired;

    private static final Runnable singleFire = () -> fire(curKey, SINGLE);
    private static final Runnable longFire = () -> {
        longFired = true;
        secondPress = false;
        fire(curKey, LONG);
    };

    private static void onRaw(int key, boolean isDown) {
        if (isDown) {
            if (down) return;                          // 重复的按下
            down = true;
            if (key == curKey && main.hasCallbacks(singleFire)) {   // 上一下松开没多久又按：双击
                main.removeCallbacks(singleFire);
                secondPress = true;
            } else {
                main.removeCallbacks(singleFire);
                secondPress = false;
            }
            curKey = key;
            longFired = false;
            main.postDelayed(longFire, LONG_MS);
        } else {
            if (!down) return;
            down = false;
            main.removeCallbacks(longFire);
            if (longFired) { longFired = false; return; }
            if (secondPress) { secondPress = false; fire(key, DOUBLE); return; }
            main.postDelayed(singleFire, DOUBLE_MS);
        }
    }

    private static void fire(int key, int gesture) {
        GlassService svc = GlassService.instance;
        if (svc != null && svc.glassesPlugged()) svc.onGlassesButton(key, gesture);
    }

    /** 眼镜插上后多出两块 USB 网卡，按键在 169.254.2.x 那块（eth0）上 */
    private static Network glassesNet() {
        GlassService svc = GlassService.instance;
        if (svc == null) return null;
        ConnectivityManager cm = svc.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            for (LinkAddress la : lp.getLinkAddresses()) {
                String a = la.getAddress().getHostAddress();
                if (a != null && a.startsWith("169.254.2.")) return n;
            }
        }
        return null;
    }

    private static int le(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
