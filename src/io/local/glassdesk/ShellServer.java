package io.local.glassdesk;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;

/**
 * GlassDesk 的 shell 小服务：GlassDesk 通过本机 adb（AdbClient）以 shell 身份启动它
 *   CLASSPATH=<GlassDesk 的 apk> app_process /system/bin io.local.glassdesk.ShellServer <GlassDesk 的 uid>
 * 它做 shell 能做、普通 App 做不到的事：注入鼠标/触摸事件（指定屏）、建可以开别的 App 的虚拟屏、设虚拟屏的输入法策略、
 * 设某块屏的默认窗口模式。
 *
 * 和 GlassDesk 之间用 binder：启动后把自己的 binder 交给 GlassDesk 的 ServerBridge（ContentProvider.call，
 * 只认 shell 身份交来的），GlassDesk 回一个自己的 binder；GlassDesk 进程一没（linkToDeath），这里马上退出。
 * 每次调用都检查对方 uid = GlassDesk，别的 App 拿不到也用不了。
 * 插拔眼镜时 adb 服务重启会把它清掉——GlassDesk 发现 binder 死了，等端口回来再拉起一个。
 */
public final class ShellServer extends Binder {
    static final String TAG = "GlassDesk.Server";
    static final String DESCRIPTOR = "io.local.glassdesk.IShellServer";
    static final String AUTHORITY = "io.local.glassdesk.server";
    static final int PING = 1, INJECT = 2, CREATE_DISPLAY = 3, RESIZE_DISPLAY = 4, SET_SURFACE = 5, RELEASE_DISPLAY = 6,
            IME_POLICY = 7, INJECT_KEY = 8, DISPLAY_MODE = 9, SENSORS = 10;
    /** 陀螺仪转发：GlassDesk 交来的接收端收到的 transaction code */
    static final int SENSOR_EVENT = IBinder.FIRST_CALL_TRANSACTION;
    /** INJECT 的 kind */
    static final int KIND_MOUSE = 0, KIND_TOUCH = 1;

    private final int clientUid;
    private final SparseArray<VirtualDisplay> displays = new SparseArray<>();
    private Object inputManager;
    private Method injectMethod, setDisplayId;

    private ShellServer(int clientUid) {
        this.clientUid = clientUid;
        attachInterface(null, DESCRIPTOR);
    }

    public static void main(String[] args) {
        int uid = Integer.parseInt(args[0]);
        Looper.prepareMainLooper();
        ShellServer s = new ShellServer(uid);
        try {
            s.initInput();
        } catch (Throwable t) {
            Log.w(TAG, "input init failed " + t);
        }
        if (!s.handOver()) { Log.w(TAG, "GlassDesk 没收下 binder，退出"); System.exit(0); }
        Log.i(TAG, "running as uid " + android.os.Process.myUid() + " for client " + uid);
        Looper.loop();
    }

    /** 把 binder 交给 GlassDesk 的 ServerBridge；收下就盯着 GlassDesk，它没了这里也退出 */
    private boolean handOver() {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            IBinder token = new Binder();
            Method get = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
            Object holder = get.invoke(am, AUTHORITY, 0, token, "glassdesk-server");
            if (holder == null) return false;
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle extras = new Bundle();
            extras.putBinder("binder", this);
            AttributionSource src = new AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build();
            Method call = provider.getClass().getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class);
            Bundle reply = (Bundle) call.invoke(provider, src, AUTHORITY, "sendBinder", null, extras);
            try {
                am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                        .invoke(am, AUTHORITY, token, 0);
            } catch (Throwable ignored) { }
            if (reply == null || !reply.getBoolean("accepted")) return false;
            IBinder client = reply.getBinder("client");
            if (client == null) return false;
            client.linkToDeath(() -> { Log.i(TAG, "GlassDesk 没了，退出"); System.exit(0); }, 0);
            // 兜底：死亡通知偶尔收不到（2026-11-16 发现手机上挂着 3 个旧小服务，还占着一块 3456x1944 的虚拟屏），
            // 每 5 秒 ping 一次 GlassDesk，不通就退出（虚拟屏、陀螺仪都跟着释放）
            Thread watch = new Thread(() -> {
                while (true) {
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    if (!client.pingBinder()) { Log.i(TAG, "GlassDesk ping 不通，退出"); System.exit(0); }
                }
            }, "glassdesk-clientwatch");
            watch.setDaemon(true);
            watch.start();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "hand over failed", t);
            return false;
        }
    }

    // ---------------- 注入 ----------------

    private void initInput() throws Exception {
        try {
            Class<?> g = Class.forName("android.hardware.input.InputManagerGlobal");
            inputManager = g.getMethod("getInstance").invoke(null);
        } catch (ClassNotFoundException e) {
            inputManager = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
        }
        injectMethod = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
    }

    private boolean inject(int displayId, int kind, int action, float x, float y, int buttons, float vscroll, float hscroll,
                           long downTime) {
        if (injectMethod == null) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = kind == KIND_MOUSE ? MotionEvent.TOOL_TYPE_MOUSE : MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_HOVER_MOVE ? 0f : 1f;
        pc.size = 1f;
        if (vscroll != 0) pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        if (hscroll != 0) pc.setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
        int source = kind == KIND_MOUSE ? InputDevice.SOURCE_MOUSE : InputDevice.SOURCE_TOUCHSCREEN;
        MotionEvent e = MotionEvent.obtain(downTime == 0 ? now : downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, buttons, 1f, 1f, 0, 0, source, 0);
        if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            // 鼠标点击 = DOWN、BUTTON_PRESS、BUTTON_RELEASE、UP 四个事件，后两个要带上是哪个键（隐藏接口）
            try { MotionEvent.class.getMethod("setActionButton", int.class).invoke(e, MotionEvent.BUTTON_PRIMARY); }
            catch (Throwable ignored) { }
        }
        try {
            setDisplayId.invoke(e, displayId);
            return (boolean) injectMethod.invoke(inputManager, e, 0);   // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (Throwable t) {
            Log.w(TAG, "inject failed " + t);
            return false;
        } finally {
            e.recycle();
        }
    }

    private boolean injectKey(int displayId, int keyCode) {
        if (injectMethod == null) return false;
        long now = SystemClock.uptimeMillis();
        boolean ok = true;
        for (int action : new int[]{android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
            android.view.KeyEvent k = new android.view.KeyEvent(now, now, action, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
            try {
                android.view.KeyEvent.class.getMethod("setDisplayId", int.class).invoke(k, displayId);
                ok &= (boolean) injectMethod.invoke(inputManager, k, 0);
            } catch (Throwable t) {
                Log.w(TAG, "key inject failed " + t);
                return false;
            }
        }
        return ok;
    }

    // ---------------- 虚拟屏 ----------------
    //  和 scrcpy 的 --new-display 一样的标志：公开 + 只放自己的内容 + 能触摸 + 受信任（能开别的 App、显示输入法）。
    //  不加 DESTROY_CONTENT_ON_REMOVAL：窗口关掉时上面的 App 回到手机，不被关掉。

    static final int FLAG_PUBLIC = 1, FLAG_OWN_CONTENT_ONLY = 1 << 3, FLAG_SUPPORTS_TOUCH = 1 << 6,
            FLAG_ROTATES_WITH_CONTENT = 1 << 7, FLAG_TRUSTED = 1 << 10, FLAG_OWN_DISPLAY_GROUP = 1 << 11,
            FLAG_ALWAYS_UNLOCKED = 1 << 12, FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13, FLAG_OWN_FOCUS = 1 << 14;

    // ---------------- 陀螺仪转发 ----------------
    //  ColorOS 在一个 App 的界面切到最前面时（启动、回到前台），会把这个 App（按 uid）的传感器掐掉约 6 秒
    //  （SensorServiceExtImpl.notifyApplicationLaunchStage → setSensorInterceptStats，2026-11-16 抓到）。
    //  GlassDesk 每次回眼镜桌面、开眼镜窗口都是「切到自己的界面」，光标就失灵 6 秒。
    //  shell 身份不受这个影响：这里替 GlassDesk 读陀螺仪和重力，原样转发过去（oneway binder，200Hz）。

    private android.hardware.SensorManager sensorManager;
    private android.os.HandlerThread sensorThread;
    private volatile IBinder sensorSink;

    private final android.hardware.SensorEventListener relay = new android.hardware.SensorEventListener() {
        @Override public void onSensorChanged(android.hardware.SensorEvent ev) {
            IBinder sink = sensorSink;
            if (sink == null) return;
            Parcel p = Parcel.obtain();
            try {
                p.writeInt(ev.sensor.getType());
                p.writeLong(ev.timestamp);
                p.writeFloat(ev.values[0]);
                p.writeFloat(ev.values[1]);
                p.writeFloat(ev.values[2]);
                sink.transact(SENSOR_EVENT, p, null, IBinder.FLAG_ONEWAY);
            } catch (Exception e) {
                sensorSink = null;                       // GlassDesk 那头没了：陀螺仪也关掉，别空转耗电
                try { sensorManager.unregisterListener(this); } catch (Throwable ignored) { }
            } finally {
                p.recycle();
            }
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) { }
    };

    /** SystemSensorManager 要的 context：包名、ApplicationInfo、设备 id 这几样 */
    private static final class SensorContext extends ContextWrapper {
        SensorContext() { super(null); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public String getAttributionTag() { return null; }
        @Override public int getDeviceId() { return 0; }
        @Override public Context getApplicationContext() { return this; }
        @Override public Object getSystemService(String name) { return null; }
        // ColorOS 的 SystemSensorManagerExtImpl 每个事件都要看一眼 getResources()（小窗模式拦方向传感器），给系统的
        @Override public android.content.res.Resources getResources() { return android.content.res.Resources.getSystem(); }
        @Override public ClassLoader getClassLoader() { return ShellServer.class.getClassLoader(); }
        @Override public int checkSelfPermission(String permission) { return android.content.pm.PackageManager.PERMISSION_GRANTED; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build();
        }
        @Override public android.content.pm.ApplicationInfo getApplicationInfo() {
            android.content.pm.ApplicationInfo ai = new android.content.pm.ApplicationInfo();
            ai.packageName = "com.android.shell";
            ai.uid = android.os.Process.myUid();
            ai.targetSdkVersion = 35;
            return ai;
        }
    }

    private boolean startSensors(IBinder sink, int gyroUs) {
        stopSensors();
        try {
            if (sensorManager == null) {
                sensorThread = new android.os.HandlerThread("glassdesk-sensors");
                sensorThread.start();
                java.lang.reflect.Constructor<?> c = Class.forName("android.hardware.SystemSensorManager")
                        .getDeclaredConstructor(Context.class, Looper.class);
                c.setAccessible(true);
                sensorManager = (android.hardware.SensorManager) c.newInstance(new SensorContext(), sensorThread.getLooper());
            }
            android.hardware.Sensor g = sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
            android.hardware.Sensor gr = sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY);
            if (g == null) return false;
            sensorSink = sink;
            android.os.Handler hh = new android.os.Handler(sensorThread.getLooper());
            boolean ok = sensorManager.registerListener(relay, g, gyroUs, hh);
            if (gr != null) sensorManager.registerListener(relay, gr, android.hardware.SensorManager.SENSOR_DELAY_UI, hh);
            Log.i(TAG, "sensor relay " + (ok ? "on" : "failed") + " " + gyroUs + "us");
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "sensor relay failed", t);
            sensorSink = null;
            return false;
        }
    }

    private void stopSensors() {
        sensorSink = null;
        if (sensorManager != null) {
            try { sensorManager.unregisterListener(relay); } catch (Throwable ignored) { }
        }
    }

    /** DisplayManagerGlobal 只用 context 取包名 */
    private static final class ShellContext extends ContextWrapper {
        ShellContext() { super(null); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
    }

    private int createDisplay(String name, int w, int h, int dpi, Surface surface) {
        try {
            // 不要 OWN_DISPLAY_GROUP（和只在它上面才有效的 ALWAYS_UNLOCKED）：自成一组就有自己的息屏计时，
            // 注入的点击不算「有人在用」，到了系统息屏时间（30 秒）这块屏就被关掉，窗口整块变黑
            // （2026-11-16 抓到：建屏后正好 30 秒 DisplayPowerState[display=虚拟屏] → OFF）。
            // 跟手机一组：手机在眼镜模式里一直亮着（黑屏层 KEEP_SCREEN_ON），这块屏就一直开着；手机锁了它也跟着关。
            int flags = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_ROTATES_WITH_CONTENT | FLAG_TRUSTED
                    | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS;
            VirtualDisplayConfig cfg = new VirtualDisplayConfig.Builder(name, w, h, dpi).setFlags(flags).setSurface(surface).build();
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = g.getMethod("getInstance").invoke(null);
            Method m = g.getMethod("createVirtualDisplay", Context.class, android.media.projection.MediaProjection.class,
                    VirtualDisplayConfig.class, VirtualDisplay.Callback.class, java.util.concurrent.Executor.class);
            VirtualDisplay vd = (VirtualDisplay) m.invoke(dmg, new ShellContext(), null, cfg, null, null);
            if (vd == null || vd.getDisplay() == null) return -1;
            int id = vd.getDisplay().getDisplayId();
            displays.put(id, vd);
            Log.i(TAG, "virtual display " + id + " " + w + "x" + h + "@" + dpi);
            return id;
        } catch (Throwable t) {
            Log.e(TAG, "create display failed", t);
            return -1;
        }
    }

    /**
     * 某块屏的默认窗口模式（1 = 全屏，5 = 小窗，0 = 交还系统默认）。系统按屏记住（display_settings）。
     * 眼镜屏设成全屏：SystemUI 只给「小窗」和「默认小窗的屏上的任务」画标题栏（CaptionWindowDecorViewModel
     * .shouldShowWindowDecor，2026-11-15 反编译看过），全屏 App 顶上那条灰条就没了。
     */
    /** @return 改之前的模式（0..6；读不到时 99），失败 -1 */
    private int setDisplayMode(int displayId, int mode) {
        try {
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            int prev = 99;
            try { prev = (int) wm.getClass().getMethod("getWindowingMode", int.class).invoke(wm, displayId); } catch (Throwable ignored) { }
            wm.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wm, displayId, mode);
            Log.i(TAG, "display " + displayId + " windowing mode " + prev + " → " + mode);
            return prev;
        } catch (Throwable t) {
            Log.w(TAG, "display mode failed " + t + (t.getCause() != null ? " / " + t.getCause() : ""));
            return -1;
        }
    }

    private boolean setImePolicy(int displayId, int policy) {
        try {
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, policy);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ime policy failed " + t);
            return false;
        }
    }

    // ---------------- binder ----------------

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) {
            try { return super.onTransact(code, data, reply, flags); } catch (Exception e) { return false; }
        }
        if (Binder.getCallingUid() != clientUid) { Log.w(TAG, "拒绝 uid " + Binder.getCallingUid()); return false; }
        data.enforceInterface(DESCRIPTOR);
        switch (code) {
            case PING:
                reply.writeNoException();
                reply.writeInt(1);
                return true;
            case INJECT: {
                int display = data.readInt(), kind = data.readInt(), action = data.readInt();
                float x = data.readFloat(), y = data.readFloat();
                int buttons = data.readInt();
                float vs = data.readFloat(), hs = data.readFloat();
                long down = data.readLong();
                boolean ok = inject(display, kind, action, x, y, buttons, vs, hs, down);
                if (reply != null) { reply.writeNoException(); reply.writeInt(ok ? 1 : 0); }
                return true;
            }
            case CREATE_DISPLAY: {
                String name = data.readString();
                int w = data.readInt(), h = data.readInt(), dpi = data.readInt();
                Surface s = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                int id = createDisplay(name, w, h, dpi, s);
                if (id >= 0) {
                    // ColorOS 开着「外接屏强制桌面模式」，受信任的公开虚拟屏也被当成桌面：App 开上来是小窗，
                    // 还会套用它记着的旧小窗位置（实测微信缩在右下角）→ 设成全屏
                    setDisplayMode(id, 1);
                    setImePolicy(id, 0);                         // 0 = DISPLAY_IME_POLICY_LOCAL：键盘画在这块屏上
                }
                reply.writeNoException();
                reply.writeInt(id);
                return true;
            }
            case RESIZE_DISPLAY: {
                int id = data.readInt(), w = data.readInt(), h = data.readInt(), dpi = data.readInt();
                VirtualDisplay vd = displays.get(id);
                if (vd != null) vd.resize(w, h, dpi);
                reply.writeNoException();
                reply.writeInt(vd != null ? 1 : 0);
                return true;
            }
            case SET_SURFACE: {
                int id = data.readInt();
                Surface s = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                VirtualDisplay vd = displays.get(id);
                if (vd != null) vd.setSurface(s);
                reply.writeNoException();
                reply.writeInt(vd != null ? 1 : 0);
                return true;
            }
            case RELEASE_DISPLAY: {
                int id = data.readInt();
                VirtualDisplay vd = displays.get(id);
                if (vd != null) { vd.release(); displays.remove(id); }
                reply.writeNoException();
                reply.writeInt(vd != null ? 1 : 0);
                return true;
            }
            case INJECT_KEY: {
                int display = data.readInt(), key = data.readInt();
                boolean ok = injectKey(display, key);
                if (reply != null) { reply.writeNoException(); reply.writeInt(ok ? 1 : 0); }
                return true;
            }
            case DISPLAY_MODE: {
                int id = data.readInt(), mode = data.readInt();
                int prev = setDisplayMode(id, mode);
                reply.writeNoException();
                reply.writeInt(prev);
                return true;
            }
            case SENSORS: {
                IBinder sink = data.readInt() != 0 ? data.readStrongBinder() : null;
                int us = data.readInt();
                boolean ok;
                if (sink != null) ok = startSensors(sink, us);
                else { stopSensors(); ok = true; }
                reply.writeNoException();
                reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case IME_POLICY: {
                int id = data.readInt(), policy = data.readInt();
                boolean ok = setImePolicy(id, policy);
                reply.writeNoException();
                reply.writeInt(ok ? 1 : 0);
                return true;
            }
        }
        return false;
    }
}
