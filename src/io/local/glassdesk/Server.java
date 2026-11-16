package io.local.glassdesk;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.Surface;

/**
 * GlassDesk 这边的 shell 小服务客户端：按需拉起（经本机 adb），断了（插拔眼镜时 adb 服务重启）自动重拉。
 * 拉不起来时各功能都有退路：注入回到无障碍手势，微信回到映射。
 */
final class Server {
    static final String TAG = "GlassDesk.Server";
    /** 交给小服务的「GlassDesk 还活着」凭证：这个进程一没，小服务就退出 */
    static final Binder CLIENT_TOKEN = new Binder();

    private static volatile IBinder binder;
    private static volatile Runnable onDeath;
    private static final Object lock = new Object();
    private static volatile boolean spawning;

    private Server() {}

    static boolean alive() { IBinder b = binder; return b != null && b.isBinderAlive(); }

    /** 小服务连上来时（ServerBridge 调）：已经有一个活的就不要第二个 */
    static boolean accept(IBinder b) {
        if (b == null) return false;
        synchronized (lock) {
            if (alive()) return false;
            try {
                b.linkToDeath(() -> {
                    Log.i(TAG, "小服务没了（多半是插拔眼镜时 adb 服务重启）");
                    binder = null;
                    Runnable r = onDeath;
                    if (r != null) r.run();
                }, 0);
            } catch (Exception e) {
                return false;
            }
            binder = b;
            lock.notifyAll();
        }
        Log.i(TAG, "小服务已连上");
        return true;
    }

    static void setOnDeath(Runnable r) { onDeath = r; }

    /**
     * 确保小服务在跑；不在就经本机 adb 拉起，最多等 waitMs。不要在主线程调用。
     * 命令是这里拼的固定格式（apk 路径只允许路径字符），不经过 Shell 的白名单。
     */
    static boolean ensure(Context c, long waitMs) {
        if (alive()) return true;
        if (!Shell.ready()) return false;
        synchronized (lock) {
            if (alive()) return true;
            if (!spawning) {
                String apk = c.getApplicationInfo().sourceDir;
                if (apk == null || !apk.matches("[A-Za-z0-9/._=~+-]+")) { Log.w(TAG, "apk 路径不认识 " + apk); return false; }
                int uid = android.os.Process.myUid();
                spawning = true;
                String cmd = "CLASSPATH=" + apk + " setsid app_process /system/bin io.local.glassdesk.ShellServer " + uid
                        + " </dev/null >/dev/null 2>&1 & sleep 1";
                new Thread(() -> {
                    String out = AdbClient.run(c, cmd, 0);
                    Log.i(TAG, "spawn → " + (out == null ? "adb 失败" : "「" + out.trim() + "」"));
                    spawning = false;
                }, "glassdesk-spawn").start();
                Log.i(TAG, "拉起小服务");
            }
            long end = System.currentTimeMillis() + waitMs;
            while (!alive() && System.currentTimeMillis() < end) {
                try { lock.wait(Math.max(1, end - System.currentTimeMillis())); } catch (InterruptedException e) { return false; }
            }
        }
        return alive();
    }

    // ---------------- 调用 ----------------

    private static Parcel begin() {
        Parcel d = Parcel.obtain();
        d.writeInterfaceToken(ShellServer.DESCRIPTOR);
        return d;
    }

    private static int callInt(int code, Parcel data, boolean oneway) {
        IBinder b = binder;
        if (b == null) { data.recycle(); return -1; }
        Parcel r = oneway ? null : Parcel.obtain();
        try {
            if (!b.transact(code, data, r, oneway ? IBinder.FLAG_ONEWAY : 0)) return -1;
            if (r == null) return 1;
            r.readException();
            return r.readInt();
        } catch (Exception e) {
            Log.w(TAG, "call " + code + " failed " + e);
            return -1;
        } finally {
            data.recycle();
            if (r != null) r.recycle();
        }
    }

    /** 注入一个事件（oneway，不等结果，光标移动这种高频的不卡主线程） */
    static boolean inject(int displayId, int kind, int action, float x, float y, int buttons, float vscroll, float hscroll, long downTime) {
        if (!alive()) return false;
        Parcel d = begin();
        d.writeInt(displayId);
        d.writeInt(kind);
        d.writeInt(action);
        d.writeFloat(x);
        d.writeFloat(y);
        d.writeInt(buttons);
        d.writeFloat(vscroll);
        d.writeFloat(hscroll);
        d.writeLong(downTime);
        return callInt(ShellServer.INJECT, d, true) > 0;
    }

    /** 建一块能开别的 App 的虚拟屏，返回 displayId（失败 -1） */
    static int createDisplay(String name, int w, int h, int dpi, Surface s) {
        if (!alive()) return -1;
        Parcel d = begin();
        d.writeString(name);
        d.writeInt(w);
        d.writeInt(h);
        d.writeInt(dpi);
        if (s != null) { d.writeInt(1); s.writeToParcel(d, 0); } else d.writeInt(0);
        return callInt(ShellServer.CREATE_DISPLAY, d, false);
    }

    static boolean resizeDisplay(int id, int w, int h, int dpi) {
        Parcel d = begin();
        d.writeInt(id);
        d.writeInt(w);
        d.writeInt(h);
        d.writeInt(dpi);
        return callInt(ShellServer.RESIZE_DISPLAY, d, false) > 0;
    }

    static boolean setSurface(int id, Surface s) {
        Parcel d = begin();
        d.writeInt(id);
        if (s != null) { d.writeInt(1); s.writeToParcel(d, 0); } else d.writeInt(0);
        return callInt(ShellServer.SET_SURFACE, d, false) > 0;
    }

    static boolean releaseDisplay(int id) {
        Parcel d = begin();
        d.writeInt(id);
        return callInt(ShellServer.RELEASE_DISPLAY, d, false) > 0;
    }

    static boolean key(int displayId, int keyCode) {
        if (!alive()) return false;
        Parcel d = begin();
        d.writeInt(displayId);
        d.writeInt(keyCode);
        return callInt(ShellServer.INJECT_KEY, d, true) > 0;
    }

    /**
     * 某块屏的默认窗口模式：1 = 全屏（眼镜屏用这个，全屏 App 就没有系统标题栏），0 = 交还系统默认。
     * @return 改之前的模式（99 = 读不到），失败 -1
     */
    static int setDisplayMode(int displayId, int mode) {
        if (!alive()) return -1;
        Parcel d = begin();
        d.writeInt(displayId);
        d.writeInt(mode);
        return callInt(ShellServer.DISPLAY_MODE, d, false);
    }

    /** 让小服务替我们读陀螺仪+重力，转发到 sink（null = 停）。不要在主线程调用。 */
    static boolean sensors(IBinder sink, int gyroUs) {
        if (!alive()) return false;
        Parcel d = begin();
        d.writeInt(sink != null ? 1 : 0);
        if (sink != null) d.writeStrongBinder(sink);
        d.writeInt(gyroUs);
        return callInt(ShellServer.SENSORS, d, false) == 1;
    }

    static boolean ping() { return callInt(ShellServer.PING, begin(), false) == 1; }
}
