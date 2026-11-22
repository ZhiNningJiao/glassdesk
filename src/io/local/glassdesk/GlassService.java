package io.local.glassdesk;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 眼镜桌面的核心（无障碍服务，开机自启、系统负责保活）：
 *  1. 认眼镜：外接演示屏 + USB 上有 XREAL(vendor 13080)
 *  2. 插上且已解锁 → 手机屏全黑遮罩（保持唤醒，否则眼镜跟着息屏）→ 重新打开上次在眼镜上用过的 App
 *  3. 眼镜上的每个 App 窗口都弄成「干净的全屏」（见 ensureFullscreen）——这是防「拔出后卡尺寸」的关键
 *  4. 拔出 → 撤遮罩，手机回桌面；万一有没弄成全屏的，发通知提醒去多任务划掉
 *  5. 常驻通知里有「退出眼镜模式」，出问题时手机上有明确的退路
 *
 * 拔眼镜卡尺寸的规律（2026-11-13 在 ColorOS 16.0.9 上用 tools/glasses-sim.sh 实测）：
 *  - 眼镜上是小窗（freeform）的任务，挪回手机后变成全屏模式但尺寸不清，卡在眼镜上的尺寸；
 *  - 从手机挪到眼镜上的已有任务，会变成「全屏模式 + 旧的小窗尺寸」，拔出后同样卡；
 *  - 点标题栏中间的最大化键进入全屏时，系统会清掉这个尺寸，之后怎么插拔都正常；
 *  - 普通 App 改不了别人任务的窗口模式（setLaunchWindowingMode 是禁用的隐藏接口），只能点这个键。
 */
public class GlassService extends AccessibilityService implements DisplayManager.DisplayListener {
    static final String TAG = "GlassDesk";
    static final int XREAL_VENDOR = 13080;
    static final String ACTION_DUMP = "io.local.glassdesk.DUMP";
    static final String ACTION_RESTORE = "io.local.glassdesk.RESTORE";
    static final String ACTION_BLACK = "io.local.glassdesk.BLACK";
    static final String ACTION_POINTER = "io.local.glassdesk.POINTER";   // 调试：--ei x --ei y
    static final String ACTION_LAUNCHER = "io.local.glassdesk.LAUNCHER";
    static final String ACTION_EXIT = "io.local.glassdesk.EXIT";         // 通知里的「退出眼镜模式」
    static final String ACTION_RECENTS = "io.local.glassdesk.RECENTS";   // 通知里的「打开多任务」
    /** 调试：把任意外接演示屏当眼镜（配合 tools/glasses-sim.sh vplug），不盖黑屏。--ez on true|false */
    static final String ACTION_SIM = "io.local.glassdesk.SIM";
    /** 调试：映射某个 App。--es pkg com.tencent.mm */
    static final String ACTION_MIRROR = "io.local.glassdesk.MIRROR";
    /** 调试：挪映射工具条。--ei x --ei y（左上角为原点，手机像素） */
    static final String ACTION_BAR = "io.local.glassdesk.BAR";
    /** 调试：经增强模式跑一条白名单命令，输出写日志。--es cmd "am stack list" */
    static final String ACTION_SHELLTEST = "io.local.glassdesk.SHELLTEST";
    /** 调试：增强模式立即修手机上所有卡尺寸的任务（不限包名） */
    static final String ACTION_REPAIR = "io.local.glassdesk.REPAIR";
    /** 调试：第一次连本机 adb（先撤黑屏，不然系统的「允许 USB 调试」框会被黑屏挡住） */
    static final String ACTION_ADBTRUST = "io.local.glassdesk.ADBTRUST";
    /** 调试：等同在眼镜上点开某个 App（映射类的走映射）。--es pkg com.taobao.taobao */
    static final String ACTION_OPEN = "io.local.glassdesk.OPEN";
    /** 调试：从眼镜的窗口记录里拿掉某个 App（测试时开过、你没用过的）。--es pkg com.taobao.taobao */
    static final String ACTION_FORGET = "io.local.glassdesk.FORGET";
    /** 调试：手机停在桌面时立刻读一次桌面布局（只读，不点） */
    static final String ACTION_HOMESYNC = "io.local.glassdesk.HOMESYNC";
    /** 调试：拉起 shell 小服务，ping，建一块测试虚拟屏再释放 */
    static final String ACTION_SERVERTEST = "io.local.glassdesk.SERVERTEST";
    /** 调试：经小服务往眼镜注入一个鼠标事件。--ei action 8(滚轮)/7(悬停) --ef x --ef y --ef vs --ef hs */
    static final String ACTION_INJECT = "io.local.glassdesk.INJECT";
    /** tools/enhance.sh 跑完后发：马上重新查一次本机 adb 端口 */
    static final String ACTION_ADBCHECK = "io.local.glassdesk.ADBCHECK";
    /** 映射通知里的「结束映射」 */
    static final String ACTION_MIRROR_STOP = "io.local.glassdesk.MIRROR_STOP";
    /** 调试/撤销：眼镜屏默认窗口模式 --ei mode 1（全屏，没标题栏）/ 0（交还系统默认，标题栏回来） */
    static final String ACTION_DISPMODE = "io.local.glassdesk.DISPMODE";
    static final String CHANNEL = "glasses";
    static final int NOTIF_MODE = 1, NOTIF_STUCK = 2, NOTIF_A11Y_OFF = 5;

    static volatile GlassService instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    private DisplayManager dm;
    private volatile int glassesId = -1;
    private boolean pendingUnlock = false;
    private boolean restoring = false;
    private View black;
    private WindowManager blackWm;
    String lastEvent = "服务已启动";

    /** 正在被 ensureFullscreen 处理的窗口 id */
    private final Set<Integer> fsInFlight = new HashSet<>();
    /**
     * 已经确认是干净全屏（或点了 3 次放弃）的窗口 id → 当时的窗口尺寸。
     * 没进这里、或尺寸变了（用户点了还原、拖了窗口）的窗口，每次露出来都会再处理。
     */
    private final Map<Integer, Rect> fsDone = new HashMap<>();
    /** 眼镜上「不是干净全屏」的 App：拔出时它们会卡尺寸，要提醒 */
    private final Set<String> atRisk = new java.util.LinkedHashSet<>();
    /** 这次插入期间在眼镜上出现过的 App：拔出后增强模式只修它们，不碰你自己在手机上开的小窗 */
    private final Set<String> glassesPkgs = new java.util.LinkedHashSet<>();
    /**
     * 这次插入，眼镜屏的默认窗口模式已经由小服务设成全屏：全屏 App 不再有系统画的灰色标题栏
     * （←、—、□、✕ 那条），判断「干净全屏」改用 shell 看任务本身，不再看标题栏宽度。
     */
    private volatile boolean glassesFs;
    /** 查任务的 shell 调用排队在这一个后台线程上 */
    private final java.util.concurrent.ExecutorService fsExec = java.util.concurrent.Executors.newSingleThreadExecutor();

    private final Runnable snapshotTask = this::snapshot;
    private final Runnable riskCheck = this::updateRisk;

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(a)) {
                expireParkedMirror();
            } else if (ACTION_MIRROR_STOP.equals(a)) {
                Log.i(TAG, "映射通知里点了结束映射");
                stopMirrorAll();
            } else if (Intent.ACTION_USER_PRESENT.equals(a)) {
                expireParkedMirror();
                if (pendingUnlock && glassesId != -1) {
                    pendingUnlock = false;
                    h.postDelayed(() -> enterGlassesMode(glassesId), 700);
                }
            } else if (ACTION_DUMP.equals(a)) {
                dumpGlasses();
            } else if (ACTION_RESTORE.equals(a)) {
                if (glassesId != -1) restore(glassesId);
            } else if (ACTION_BLACK.equals(a)) {
                toggleBlackout();
            } else if ("io.local.glassdesk.DEBUG_DRAG".equals(a)) {
                if (touchpad != null) touchpad.debugDrag(i.getBooleanExtra("single", false));
            } else if (ACTION_LAUNCHER.equals(a)) {
                if (touchpad != null) touchpad.goGlassesHome(); else openLauncherOn(null);
            } else if (ACTION_SIM.equals(a)) {
                prefs().edit().putBoolean("sim_glasses", i.getBooleanExtra("on", false)).apply();
                lastEvent = "模拟眼镜 " + (simGlasses() ? "开" : "关");
                logEvent(lastEvent);
                if (simGlasses()) scan();
            } else if (ACTION_ADBTRUST.equals(a)) {
                if (blackoutOn()) setBlackoutByUser(false);
                new Thread(() -> Log.i(TAG, "adb trust → " + Shell.trustAdb()), "glassdesk-trust").start();
            } else if (ACTION_INJECT.equals(a)) {
                int d = i.getIntExtra("display", glassesId);
                boolean ok = Server.inject(d, ShellServer.KIND_MOUSE, i.getIntExtra("action", MotionEvent.ACTION_SCROLL),
                        i.getFloatExtra("x", 960), i.getFloatExtra("y", 540), 0, i.getFloatExtra("vs", 0), i.getFloatExtra("hs", 0), 0);
                Log.i(TAG, "inject → " + ok + " on " + d);
            } else if (ACTION_SERVERTEST.equals(a)) {
                new Thread(() -> {
                    long t0 = System.currentTimeMillis();
                    boolean up = Server.ensure(GlassService.this, 8000);
                    long t1 = System.currentTimeMillis();
                    boolean ping = up && Server.ping();
                    android.media.ImageReader ir = android.media.ImageReader.newInstance(400, 800, android.graphics.PixelFormat.RGBA_8888, 2);
                    int id = up ? Server.createDisplay("GlassDeskTest", 400, 800, 200, ir.getSurface()) : -1;
                    // 建完别马上释放：ColorOS 的 SystemUI 会异步往新屏上加返回手势视图，屏没了它会崩（2026-11-14 踩过）
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) { }
                    boolean rel = id >= 0 && Server.releaseDisplay(id);
                    ir.close();
                    logEvent("servertest up=" + up + " (" + (t1 - t0) + "ms) ping=" + ping + " display=" + id + " released=" + rel);
                }, "glassdesk-servertest").start();
            } else if (ACTION_DISPMODE.equals(a)) {
                int g = glassesId, m = i.getIntExtra("mode", 1);
                if (g != -1 && m == 1) { glassesFs = false; fsExec.execute(GlassService.this::applyGlassesFs); }
                else if (g != -1) fsExec.execute(() -> {
                    boolean ok = Server.setDisplayMode(g, m) >= 0;
                    h.post(() -> { if (ok && g == glassesId) glassesFs = false; logEvent("眼镜屏默认窗口模式 → " + m + (ok ? "" : " 失败")); });
                });
            } else if (ACTION_HOMESYNC.equals(a)) {
                if (folders != null) folders.syncLayoutNow();
            } else if (ACTION_FORGET.equals(a)) {
                String pkg = i.getStringExtra("pkg");
                if (pkg != null) { forgetApp(pkg); Log.i(TAG, "session 拿掉 " + pkg + " → " + prefs().getString("session", "")); }
            } else if (ACTION_OPEN.equals(a)) {
                String pkg = i.getStringExtra("pkg");
                if (pkg != null) bringToFront(pkg);
            } else if (ACTION_ADBCHECK.equals(a)) {
                h.removeCallbacks(adbWatch);
                h.post(adbWatch);
            } else if (ACTION_REPAIR.equals(a)) {
                repairAfterUnplug(null);
            } else if (ACTION_SHELLTEST.equals(a)) {
                String cmd = i.getStringExtra("cmd");
                new Thread(() -> {
                    String out = Shell.run(cmd);
                    Log.i(TAG, "shelltest [" + Shell.status() + "] " + cmd + " → "
                            + (out == null ? "null" : out.length() > 300 ? out.substring(0, 300) + "…" : out));
                }, "glassdesk-shelltest").start();
            } else if (ACTION_BAR.equals(a)) {
                moveMirrorBar(i.getIntExtra("x", 0), i.getIntExtra("y", 0));
            } else if (ACTION_MIRROR.equals(a)) {
                // 调试：--ez window true = 放进眼镜的 App 窗口（虚拟屏）试试，不管它在不在窗口名单里
                if (i.getBooleanExtra("window", false) && i.getStringExtra("pkg") != null) openInWindow(i.getStringExtra("pkg"), null);
                else openMirrored(i.getStringExtra("pkg"), null);
            } else if (ACTION_EXIT.equals(a)) {
                exitGlassesMode();
            } else if (ACTION_RECENTS.equals(a)) {
                getSystemService(android.app.NotificationManager.class).cancel(NOTIF_STUCK);
                performGlobalAction(GLOBAL_ACTION_RECENTS);
            } else if ("io.local.glassdesk.BACK".equals(a)) {
                if (touchpad != null) touchpad.back();
            } else if ("io.local.glassdesk.GYROSTAT".equals(a)) {
                if (touchpad != null) Log.i(TAG, touchpad.gyroStats());
            } else if ("io.local.glassdesk.CLICK".equals(a)) {
                if (touchpad != null) touchpad.debugClick(i.getIntExtra("x", 960), i.getIntExtra("y", 540), i.getIntExtra("ms", 80));
            } else if ("io.local.glassdesk.WORK".equals(a)) {
                setWorkMode(i.getBooleanExtra("on", !workMode()));
            } else if (ACTION_POINTER.equals(a)) {
                if (touchpad != null) touchpad.moveTo(i.getIntExtra("x", 960), i.getIntExtra("y", 540));
            }
        }
    };

    /** 调试指令走的接收器：和 rx 同一套处理，注册时要求发送方持有 DUMP 权限 */
    private final BroadcastReceiver rxDebug = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { rx.onReceive(c, i); }
    };

    // ---------------- 生命周期 ----------------

    private boolean registered = false;
    FolderSync folders;
    Notifs notifs;

    void onNotifsChanged() { if (touchpad != null) touchpad.updatePill(); }

    /** 在眼镜上打开 GlassDesk 启动器，并切到某个栏（比如「通知」） */
    void openLauncherOn(String category) {
        if (glassesId == -1) return;
        if (category != null) prefs().edit().putString("launcher_cat", category).apply();
        try {
            Intent i = new Intent(this, LauncherActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(glassesId);
            // 不用 setLaunchBounds：ColorOS 拔眼镜把窗口挪回手机时不清这个尺寸，App 会卡在 1920x1080 横屏（微信踩过）。靠无障碍点「最大化」铺满。
            startActivity(i, o.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "launcher failed " + e);
        }
    }

    private long lastTakeover = 0;

    /** 眼镜上露出系统那个空荡荡的副屏桌面（窗口都关了/最小化了）→ 换成 GlassDesk 桌面 */
    private void maybeTakeOverHome(AccessibilityEvent e) {
        if (glassesId == -1 || pendingUnlock || restoring || exited()) return;
        CharSequence cls = e.getClassName();
        if (cls == null || !cls.toString().contains("SecondaryDisplayLauncher")) return;
        long now = System.currentTimeMillis();
        if (now - lastTakeover < 1500) return;
        lastTakeover = now;
        // 只有系统空桌面「确实还在最上面」才接管（关窗口/切任务时它会闪一下，不能误顶）
        h.postDelayed(() -> { if (isTopApp("com.android.launcher")) openLauncherOn(null); }, 600);
    }

    /** 把某个 App 调到眼镜最前面（多任务卡片、任务栏用） */
    void bringToFront(String pkg) {
        if (glassesId == -1) return;
        if (isMirrorApp(pkg)) { openMirrored(pkg, null); return; }
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) launchOnGlasses(i.getComponent());
    }

    /**
     * 在眼镜上打开一个 App（眼镜桌面、任务栏、多任务、恢复都走这里）。
     * 增强模式能用时用 shell 的 am start（2026-11-14 实测）：
     *  - 不弹 ColorOS 的「关联启动」框（那个框只拦 App 开 App，shell 开不拦；小红书验证过）；
     *  - 没在跑的 App 新开，系统记着它在眼镜上是全屏，直接就是干净全屏，不用点；
     *  - 手机上已经在跑的 App 挪过去可能是「全屏 + 旧尺寸」，ensureFullscreen 用 shell 看出来再修；
     *    变成小窗时 fitOnDisplay 把出界/占满的拉回来。
     *  - 不带 --windowingMode：眼镜屏默认全屏（系统记得住，2026-11-15 重插验证），新开、挪过来的
     *    一般直接就是干净全屏，不会先闪一下小窗。（以前带 5 是为了偶尔省一次点击，现在反而多一次。）
     * 增强模式不能用、或 shell 开失败，就用普通的 startActivity。
     */
    void launchOnGlasses(android.content.ComponentName cn) {
        int g = glassesId;
        if (g == -1 || cn == null) return;
        if (isWideWindowApp(cn.getPackageName()) && Server.alive()) { openInWindow(cn.getPackageName(), null); return; }
        String comp = cn.flattenToShortString();
        if (!Shell.ready() || !Shell.safe(comp)) { launchDirect(cn, g); return; }
        Rect full = fullRect();
        new Thread(() -> {
            String out = Shell.run("am start --display " + g + " -f 0x10200000"
                    + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n " + comp);
            boolean ok = out != null && !out.matches("(?s).*(Error|Exception).*");
            Log.i(TAG, "眼镜上打开 " + comp + (ok ? "（shell）" : "：shell 失败，改用 startActivity " + out));
            if (ok) Shell.fitOnDisplay(cn.getPackageName(), g, full.width(), full.height());
            else h.post(() -> launchDirect(cn, g));
        }, "glassdesk-launch").start();
    }

    private void launchDirect(android.content.ComponentName cn, int g) {
        if (g != glassesId) return;
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(cn)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(g);
        // 不用 setLaunchBounds：ColorOS 拔眼镜把窗口挪回手机时不清这个尺寸。靠无障碍点「最大化」铺满。
        try { startActivity(i, o.toBundle()); } catch (Exception e) { Log.w(TAG, "launch failed " + cn + " " + e); }
    }

    /** 眼镜上开过的 App（最近的在前），多任务用 */
    java.util.List<String> recentPkgs() {
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.List<JSONObject> s = loadSession();
        for (int i = s.size() - 1; i >= 0; i--) out.add(s.get(i).optString("pkg"));
        return out;
    }

    /** 从多任务里划掉：不再恢复（关不掉别人的进程，只是从列表里拿掉） */
    /** 眼镜最上层的用户 App（GlassDesk 桌面之类返回 null）：顶栏的「入映射」「✕ 关闭」对它 */
    String topUserAppOnGlasses() {
        String pkg = topAppPkg();
        return pkg != null && isUserApp(pkg) ? pkg : null;
    }

    /** 顶栏「✕」要关的 App；关 App 要增强模式 */
    String closablePkg() { return Shell.ready() ? topUserAppOnGlasses() : null; }

    /**
     * 顶栏「📲 加入映射」：在眼镜上看着不对劲（比如字被切掉）的 App，加进映射名单，马上改到手机主屏上跑、
     * 画面映射到眼镜；以后从眼镜打开它也都走映射。成对的「移出映射」在映射时 👓 悬浮球面板第一行。
     */
    void addToMirror(String pkg) {
        if (pkg == null || glassesId == -1) return;
        Set<String> n = new HashSet<>(mirrorPkgs());
        n.add(pkg);
        prefs().edit().putStringSet("mirror_pkgs", n).apply();
        forgetApp(pkg);                                  // 映射的 App 不在眼镜上恢复
        atRisk.remove(pkg);
        logEvent("加入映射名单：" + pkg);
        openMirrored(pkg, null);
    }

    // ---------------- 点输入框点偏了一点：帮忙点进去 ----------------
    //  眼镜是 160 dpi，飞书聊天的输入框看着有 60px 高，真正能点出键盘的只有中间那一行字（29px）。
    //  手机上屏幕密、手指粗，没这个问题；用光标点就经常差几个像素，点了没反应（2026-11-16 实测：
    //  输入框上下各有十几像素点了不出键盘）。所以一次干脆的点击之后看一眼：没点中任何输入框、
    //  但正上方或正下方 30px 内有一个，就把光标吸过去再点一下。别的 App 的细输入框同样受益。

    static final int EDIT_SNAP = 30;

    private static final class EditHit {
        boolean direct, blocked;
        int dist = Integer.MAX_VALUE;
        final Rect bounds = new Rect();
    }

    void assistEditClick(int x, int y) {
        if (glassesId == -1) return;
        h.postDelayed(() -> {
            try { editAssist(x, y); } catch (Exception e) { Log.w(TAG, "edit assist " + e); }
        }, 120);
    }

    /**
     * 点击落在哪块屏的哪个坐标：点在眼镜窗口（虚拟屏）的画面里就换算成虚拟屏坐标，否则就是眼镜屏本身。
     * @return {displayId, x, y, 每个眼镜像素合多少目标像素 ×1000}
     */
    private int[] clickTarget(int x, int y) {
        AppWindowActivity w = AppWindowActivity.instance;
        if (w != null && w.displayId() >= 0) {
            int[] p = w.glassesToVirtual(x, y);
            if (p != null) return new int[]{w.displayId(), p[0], p[1], Math.round(w.scale() * 1000)};
        }
        return new int[]{glassesId, x, y, 1000};
    }

    /** 目标屏坐标 → 眼镜屏坐标（补点要从眼镜这边点） */
    private int[] toGlasses(int display, int x, int y) {
        AppWindowActivity w = AppWindowActivity.instance;
        if (display != glassesId && w != null && w.displayId() == display) return w.virtualToGlasses(x, y);
        return new int[]{x, y};
    }

    private void editAssist(int gx, int gy) {
        if (touchpad == null) return;
        int[] t = clickTarget(gx, gy);
        int disp = t[0], x = t[1], y = t[2];
        int snap = EDIT_SNAP * t[3] / 1000;
        List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(disp);
        if (wins == null) return;
        // 点的位置最上面那层窗口必须是普通 App（键盘、任务栏、我们自己的层都不管）
        AccessibilityWindowInfo top = null;
        Rect wb = new Rect();
        for (AccessibilityWindowInfo w : wins) {
            w.getBoundsInScreen(wb);
            if (!wb.contains(x, y)) continue;
            if (w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && wb.width() < 120) continue;   // 光标自己
            if (top == null || w.getLayer() > top.getLayer()) top = w;
        }
        if (top == null || top.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return;
        String pkg = pkgOf(top);
        if (pkg == null || pkg.equals(getPackageName()) || pkg.startsWith("com.android.systemui")) return;
        AccessibilityNodeInfo root = top.getRoot();
        if (root == null) return;
        EditHit hit = new EditHit();
        findEditNear(root, x, y, hit, 0, snap);
        if (hit.direct) {
            // 点中了输入框：飞书这类第一下只拿到焦点（光标在闪）、不弹键盘，要再点一下（2026-11-16 实测）。等一会儿看键盘出没出来
            h.postDelayed(() -> {
                try { imeFollowUp(disp, gx, gy, pkg); } catch (Exception e) { Log.w(TAG, "ime follow-up " + e); }
            }, 450);
            return;
        }
        if (hit.blocked || hit.dist > snap) return;
        int[] g = toGlasses(disp, x, hit.bounds.centerY());
        Log.i(TAG, "点偏了 " + hit.dist + "px 的输入框，补点 " + pkg + " " + hit.bounds.toShortString() + " @" + disp);
        touchpad.assistClick(g[0], g[1]);
    }

    /** 输入框已经有焦点、键盘却没弹出来：在原地再点一下 */
    private void imeFollowUp(int disp, int gx, int gy, String pkg) {
        List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(disp);
        if (wins == null) return;
        AccessibilityNodeInfo focus = null;
        for (AccessibilityWindowInfo w : wins) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return;   // 键盘出来了
            if (focus == null && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) focus = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            }
        }
        if (focus == null || !focus.isEditable() || focus.getPackageName() == null || !pkg.contentEquals(focus.getPackageName())) return;
        Log.i(TAG, "输入框有焦点但键盘没出来，再点一下 " + pkg + " @" + disp);
        touchpad.assistClick(gx, gy);
    }

    /** 只往「放大 EDIT_SNAP 后还包含这个点」的节点里找，所以很快 */
    private void findEditNear(AccessibilityNodeInfo n, int x, int y, EditHit hit, int depth, int snap) {
        if (n == null || depth > 40 || hit.direct) return;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (x < b.left - snap || x > b.right + snap || y < b.top - snap || y > b.bottom + snap) return;
        if (!n.isVisibleToUser()) return;
        boolean inside = b.contains(x, y);
        if (n.isEditable()) {
            if (inside) { hit.direct = true; return; }
            if (x >= b.left && x <= b.right) {
                int d = y < b.top ? b.top - y : y - b.bottom;
                if (d >= 0 && d < hit.dist) { hit.dist = d; hit.bounds.set(b); }
            }
            return;
        }
        int cc = n.getChildCount();
        // 点中的本来就是个按钮/图标：那一下是点它的，不抢
        if (inside && cc == 0 && n.isClickable()
                && (n.getText() != null || n.getContentDescription() != null
                || String.valueOf(n.getClassName()).matches(".*(Button|Image).*"))) hit.blocked = true;
        for (int i = 0; i < cc && i < 200; i++) findEditNear(n.getChild(i), x, y, hit, depth + 1, snap);
    }

    // ---------------- 工作模式（和「通用模式」二选一的开关） ----------------
    //  眼镜顶栏的「🏠 通用 / 💼 工作中」、眼镜桌面顶上的同一个开关，点一下切换，记住（插拔眼镜也不变）。
    //  工作模式：眼镜桌面换成「工作桌面」（飞书、Slack、Linear、GitHub……，prefs work_apps 可改），
    //  App 里一路返回到底就回到它；切进来时飞连没连就连上。
    //  切回通用：桌面回到照手机摆的那套（带「常用工作台」）。飞连不动，要断在飞连里断。

    static final String CORPLINK = "com.volcengine.corplink";
    static final String CORPLINK_TILE = CORPLINK + "/com.bytedance.topgo.widget.QSTileService";
    private boolean workBusy;

    boolean workMode() { return prefs().getBoolean("work_mode", false); }

    void toggleWorkMode() { setWorkMode(!workMode()); }

    void setWorkMode(boolean on) {
        prefs().edit().putBoolean("work_mode", on).apply();
        logEvent(on ? "切到工作模式" : "切到通用模式");
        if (touchpad != null) touchpad.updatePill();
        openLauncherOn(null);                            // 桌面马上换过来
        workHint(on ? "💼 工作模式" : "🏠 通用模式");
        if (on) connectCorplink(); else disconnectCorplink();
    }

    /** 现在的 VPN 确定是飞连的（看不出来返回 false，宁可不断也不乱点）。后台线程调。 */
    private boolean corplinkActiveSure() { return vpnUp() && CORPLINK.equals(activeVpnPkg()); }

    /**
     * 断开飞连：它的下拉快捷开关只会「连」，连着时点它没反应；强停它也会被它自己的常驻进程马上拉起来重连
     * （2026-11-16 试过）。只能点它首页「VPN 网络」那个开关：在眼镜上打开飞连，找 id 为 switch_vpn 的开关点一下，
     * 点完回眼镜桌面（眼镜上会闪一下飞连）。点开关不弹确认框（实测）。
     * 不在手机主屏上开：黑屏层整个盖着它，无障碍就看不到它的窗口（实测找不到开关）。后台线程调。
     * @return 找到并点了开关
     */
    private boolean clickCorplinkSwitch() {
        Intent li = getPackageManager().getLaunchIntentForPackage(CORPLINK);
        if (li == null || li.getComponent() == null) return false;
        String comp = li.getComponent().flattenToShortString();
        int g = glassesId;
        if (g == -1) return false;
        if (Shell.ready() && Shell.safe(comp)) Shell.run("am start --display " + g + " -n " + comp);   // shell 开不弹「关联启动」
        else {
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(g);
            try { startActivity(li, o.toBundle()); } catch (Exception e) { return false; }
        }
        for (int i = 0; i < 16; i++) {
            try { Thread.sleep(400); } catch (InterruptedException ignored) { }
            List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(g);
            if (wins == null) continue;
            for (AccessibilityWindowInfo w : wins) {
                if (!CORPLINK.equals(pkgOf(w))) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null) continue;
                List<AccessibilityNodeInfo> sw = r.findAccessibilityNodeInfosByViewId(CORPLINK + ":id/switch_vpn");
                if (sw == null || sw.isEmpty()) continue;
                boolean ok = sw.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
                Log.i(TAG, "点飞连的 VPN 开关 → " + ok);
                h.postDelayed(() -> { forgetApp(CORPLINK); openLauncherOn(null); }, 600);   // 回眼镜桌面，飞连不进任务栏
                return ok;
            }
        }
        Log.i(TAG, "飞连首页没找到 VPN 开关");
        h.post(() -> openLauncherOn(null));
        return false;
    }

    /** 切回通用：飞连连着就断开（点它首页的开关）。只在确认现在连着的是飞连时才点，免得反而把它连上。 */
    private void disconnectCorplink() {
        if (workBusy) return;
        workBusy = true;
        new Thread(() -> {
            try {
                String msg;
                if (corplinkActiveSure()) {
                    workHint("🏠 通用模式 · 正在断开飞连…");
                    boolean clicked = clickCorplinkSwitch();
                    boolean still = true;
                    for (int i = 0; i < 8 && still; i++) {
                        try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                        still = corplinkActiveSure();
                    }
                    msg = !still ? "飞连已断开" : clicked ? "飞连没断开，去飞连里断一下" : "没找到飞连的开关，去飞连里断一下";
                } else if (!Shell.ready()) {
                    msg = "没有增强模式，飞连要你自己断";
                } else {
                    msg = "飞连本来就没连";
                }
                logEvent("通用模式：" + msg);
                String m2 = msg;
                h.post(() -> { workBusy = false; workHint("🏠 通用模式 · " + m2); });
            } catch (Throwable t) {
                workBusy = false;
                reportCaught("work-off", t);
            }
        }, "glassdesk-work").start();
    }

    /** 现在有没有 VPN 连着（不分是谁的） */
    private boolean vpnUp() {
        try {
            android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /**
     * 增强模式下看 VPN 是哪个 App 的（dumpsys vpn_management 的 Active package name；没有增强模式返回 null）。
     * 注意它断开以后还留着上一次的包名和网络能力，所以「连没连着」一定要另外用 vpnUp() 看。后台线程调。
     */
    private String activeVpnPkg() {
        if (!Shell.ready()) return null;
        String out = Shell.run("dumpsys vpn_management");
        if (out == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Active package name: (\\S+)").matcher(out);
        return m.find() ? m.group(1) : "";
    }

    /** 飞连连着吗：有 VPN 连着（飞连是全局模式，GlassDesk 也走它，看得见），而且是飞连的。后台线程调。 */
    private boolean corplinkUp() {
        if (!vpnUp()) return false;
        String p = activeVpnPkg();
        return p == null || p.isEmpty() || CORPLINK.equals(p);
    }

    private void workHint(String s) { h.post(() -> { if (touchpad != null) touchpad.showHint(s); }); }

    /**
     * 飞连没连就连上：增强模式下点飞连自己的下拉快捷开关（和手点一样，2026-11-16 实测约 3 秒连上、不弹登录）；
     * 没有增强模式、或者连不上（要登录/验证），把飞连开到眼镜上让你点。
     */
    private void connectCorplink() {
        if (workBusy) return;
        workBusy = true;
        new Thread(() -> {
            try {
                boolean up = corplinkUp();
                String vpn;
                if (up) vpn = "飞连已连着";
                else if (Shell.ready()) {
                    // 先点下拉快捷开关（最轻）；4 秒没连上（强停过飞连之后快捷开关会失灵，2026-11-16 遇到）
                    // 再去点它首页的 VPN 开关
                    Shell.run("cmd statusbar click-tile " + CORPLINK_TILE);
                    for (int i = 0; i < 8 && !up; i++) {
                        try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                        up = corplinkUp();
                    }
                    if (!up && clickCorplinkSwitch()) {
                        for (int i = 0; i < 12 && !up; i++) {
                            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                            up = corplinkUp();
                        }
                    }
                    vpn = up ? "飞连已连上" : "飞连没连上";
                } else vpn = "飞连没连";
                boolean ok = up;
                logEvent("工作模式：" + vpn);
                h.post(() -> {
                    workBusy = false;
                    if (ok) { workHint("💼 工作模式 · " + vpn); return; }
                    workHint(vpn + "：在飞连里点一下连接");
                    if (getPackageManager().getLaunchIntentForPackage(CORPLINK) != null) bringToFront(CORPLINK);
                });
            } catch (Throwable t) {
                workBusy = false;
                reportCaught("work", t);
            }
        }, "glassdesk-work").start();
    }

    // ---------------- 飞书会议：回到会议 ----------------
    //  会议缩小以后，飞书的会议悬浮窗是加在手机主屏上的（APPLICATION_OVERLAY，display 0），被黑屏层盖着，
    //  眼镜上看不到也点不着；一切到别的 App 就回不去会议（2026-11-20 我在现场踩到）。
    //  所以 GlassDesk 自己给一个入口：有会议在开时，眼镜顶栏和眼镜桌面上出现「📞 回到会议」，
    //  点了 → 打开飞书的眼镜窗口，把会议的任务挪进去（am display move-stack，实测会议不断、画面正常），
    //  会议已经在窗口里就把它提到最前。

    static final String LARK = "com.ss.android.lark";
    static final String MEETING_CLS = "com.ss.android.vc.meeting.";
    static final String MEETING_SERVICE = "vc.meeting.module.foregroundservice.ForegroundService";
    volatile boolean meetingActive;
    /** 飞书会议前台通知的跳转（Notifs 收到时记下），点了回到会议界面 */
    volatile android.app.PendingIntent meetingIntent;

    /**
     * 后台查一次有没有飞书会议在开；查完在主线程调 after(状态变没变)。
     * 会议缩成悬浮窗以后，会议界面的任务有时会被飞书关掉，只剩悬浮窗和一个会议前台服务，所以两样都看。
     */
    void refreshMeeting(java.util.function.Consumer<Boolean> after) {
        if (!Shell.ready()) return;
        new Thread(() -> {
            String svcs = Shell.run("dumpsys activity services " + LARK);
            boolean now = (svcs != null && svcs.contains(MEETING_SERVICE)) || Shell.findTaskWith(LARK, MEETING_CLS) != null;
            if (!now) meetingIntent = null;
            boolean changed = now != meetingActive;
            meetingActive = now;
            if (after != null) h.post(() -> after.accept(changed));
        }, "glassdesk-meeting").start();
    }

    void openMeeting() {
        if (glassesId == -1 || exited()) return;
        if (!Server.alive() || !Shell.ready()) { workHint("要增强模式才能把会议拉回眼镜"); return; }
        workHint("📞 回到会议…");
        new Thread(() -> {
            boolean hasTask = meetingTask() != null;
            // 等飞书主界面先进窗口，会议再盖上去
            h.post(() -> openInWindow(LARK, vd -> h.postDelayed(() -> {
                if (hasTask) bringMeetingInto(vd, true);
                else reopenMeeting(vd);
            }, 900)));
        }, "glassdesk-meeting").start();
    }

    /**
     * 会议界面的任务没了（只剩手机主屏上的悬浮窗）：重新打开会议界面，开在眼镜窗口里。
     * 用会议前台通知的跳转；没收到过（GlassDesk 是会议开始后才起来的）就只能提示去飞书里点会议卡片。
     */
    private void reopenMeeting(int vd) {
        android.app.PendingIntent pi = meetingIntent;
        boolean sent = false;
        if (pi != null) {
            try {
                ActivityOptions o = ActivityOptions.makeBasic();
                o.setLaunchDisplayId(vd);
                o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(this, 0, null, null, null, null, o.toBundle());
                sent = true;
                logEvent("用会议通知回到会议");
            } catch (Exception e) {
                meetingIntent = null;
            }
        }
        if (!sent) {
            // 飞书首页顶上的「会议中」是个人状态，不是会议入口（点了进「我的状态」），别点它
            workHint("会议界面被飞书关了：在飞书消息里点会议卡片回到会议");
            logEvent("回到会议：会议界面任务不在，也没收到会议通知");
            return;
        }
        h.postDelayed(() -> bringMeetingInto(vd, false), 1500);   // 会议界面开到别的屏上了就挪进来
    }

    /**
     * 会议的任务：优先挑以 MeetingRootActivity 打底的那个（挪它进眼镜窗口，会议画面正常、计时在走；
     * 只挪单独的 ByteRTCMeetingActivity 任务的话，飞书会把它关掉、在手机主屏上重开，2026-11-20 实测）。后台线程调。
     */
    private static int[] meetingTask() {
        int[] t = Shell.findTaskWith(LARK, "MeetingRootActivity");
        return t != null ? t : Shell.findTaskWith(LARK, MEETING_CLS);
    }

    private void bringMeetingInto(int vd, boolean report) {
        new Thread(() -> {
            int[] t = meetingTask();
            if (t == null) {
                if (report) workHint("没有进行中的飞书会议");
                return;
            }
            if (t[1] != vd) {
                Shell.run("am display move-stack " + t[0] + " " + vd);
                logEvent("会议任务 " + t[0] + " 从屏 " + t[1] + " 挪进眼镜窗口 " + vd);
            } else {
                h.post(() -> {
                    try { getSystemService(android.app.ActivityManager.class).moveTaskToFront(t[2], 0); }
                    catch (Exception e) { Log.w(TAG, "moveTaskToFront " + e); }
                    logEvent("会议已在眼镜窗口里，提到最前");
                });
            }
        }, "glassdesk-meeting").start();
    }

    // ---------------- 眼镜窗口里返回到底：关窗口回眼镜桌面 ----------------
    //  窗口里的 App（飞书、微信）退到最底层后，虚拟屏上露出的是它自己的空桌面。返回键之后看一眼：
    //  App 的窗口不在了，就关掉眼镜窗口、回到眼镜桌面（工作模式下就是工作桌面），和普通 App 返回到底一样。

    void afterWindowBack(AppWindowActivity w) {
        h.removeCallbacks(windowBackCheck);
        windowBackTarget = w;
        h.postDelayed(windowBackCheck, 700);
    }

    private AppWindowActivity windowBackTarget;
    private final Runnable windowBackCheck = () -> {
        AppWindowActivity w = windowBackTarget;
        if (w != null) checkWindowEmpty(w);
    };

    private void checkWindowEmpty(AppWindowActivity w) {
        {
            if (AppWindowActivity.instance != w || w.displayId() < 0 || w.isFinishing()) return;
            List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(w.displayId());
            StringBuilder seen = new StringBuilder();
            boolean appShown = false;
            if (wins != null) for (AccessibilityWindowInfo x : wins) {
                String p = pkgOf(x);
                seen.append(x.getType()).append(':').append(p).append(' ');
                if (x.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && w.pkg() != null && w.pkg().equals(p)) appShown = true;
            }
            Log.i(TAG, "窗口返回后检查 display " + w.displayId() + " → " + (wins == null ? "看不到这块屏" : seen.toString()));
            if (appShown) return;
            Log.i(TAG, "眼镜窗口里 " + w.pkg() + " 退到底了 → 关窗口回眼镜桌面");
            w.finishAndRemoveTask();
            openLauncherOn(null);
        }
    }

    /**
     * 兜底：虚拟屏上露出了它自己的空桌面（大山壁纸那张），说明窗口里的 App 已经退到后台——
     * 不管是哪条路径的返回（2026-11-16 我在现场一路返回停在了壁纸上）。开窗头两秒不算（App 还在挪进来）。
     */
    private void onVirtualDisplayHome(AccessibilityEvent e) {
        AppWindowActivity w = AppWindowActivity.instance;
        if (w == null || w.displayId() < 0 || e.getDisplayId() != w.displayId()) return;
        CharSequence c = e.getClassName();
        if (c == null || !c.toString().contains("SecondaryDisplayLauncher")) return;
        Log.i(TAG, "虚拟屏 " + e.getDisplayId() + " 露出空桌面");
        if (w.launchedAt == 0 || android.os.SystemClock.uptimeMillis() - w.launchedAt < 2000) return;
        afterWindowBack(w);
    }

    String appLabel(String pkg) {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    /** 悬浮球「👓 移出映射」：从映射名单拿掉，回到眼镜上直接开它 */
    void removeFromMirror(String pkg) {
        if (pkg == null) return;
        Set<String> n = new HashSet<>(mirrorPkgs());
        n.remove(pkg);
        prefs().edit().putStringSet("mirror_pkgs", n).apply();
        logEvent("移出映射名单：" + pkg);
        backToGlasses();
        bringToFront(pkg);
    }

    /** 顶栏的 ✕：关掉眼镜上的这个 App（和以前标题栏的 ✕ 一样，从多任务里移除），下次插眼镜也不再恢复它 */
    void closeOnGlasses(String pkg) {
        int g = glassesId;
        if (g == -1 || pkg == null) return;
        forgetApp(pkg);
        atRisk.remove(pkg);
        fsExec.execute(() -> {
            Shell.StuckTask t = Shell.taskOn(pkg, g);
            if (t != null) Shell.run("am stack remove " + t.rootId);
            h.post(() -> logEvent("关掉眼镜上的 " + pkg + (t == null ? "（没找到任务）" : "")));
        });
    }

    void forgetApp(String pkg) {
        java.util.List<JSONObject> s = loadSession();
        int i = indexOf(s, pkg);
        if (i >= 0) { s.remove(i); saveSession(s); }
    }

    /**
     * 兜底：无障碍服务一崩，安卓把它记成「已崩溃」，不会再自动拉起（只能去无障碍里关了再开，或者重装），
     * 眼镜就没人管了：没黑屏、没触控板、回不到眼镜桌面（2026-11-15 插眼镜时一个空指针就是这样）。
     * 所以主线程上的异常在这里接住、记进事件日志、接着跑；后台线程出错只记下、不让它带走整个进程。
     */
    private static boolean crashGuard;

    private static void installCrashGuard() {
        if (crashGuard) return;
        crashGuard = true;
        Thread main = Looper.getMainLooper().getThread();
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
            if (th == main && prev != null) { prev.uncaughtException(th, e); return; }
            reportCaught(th.getName(), e);
        });
        new Handler(Looper.getMainLooper()).post(() -> {
            while (true) {
                try {
                    Looper.loop();
                } catch (Throwable e) {
                    reportCaught("main", e);
                }
            }
        });
    }

    private static void reportCaught(String where, Throwable e) {
        Log.e(TAG, "出错了但没退出（" + where + "）", e);
        GlassService s = instance;
        if (s == null) return;
        StackTraceElement at = e.getStackTrace().length > 0 ? e.getStackTrace()[0] : null;
        try { s.logEvent("出错了但没退出：" + e + (at != null ? " @ " + at.getFileName() + ":" + at.getLineNumber() : "")); }
        catch (Throwable ignored) { }
    }

    @Override protected void onServiceConnected() {
        instance = this;
        installCrashGuard();
        getSystemService(android.app.NotificationManager.class).cancel(NOTIF_A11Y_OFF);
        Shell.init(this);
        // 增强模式能用就接管「点按圆点」：平时关，映射时开。每次连上都归位成关
        // （上一个实例在映射中被杀掉/崩溃时，圆点会一直开着）
        Shell.refreshAdb(() -> h.post(() -> { if (Shell.ready() && !directTouch) setTouchDots(false); }));
        h.removeCallbacks(adbWatch);
        h.postDelayed(adbWatch, 5_000);
        Server.setOnDeath(() -> h.post(() -> { if (glassesId != -1 && !exited()) ensureServerLater(2500); }));
        startWatchdog();
        GlassButton.start();
        // 手机边上的无障碍悬浮按钮：默认点一下是「关掉 GlassDesk 的无障碍」（2026-11-14 你在映射时碰到，眼镜模式整个失灵）。
        // 声明 flagRequestAccessibilityButton 后，点它改成交给 GlassDesk：回到眼镜 / 打开眼镜桌面，不会再关掉服务。
        try {
            getAccessibilityButtonController().registerAccessibilityButtonCallback(
                    new android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback() {
                        @Override public void onClicked(android.accessibilityservice.AccessibilityButtonController c) { onA11yButton(); }
                    }, h);
        } catch (Exception e) {
            Log.w(TAG, "a11y button " + e);
        }
        ModeTile.refresh(this);
        dm = getSystemService(DisplayManager.class);
        if (folders == null) folders = new FolderSync(this);
        if (notifs == null) notifs = new Notifs(this);
        // ColorOS 在权限/设置变动时会反复回调 onServiceConnected，注册只做一次
        if (registered) { Log.i(TAG, "service reconnected"); h.postDelayed(this::scan, 800); return; }
        registered = true;
        dm.registerDisplayListener(this, h);
        // 通知按钮（自己的 PendingIntent）和系统的解锁广播：只收系统和自己发的
        IntentFilter internal = new IntentFilter(Intent.ACTION_USER_PRESENT);
        internal.addAction(ACTION_EXIT);
        internal.addAction(ACTION_RECENTS);
        internal.addAction(ACTION_MIRROR_STOP);
        internal.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(rx, internal, Context.RECEIVER_NOT_EXPORTED);
        // 调试指令（会导出屏幕文字、注入点击）：只收持有 DUMP 权限的发送方 = adb shell / 系统，普通 App 发不进来
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_DUMP);
        f.addAction(ACTION_RESTORE);
        f.addAction(ACTION_BLACK);
        f.addAction(ACTION_POINTER);
        f.addAction("io.local.glassdesk.WORK");
        f.addAction("io.local.glassdesk.CLICK");
        f.addAction("io.local.glassdesk.GYROSTAT");
        f.addAction("io.local.glassdesk.BACK");
        f.addAction(ACTION_LAUNCHER);
        f.addAction(ACTION_EXIT);
        f.addAction(ACTION_RECENTS);
        f.addAction(ACTION_SIM);
        f.addAction(ACTION_MIRROR);
        f.addAction(ACTION_BAR);
        f.addAction(ACTION_SHELLTEST);
        f.addAction(ACTION_REPAIR);
        f.addAction(ACTION_ADBTRUST);
        f.addAction(ACTION_ADBCHECK);
        f.addAction(ACTION_OPEN);
        f.addAction(ACTION_FORGET);
        f.addAction(ACTION_HOMESYNC);
        f.addAction(ACTION_SERVERTEST);
        f.addAction(ACTION_INJECT);
        f.addAction(ACTION_DISPMODE);
        f.addAction("io.local.glassdesk.DEBUG_DRAG");
        registerReceiver(rxDebug, f, android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED);
        getSystemService(android.app.NotificationManager.class).createNotificationChannel(
                new android.app.NotificationChannel(CHANNEL, "眼镜模式", android.app.NotificationManager.IMPORTANCE_LOW));
        h.postDelayed(this::scan, 800);
        Log.i(TAG, "service connected");
    }

    /**
     * 系统解绑无障碍服务（ColorOS 改权限/设置时会这样，uiautomator 连上时也会）：之后来的是一个新实例，
     * 它不知道这个实例挂出去的悬浮层。所以走之前把自己的东西都收干净：暗屏层、悬浮球、映射窗口、黑屏、横幅，
     * 以及还没跑完的定时动作（否则旧实例还会往眼镜上注入点击）。映射会话（MirrorService）留着，新实例接着用。
     */
    @Override public boolean onUnbind(Intent intent) {
        Log.i(TAG, "service unbound, cleaning up overlays");
        h.removeCallbacksAndMessages(null);
        pendingPhoneLaunch = null;
        leaveDirectTouch();
        MirrorActivity ma = MirrorActivity.instance;
        if (ma != null) ma.finishAndRemoveTask();
        if (notifs != null) notifs.removeBanner();
        instance = null;
        // 无障碍被关掉了（悬浮按钮、设置里、系统）：GlassDesk 自己开不回来（也不该开——那是你的总退路），
        // 发一条通知，点一下直达无障碍设置。3 秒内又连上（ColorOS 改设置时会重连一下）就不发。
        Context app = getApplicationContext();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (GlassService.instance != null) return;
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(app, 9,
                    new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.PendingIntent.FLAG_IMMUTABLE);
            android.app.Notification n = new android.app.Notification.Builder(app, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("GlassDesk 的无障碍被关掉了")
                    .setContentText("眼镜模式暂停。点这里 → 已下载的应用 → GlassDesk → 打开")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            try { app.getSystemService(android.app.NotificationManager.class).notify(NOTIF_A11Y_OFF, n); }
            catch (Exception ignored) { }
        }, 3000);
        ModeTile.refresh(this);
        registered = false;
        try { dm.unregisterDisplayListener(this); } catch (Exception ignored) { }
        try { unregisterReceiver(rx); } catch (Exception ignored) { }
        try { unregisterReceiver(rxDebug); } catch (Exception ignored) { }
        h.removeCallbacks(adbWatch);
        hideBlackout();
        return super.onUnbind(intent);
    }

    @Override public void onInterrupt() { }

    SharedPreferences prefs() { return getSharedPreferences("glassdesk", MODE_PRIVATE); }

    // ---------------- 认眼镜 ----------------

    static boolean xrealOnUsb(Context c) {
        UsbManager um = c.getSystemService(UsbManager.class);
        if (um == null) return false;
        for (UsbDevice d : um.getDeviceList().values()) if (d.getVendorId() == XREAL_VENDOR) return true;
        return false;
    }

    static boolean isExternal(Display d) {
        if (d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY) return false;
        int f = d.getFlags();
        return (f & Display.FLAG_PRESENTATION) != 0 && (f & Display.FLAG_PRIVATE) == 0;
    }

    int glassesId() { return glassesId; }
    boolean simGlasses() { return prefs().getBoolean("sim_glasses", false); }
    boolean blackoutOn() { return black != null; }

    private void scan() {
        if (glassesId != -1) return;
        acceptCastDialog();
        for (Display d : dm.getDisplays()) {
            if (isExternal(d)) { onGlassesCandidate(d.getDisplayId(), 0); return; }
        }
    }

    /** USB 枚举可能比显示器晚到，重试 ~5 秒 */
    private void onGlassesCandidate(int id, int attempt) {
        if (glassesId != -1) return;
        Display d = dm.getDisplay(id);
        if (!isExternal(d)) return;
        if (!xrealOnUsb(this) && !simGlasses()) {
            if (attempt < 10) h.postDelayed(() -> onGlassesCandidate(id, attempt + 1), 500);
            else lastEvent = "外接屏 " + id + " 不是 XREAL，忽略";
            return;
        }
        glassesId = id;
        glassesFs = false;
        fsInFlight.clear();
        fsDone.clear();
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km.isKeyguardLocked()) {
            pendingUnlock = true;
            lastEvent = "认出眼镜，解锁后进入眼镜模式";
        } else {
            enterGlassesMode(id);
        }
    }

    /**
     * 「这一次插入」的身份：开机次数 + displayId（每次插拔 displayId 都会涨，重启后会从头来，所以带上开机次数）。
     * ColorOS 会不打招呼地重建无障碍服务（比如打开蓝牙设置时），新实例不能把恢复/黑屏再做一遍。
     */
    private String plugKey(int id) {
        int boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, 0);
        return boot + ":" + id;
    }

    private void enterGlassesMode(int id) {
        if (id != glassesId) return;
        String key = plugKey(id);
        if (exited()) { lastEvent = "眼镜模式关着（下拉快捷开关里打开）"; return; }
        boolean already = key.equals(prefs().getString("entered", ""));
        if (!simGlasses() && !key.equals(prefs().getString("black_off", ""))) showBlackout();
        showModeNotification();
        if (already) {
            ensureServerLater(1500);
            unparkMirror();
            // GlassDesk 进程重启过（重装、崩溃）时，眼镜上的 GlassDesk 桌面跟着没了，露出系统那个空荡荡的风景图，
            // 又不会再有窗口变化事件来触发接管。只在系统空桌面确实在最上面时补开，不顶掉你正开着的 App。
            h.postDelayed(() -> {
                if (id == glassesId && !exited() && isTopApp("com.android.launcher")) {
                    logEvent("眼镜上露出系统空桌面，换回 GlassDesk 桌面");
                    openLauncherOn(null);
                }
            }, 1500);
            lastEvent = "服务重连，沿用这次插入的状态";
            Log.i(TAG, lastEvent + " " + key);
            return;
        }
        prefs().edit().putString("entered", key).apply();
        ensureServerLater(3000);                     // 插眼镜时 adb 服务会重启一次，等它稳了再拉小服务
        unparkMirror();
        plugAt = System.currentTimeMillis();
        plugBattery = batteryPct();
        atRisk.clear();
        openLauncherOn(null);                       // 先把 GlassDesk 桌面垫在最底下
        h.postDelayed(() -> restore(id), 900);
    }

    /**
     * 「眼镜模式」总开关（下拉快捷开关 ModeTile、常驻通知、主页按钮都是它），像飞行模式一样一直保持到再打开。
     * 关着的时候 GlassDesk 什么都不做：不黑屏、不自动点投屏、不最大化、不接管桌面、不映射、不弹横幅、不读桌面。
     */
    boolean modeOn() { return ModeTile.modeOn(this); }

    /** 总开关关着（沿用旧名字：以前是「这次插入已退出」） */
    boolean exited() { return !modeOn(); }

    void setModeOn(boolean on) {
        prefs().edit().putBoolean("mode_on", on).apply();
        if (on) {
            lastEvent = "眼镜模式已打开";
            prefs().edit().putString("entered", "").apply();     // 插着眼镜就当新插入：重新黑屏、恢复窗口
            if (glassesId != -1) enterGlassesMode(glassesId); else scan();
        } else {
            if (glassesId != -1 && glassesFs) {                 // 眼镜屏的默认窗口模式交还系统（标题栏回来）
                int g = glassesId;
                glassesFs = false;
                fsExec.execute(() -> Server.setDisplayMode(g, 0));
            }
            closeAppWindow();
            stopMirrorAll();
            hideBlackout();
            if (notifs != null) notifs.removeBanner();
            getSystemService(android.app.NotificationManager.class).cancel(NOTIF_MODE);
            LauncherActivity la = LauncherActivity.instance;
            if (la != null) la.finishAndRemoveTask();
            lastEvent = "眼镜模式已关闭，手机恢复原样";
        }
        logEvent(lastEvent);
        ModeTile.refresh(this);
    }

    /** 常驻通知 / 主页上的「关闭眼镜模式」 */
    void exitGlassesMode() { setModeOn(false); }

    /** 主页上的「打开眼镜模式」 */
    void reenterGlassesMode() { setModeOn(true); }

    private android.app.PendingIntent selfBroadcast(String action, int req) {
        return android.app.PendingIntent.getBroadcast(this, req,
                new Intent(action).setPackage(getPackageName()),
                android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 常驻通知：黑屏盖着手机时，下拉通知栏仍然能点到「退出眼镜模式」 */
    private void showModeNotification() {
        android.app.Notification n = new android.app.Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("GlassDesk 眼镜模式")
                .setContentText("出问题点「关闭眼镜模式」，手机马上恢复原样；三指按住 1 秒只撤黑屏")
                .setOngoing(true)
                .addAction(new android.app.Notification.Action.Builder(null, "关闭眼镜模式",
                        selfBroadcast(ACTION_EXIT, 1)).build())
                .build();
        try { getSystemService(android.app.NotificationManager.class).notify(NOTIF_MODE, n); }
        catch (Exception e) { Log.w(TAG, "mode notification failed " + e); }
    }

    /** 真眼镜插着、眼镜模式开着（GlassButton 的线程会来问） */
    boolean glassesPlugged() { return glassesId != -1 && !exited() && !simGlasses(); }

    /**
     * 眼镜右上角快捷键（见 GlassButton）。默认：单击 = 返回，双击 = 眼镜桌面，长按 = 光标复位。
     * prefs xbtn_single / xbtn_double / xbtn_long 可改成 back / home / recenter / gyro（切陀螺仪/触控板）/ none。
     * 眼镜菜单「设置 → 快捷键」要都设成「无」，不然眼镜还会弹「XREAL Eye 未连接」（眼镜固件画的，GlassDesk 关不掉）。
     * 别的键（红色 X、+/−）眼镜自己要用来开菜单、调亮度，不接管，只记 logcat。
     */
    void onGlassesButton(int key, int gesture) {
        h.post(() -> {
            if (key != GlassButton.KEY_QUICK) { Log.i(TAG, "眼镜按键 key=" + key + " gesture=" + gesture + "（不接管）"); return; }
            String pref = gesture == GlassButton.SINGLE ? "xbtn_single" : gesture == GlassButton.DOUBLE ? "xbtn_double" : "xbtn_long";
            String def = gesture == GlassButton.SINGLE ? "back" : gesture == GlassButton.DOUBLE ? "home" : "recenter";
            String act = prefs().getString(pref, def);
            String name = gesture == GlassButton.SINGLE ? "单击" : gesture == GlassButton.DOUBLE ? "双击" : "长按";
            logEvent("眼镜快捷键" + name + " → " + act + (directTouch ? "（映射中）" : ""));
            switch (act) {
                case "back":
                    if (touchpad != null) touchpad.back(); else performGlobalAction(GLOBAL_ACTION_BACK);
                    break;
                case "home":
                    if (directTouch) backToGlasses();
                    else if (touchpad != null) touchpad.goGlassesHome();
                    else openLauncherOn(null);
                    break;
                case "recenter":
                    if (touchpad != null) touchpad.recenter(); else if (directTouch) backToGlasses();
                    break;
                case "gyro":
                    if (touchpad != null) { touchpad.setGyro(!touchpad.isGyro()); touchpad.showHint(touchpad.isGyro() ? "陀螺仪模式" : "触控板模式"); }
                    break;
                default:
                    break;
            }
        });
    }

    /** 无障碍悬浮按钮：插着眼镜 = 回到眼镜（映射中）或打开眼镜桌面；没插 = 打开 GlassDesk 主页 */
    private void onA11yButton() {
        if (glassesId != -1 && !exited()) {
            if (directTouch) backToGlasses(); else openLauncherOn(null);
            logEvent("无障碍悬浮按钮：" + (directTouch ? "回到眼镜" : "打开眼镜桌面"));
        } else {
            try { startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (Exception e) { Log.w(TAG, "open main " + e); }
        }
    }

    // ---------------- 主线程看门狗 ----------------
    //  触控板、无障碍事件、悬浮层都在主线程：它卡住 = 整个眼镜模式没反应。卡超过 5 秒就把卡在哪写进事件日志。

    private static volatile long mainBeat = android.os.SystemClock.uptimeMillis();
    private static volatile boolean watchdogStarted;

    private void startWatchdog() {
        if (watchdogStarted) return;
        watchdogStarted = true;
        Thread t = new Thread(() -> {
            boolean reported = false;
            while (true) {
                if (glassesId == -1) {                    // 不插眼镜时不唤醒主线程（省电，也免得被当成后台耗电）
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    mainBeat = android.os.SystemClock.uptimeMillis();
                    continue;
                }
                h.post(() -> mainBeat = android.os.SystemClock.uptimeMillis());
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
                long late = android.os.SystemClock.uptimeMillis() - mainBeat;
                if (late > 5000 && !reported) {
                    reported = true;
                    StringBuilder sb = new StringBuilder("主线程卡住 " + late + "ms：");
                    for (StackTraceElement el : Looper.getMainLooper().getThread().getStackTrace()) sb.append("\n    at ").append(el);
                    logEvent(sb.toString());
                } else if (late < 3000) {
                    reported = false;
                }
            }
        }, "glassdesk-watchdog");
        t.setDaemon(true);
        t.start();
    }

    // ---------------- shell 小服务（真鼠标、虚拟屏） ----------------
    //  插着眼镜时保持它在跑：插拔眼镜时 adb 服务重启会把它清掉，Server 发现后回调这里，等端口回来再拉。

    private volatile boolean serverStarting;

    /**
     * 眼镜屏的默认窗口模式设成全屏（要小服务）。SystemUI 只给「小窗」和「默认是小窗的屏上的任务」画标题栏
     * （CaptionWindowDecorViewModel.shouldShowWindowDecor，2026-11-15 反编译看过），所以全屏 App 顶上那条
     * 灰条就没了，小窗照旧有。电量、时间、关 App 都在 GlassDesk 自己的顶栏里（光标碰顶边出来）。
     * 系统按屏记住这个设置；关掉眼镜模式时交还系统默认。在 fsExec 上跑。
     */
    private void applyGlassesFs() {
        int g = glassesId;
        if (g == -1 || exited() || glassesFs) return;
        int prev = Server.setDisplayMode(g, 1);
        boolean ok = prev >= 0;
        h.post(() -> {
            if (g != glassesId) return;
            glassesFs = ok;
            logEvent(ok ? "眼镜屏默认全屏（之前是 " + prev + "）" : "眼镜屏默认全屏没设上，灰色标题栏还在");
            if (!ok) return;
            // 之前不是全屏（第一次，或系统没记住）：已经开着的全屏 App 还留着标题栏（SystemUI 只在任务打开、
            // 或窗口模式真的变了时才重新判断要不要画）→ 全部重新确认，ensureFullscreen 会点两下最大化把它去掉
            if (prev != 1) fsDone.clear();
            checkGlassesWindows();
        });
    }

    void ensureServerLater(long delayMs) {
        if (!Shell.trusted()) return;
        h.postDelayed(() -> {
            if (glassesId == -1) return;
            if (Server.alive()) { if (!glassesFs) fsExec.execute(this::applyGlassesFs); return; }
            if (serverStarting) return;
            serverStarting = true;
            new Thread(() -> {
                try {
                    Shell.waitAdb(15_000);
                    boolean ok = Server.ensure(GlassService.this, 6_000);
                    h.post(() -> logEvent(ok ? "shell 小服务已就绪（真鼠标、虚拟屏可用）" : "shell 小服务没拉起来，触控板用手势模拟"));
                    if (ok) fsExec.execute(this::applyGlassesFs);
                } finally {
                    serverStarting = false;
                }
            }, "glassdesk-server").start();
        }, delayMs);
    }

    // ---------------- 事件记录和耗电：地铁上出了问题，回家能复盘 ----------------
    //  关键事件追加到 Android/data/io.local.glassdesk/files/events.log（满 256KB 轮换成 .1），
    //  主页显示最近 40 条；每次插拔记一笔用了多久、掉了多少电。

    static final java.util.ArrayDeque<String> EVENTS = new java.util.ArrayDeque<>();
    private long plugAt = 0;
    private int plugBattery = -1;

    void logEvent(String msg) {
        Log.i(TAG, msg);
        String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date())
                + "  " + msg + "\n";
        synchronized (EVENTS) {
            EVENTS.addLast(line);
            while (EVENTS.size() > 40) EVENTS.removeFirst();
        }
        try {
            File f = new File(getExternalFilesDir(null), "events.log");
            if (f.length() > 256 * 1024) {
                File old = new File(f.getPath() + ".1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                f.renameTo(old);
            }
            try (FileOutputStream o = new FileOutputStream(f, true)) { o.write(line.getBytes(StandardCharsets.UTF_8)); }
        } catch (Exception ignored) { }
    }

    int batteryPct() {
        android.os.BatteryManager bm = getSystemService(android.os.BatteryManager.class);
        return bm == null ? -1 : bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
    }

    private boolean charging() {
        android.os.BatteryManager bm = getSystemService(android.os.BatteryManager.class);
        return bm != null && bm.isCharging();
    }

    /** 拔眼镜时记一笔：用了几分钟、电量从多少到多少（充着电的不算耗电） */
    private void recordBatterySession() {
        if (plugAt == 0 || plugBattery < 0) return;
        long min = (System.currentTimeMillis() - plugAt) / 60_000L;
        int now = batteryPct();
        boolean chg = charging();
        plugAt = 0;
        if (min < 3 || now < 0) return;
        try {
            JSONArray arr = new JSONArray(prefs().getString("battery_log", "[]"));
            JSONObject o = new JSONObject();
            o.put("at", System.currentTimeMillis()).put("min", min).put("from", plugBattery).put("to", now).put("chg", chg);
            arr.put(o);
            while (arr.length() > 10) arr.remove(0);
            prefs().edit().putString("battery_log", arr.toString()).apply();
        } catch (Exception ignored) { }
        logEvent("眼镜用了 " + min + " 分钟，电量 " + plugBattery + "% → " + now + "%"
                + (chg ? "（充着电）" : "（每小时约 " + Math.round((plugBattery - now) * 60f / min) + "%）"));
    }

    // ---------------- 增强模式的端口：每 30 秒查一次（主线程不能碰网络） ----------------
    //  手机重启后 adb 的 tcpip 模式就没了（5555 端口关掉），要连一次 Mac 跑 tools/enhance.sh。
    //  插拔眼镜时 adb 服务也会重启几秒，所以要连续两次（隔 30 秒）都关着才算，免得误报。

    static final int NOTIF_ENHANCE = 4;
    private int adbClosedChecks = 0;

    private final Runnable adbWatch = new Runnable() {
        @Override public void run() {
            Shell.refreshAdb(() -> h.post(() -> {
                adbClosedChecks = Shell.needsMac() ? adbClosedChecks + 1 : 0;
                android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
                if (Shell.ready()) nm.cancel(NOTIF_ENHANCE);
                int boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, 0);
                if (adbClosedChecks >= 2 && prefs().getInt("enhance_warned_boot", -1) != boot) {
                    prefs().edit().putInt("enhance_warned_boot", boot).apply();
                    showEnhanceNotification();
                }
            }));
            h.postDelayed(this, 30_000);
        }
    };

    private void showEnhanceNotification() {
        android.app.Notification n = new android.app.Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("GlassDesk 增强模式暂停了")
                .setContentText("本机 adb 端口关了（多半是手机重启过）。手机连 Mac 跑一次 tools/enhance.sh 就恢复")
                .setStyle(new android.app.Notification.BigTextStyle().bigText(
                        "本机 adb 端口关了（多半是手机重启过；端口监听在所有地址上，没有 Wi-Fi 不影响）：拔眼镜时不能自动修窗口，"
                                + "「点按圆点」不会跟着映射开关，眼镜上开 App 可能弹「关联启动」。"
                                + "手机用数据线连 Mac，在 glassdesk 目录跑 tools/enhance.sh 一次就恢复（不用再点允许）。"
                                + "不恢复也能用，只是拔眼镜后卡尺寸的窗口要你自己在多任务里划掉。"))
                .setAutoCancel(true)
                .build();
        try { getSystemService(android.app.NotificationManager.class).notify(NOTIF_ENHANCE, n); }
        catch (Exception e) { Log.w(TAG, "enhance notification failed " + e); }
        Log.i(TAG, "增强模式端口关了，发了提醒");
    }

    /** 拔出时还有没弄成全屏的 App：它们回到手机会卡尺寸，提醒去多任务划掉 */
    private void showStuckNotification(Set<String> pkgs) {
        StringBuilder names = new StringBuilder();
        android.content.pm.PackageManager pm = getPackageManager();
        for (String p : pkgs) {
            String label = p;
            try { label = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0))); } catch (Exception ignored) { }
            if (names.length() > 0) names.append("、");
            names.append(label);
        }
        android.app.Notification n = new android.app.Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(names + " 可能卡在眼镜尺寸")
                .setContentText("在多任务里把它划掉，再打开就正常了")
                .setAutoCancel(true)
                .setContentIntent(selfBroadcast(ACTION_RECENTS, 2))
                .addAction(new android.app.Notification.Action.Builder(null, "打开多任务",
                        selfBroadcast(ACTION_RECENTS, 3)).build())
                .build();
        try { getSystemService(android.app.NotificationManager.class).notify(NOTIF_STUCK, n); }
        catch (Exception e) { Log.w(TAG, "stuck notification failed " + e); }
    }

    /** 用户手动关/开黑屏：记在这次插入上，服务重建后照旧 */
    void setBlackoutByUser(boolean on) {
        if (on) showBlackout(); else hideBlackout();
        if (glassesId != -1) {
            prefs().edit().putString("black_off", on ? "" : plugKey(glassesId)).apply();
        }
    }

    @Override public void onDisplayAdded(int id) {
        logEvent("display added " + id);
        h.postDelayed(() -> acceptCastDialog(), 600);
        h.postDelayed(() -> onGlassesCandidate(id, 0), 1200);
    }

    @Override public void onDisplayRemoved(int id) {
        logEvent("display removed " + id);
        if (id != glassesId) return;
        h.removeCallbacks(snapshotTask);   // 拔出过程中窗口被挪走，不能把「空」记成上次
        glassesId = -1;
        glassesFs = false;
        recordBatterySession();
        pendingUnlock = false;
        restoring = false;
        fsInFlight.clear();
        fsDone.clear();
        closeAppWindow();                  // 先放掉虚拟屏，微信回手机（不然它跟着窗口一起被挪来挪去）
        parkMirror();
        hideBlackout();
        if (notifs != null) notifs.removeBanner();
        LauncherActivity la = LauncherActivity.instance;
        if (la != null) la.finishAndRemoveTask();
        getSystemService(android.app.NotificationManager.class).cancel(NOTIF_MODE);
        h.removeCallbacks(riskCheck);
        Set<String> used = new java.util.LinkedHashSet<>(glassesPkgs);
        used.addAll(atRisk);
        Set<String> risky = new java.util.LinkedHashSet<>(atRisk);
        atRisk.clear();
        glassesPkgs.clear();
        if (Shell.trusted() && !used.isEmpty()) {
            lastEvent = "眼镜已拔出，增强模式检查窗口";
            h.postDelayed(() -> repairAfterUnplug(used), 900);
        } else {
            lastEvent = risky.isEmpty() ? "眼镜已拔出" : "眼镜已拔出，可能卡尺寸：" + risky;
            if (!risky.isEmpty()) showStuckNotification(risky);
            h.postDelayed(this::goPhoneHome, 900);
        }
        logEvent(lastEvent);
    }

    /** 增强模式：拔出后把从眼镜回来、尺寸不对的任务修好（不关掉 App），修不好的从多任务里移除 */
    private void repairAfterUnplug(Set<String> pkgs) {
        Display d0 = dm.getDisplay(Display.DEFAULT_DISPLAY);
        Point ps = new Point();
        if (d0 != null) d0.getRealSize(ps); else ps.set(1080, 2376);
        int w = Math.min(ps.x, ps.y), hh = Math.max(ps.x, ps.y);
        new Thread(() -> {
            Shell.waitAdb(15_000);                         // 拔眼镜时 USB 口切换，adb 服务会重启，等它回来
            List<Shell.StuckTask> stuck = Shell.findStuck(pkgs, w, hh);
            List<String> fixed = new ArrayList<>(), removed = new ArrayList<>();
            for (Shell.StuckTask t : stuck) (Shell.repair(t, w, hh) ? fixed : removed).add(t.pkg);
            h.post(() -> {
                lastEvent = stuck.isEmpty() ? "眼镜已拔出，没有卡尺寸的窗口"
                        : "眼镜已拔出：修好 " + fixed + (removed.isEmpty() ? "" : "，移除 " + removed);
                logEvent(lastEvent);
                goPhoneHome();
            });
        }, "glassdesk-repair").start();
    }

    /** ColorOS 在点「开始投屏」之前把外接屏设成 disabled，启用后会走 onDisplayChanged */
    @Override public void onDisplayChanged(int id) {
        if (glassesId == -1 && id != Display.DEFAULT_DISPLAY) onGlassesCandidate(id, 0);
    }

    // ---------------- 「是否开始投屏？」弹窗：插的是 XREAL 就替你点「开始」 ----------------
    //  这个弹窗是安卓自己的（DisplayManager 标志 enable_waiting_confirmation_before_mirroring），
    //  每次插外接屏都会弹，点之前外接屏是关着的。按钮先按 AOSP 的 view id 找；ColorOS 用的是标题含「投屏」的
    //  普通对话框，在这种窗口里取 android:id/button1（通用 id，所以只在标题匹配的窗口里用），最后才按文字。
    static final String CAST_OK_ID = "com.android.systemui:id/enable_display";

    private long lastCastClick = 0;
    private boolean castLoop = false;

    /** 入口：插入/事件/扫描都走这里，同一时刻只跑一个轮询 */
    private void acceptCastDialog() {
        if (castLoop || !modeOn()) return;                     // 总开关关着：弹框留给你自己点
        castLoop = true;
        castTick(0);
    }

    /**
     * 每 500ms 看一次，最多 ~10 秒：弹窗在 + USB 上是 XREAL → 点「开始」。
     * USB 枚举比弹窗慢 1~3 秒（实测弹窗出来时 getDeviceList 里还没有 XREAL），所以两样都要等。
     */
    private void castTick(int attempt) {
        boolean usb = xrealOnUsb(this);
        List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(Display.DEFAULT_DISPLAY);
        AccessibilityNodeInfo btn = null;
        boolean dialog = false;
        if (wins != null) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null || root.getPackageName() == null
                        || !root.getPackageName().toString().startsWith("com.android.systemui")) continue;
                List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(CAST_OK_ID);
                if (byId != null && !byId.isEmpty()) { dialog = true; btn = byId.get(0); break; }
                CharSequence title = w.getTitle();
                if (title == null || !title.toString().contains("投屏")) continue;
                dialog = true;
                // ColorOS 16.0.9 实测：标题「是否开始投屏？」的普通对话框，「开始」是 android:id/button1（2026-11-13）
                List<AccessibilityNodeInfo> pos = root.findAccessibilityNodeInfosByViewId("android:id/button1");
                if (pos != null && !pos.isEmpty()) { btn = pos.get(0); break; }
                btn = findByText(root, "开始");
                if (btn != null) { Log.i(TAG, "cast button by text, id=" + btn.getViewIdResourceName()); break; }
            }
        }
        if (attempt % 4 == 0) Log.i(TAG, "castTick " + attempt + " usb=" + usb + " dialog=" + dialog + " btn=" + (btn != null));
        if (usb && btn != null && System.currentTimeMillis() - lastCastClick > 3000) {
            lastCastClick = System.currentTimeMillis();
            boolean ok = btn.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            lastEvent = "自动点了「开始投屏」" + (ok ? "" : "（失败）");
            logEvent(lastEvent);
            castLoop = false;
            return;
        }
        if (attempt < 20) h.postDelayed(() -> castTick(attempt + 1), 500);
        else castLoop = false;
    }

    private static AccessibilityNodeInfo findByText(AccessibilityNodeInfo n, String text) {
        if (n == null) return null;
        CharSequence t = n.getText();
        if (t != null && t.toString().trim().equals(text)) {
            AccessibilityNodeInfo c = n;
            while (c != null && !c.isClickable()) c = c.getParent();
            return c != null ? c : n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findByText(n.getChild(i), text);
            if (r != null) return r;
        }
        return null;
    }

    private void goPhoneHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
            startActivity(home, o.toBundle());
        } catch (Exception e) {
            performGlobalAction(GLOBAL_ACTION_HOME);
        }
    }

    // ---------------- 窗口事件：记录 + 保证全屏 ----------------

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        int t = e.getEventType();
        if (t == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (notifs != null && !exited()) notifs.onEvent(e);
            return;
        }
        if (folders != null && modeOn() && e.getDisplayId() == Display.DEFAULT_DISPLAY && e.getPackageName() != null
                && FolderSync.LAUNCHER.contentEquals(e.getPackageName())) {
            folders.onLauncherEvent();      // 被动同步桌面文件夹（只读，不点）
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == AccessibilityEvent.TYPE_VIEW_SCROLLED) return;
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && glassesId != -1 && e.getDisplayId() == glassesId) {
            maybeTakeOverHome(e);
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getDisplayId() == Display.DEFAULT_DISPLAY
                && e.getPackageName() != null && e.getPackageName().toString().startsWith("com.android.systemui")) {
            acceptCastDialog();
        }
        if (glassesId == -1 || pendingUnlock || exited()) return;
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getDisplayId() != glassesId) onVirtualDisplayHome(e);
        if (t == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            AccessibilityNodeInfo src = e.getSource();
            if (src != null && "com.android.systemui:id/close_window".equals(src.getViewIdResourceName())
                    && src.getWindow() != null && src.getWindow().getDisplayId() == glassesId) {
                onCaptionClose(src);
            }
            return;
        }
        if (t != AccessibilityEvent.TYPE_WINDOWS_CHANGED && t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (e.getDisplayId() != glassesId && t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        if (!checkGlassesWindows()) return;
        if (!restoring) {
            h.removeCallbacks(snapshotTask);
            h.postDelayed(snapshotTask, 1500);
        }
        h.removeCallbacks(riskCheck);
        h.postDelayed(riskCheck, 2500);
    }

    /**
     * 眼镜上看得见、还没确认是干净全屏的 App 窗口，逐个去处理（ensureFullscreen）。屏没了返回 false。
     * 无障碍只报看得见的窗口：被盖住的这次处理不了，等它重新露出来时还会走到这里。
     */
    private boolean checkGlassesWindows() {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return false;
        for (AccessibilityWindowInfo w : wins) {
            int wid = w.getId();
            if (fsInFlight.contains(wid) || isDone(w)) continue;
            String pkg = pkgOf(w);
            if (pkg == null) continue;
            if (!isUserApp(pkg) && !pkg.equals(getPackageName())) continue;
            if (isUserApp(pkg)) glassesPkgs.add(pkg);
            fsInFlight.add(wid);
            Log.d(TAG, "new window " + pkg + " win=" + wid);
            h.postDelayed(() -> ensureFullscreen(wid, pkg, 0, 0), 700);
        }
        return true;
    }

    private List<AccessibilityWindowInfo> glassesWindows() {
        if (glassesId == -1) return null;
        SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
        return all.get(glassesId);
    }

    /** 这个窗口确认过全屏、而且尺寸没变 */
    private boolean isDone(AccessibilityWindowInfo w) {
        Rect done = fsDone.get(w.getId());
        if (done == null) return false;
        Rect now = new Rect();
        w.getBoundsInScreen(now);
        return done.equals(now);
    }

    private AccessibilityWindowInfo windowById(int id) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) if (w.getId() == id) return w;
        return null;
    }

    private Rect fullRect() {
        Display d = dm.getDisplay(glassesId);
        Point p = new Point();
        if (d != null) d.getRealSize(p); else p.set(1920, 1080);
        return new Rect(0, 0, p.x, p.y);
    }

    private static boolean nearlyFull(Rect r, Rect full) {
        return r.width() >= full.width() * 0.95 && r.height() >= full.height() * 0.90;
    }

    private String pkgOf(AccessibilityWindowInfo w) {
        if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return null;
        AccessibilityNodeInfo root = w.getRoot();
        if (root == null || root.getPackageName() == null) return null;
        return root.getPackageName().toString();
    }

    private boolean isUserApp(String pkg) {
        if (pkg.equals(getPackageName())) return false;
        if (pkg.equals("com.android.launcher") || pkg.startsWith("com.android.systemui")) return false;
        // ColorOS 自家的系统弹框（关联启动确认、权限框等）不最大化、不记录
        if (pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.") || pkg.startsWith("com.heytap.")) return false;
        return getPackageManager().getLaunchIntentForPackage(pkg) != null;
    }

    static final String MAXIMIZE_ID = "com.android.systemui:id/maximize_window";
    static final String CAPTION_ID = "com.android.systemui:id/caption";

    /** 窗口标题栏：SystemUI 画的那一条（←、最小化、最大化/还原、关闭） */
    private static final class Caption {
        final Rect bounds = new Rect();
        final Rect button = new Rect();     // 中间的最大化/还原键
        boolean spansDisplay(Rect full) { return bounds.left <= full.left + 4 && bounds.right >= full.right - 4; }
    }

    /**
     * 属于这个 App 窗口的标题栏：顶边和 App 窗口顶边对齐、横向盖住 App 窗口的中线。
     * 干净全屏时标题栏横跨整块屏（竖屏 App 加了黑边也是）；小窗、或「全屏+旧尺寸」时和窗口一样宽。
     */
    private Caption captionFor(Rect wb) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return null;
        Caption best = null;
        int bestScore = Integer.MAX_VALUE;
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || root.getPackageName() == null
                    || !root.getPackageName().toString().startsWith("com.android.systemui")) continue;
            List<AccessibilityNodeInfo> btns = root.findAccessibilityNodeInfosByViewId(MAXIMIZE_ID);
            if (btns == null) continue;
            for (AccessibilityNodeInfo b : btns) {
                Caption c = new Caption();
                b.getBoundsInScreen(c.button);
                AccessibilityNodeInfo bar = b;
                for (int i = 0; i < 6 && bar != null && !CAPTION_ID.equals(bar.getViewIdResourceName()); i++) bar = bar.getParent();
                if (bar != null) bar.getBoundsInScreen(c.bounds); else w.getBoundsInScreen(c.bounds);
                if (wb.centerX() < c.bounds.left || wb.centerX() > c.bounds.right) continue;
                int dTop = Math.abs(c.bounds.top - wb.top);
                if (dTop > 120) continue;
                int score = dTop + Math.abs(c.bounds.left - wb.left) + Math.abs(c.bounds.right - wb.right);
                if (score < bestScore) { bestScore = score; best = c; }
            }
        }
        return best;
    }

    /**
     * 把眼镜上这个 App 的任务弄成「干净的全屏」：点标题栏中间的键，直到标题栏横跨整块屏。
     *  小窗 → 点 1 次；从手机挪过来的「全屏 + 旧尺寸」→ 点 2 次（先变小窗，再全屏时系统清掉旧尺寸）。
     * 用注入的真实点击（无障碍 ACTION_CLICK 点不动「还原」），所以每次点之前都确认它是眼镜上最上层的
     * App 窗口——否则这一下可能落到刚盖上来的别的 App 上。
     * 标题栏按钮没有描述文字、两种状态下无障碍属性完全一样，分不出此刻是「最大化」还是「还原」，只能看标题栏宽度。
     * 盲区：占满整屏的小窗（标题栏也横跨整屏）。新开的小窗默认不会占满，只有旧版用 setLaunchBounds(1920x1080)
     * 打开过的 App 被系统记住了这个尺寸——这种要一次性用 am task resize 把小窗尺寸改小，见 tools/glasses-sim.sh fix-legacy。
     */
    private void ensureFullscreen(int windowId, String pkg, int clicks, int attempt) {
        if (glassesId == -1 || exited()) { fsInFlight.remove(windowId); return; }
        if (windowById(windowId) == null) {                         // 被盖住或关掉了：露出来时再处理
            fsInFlight.remove(windowId);
            finishPkg(pkg);
            return;
        }
        if (Shell.ready() && !pkg.equals(getPackageName())) {       // 增强模式：先用 am stack list 看任务本身
            int g = glassesId;
            fsExec.execute(() -> {
                Shell.StuckTask t = Shell.taskOn(pkg, g);
                h.post(() -> { if (g == glassesId) fullscreenStep(windowId, pkg, clicks, attempt, t, true); });
            });
            return;
        }
        fullscreenStep(windowId, pkg, clicks, attempt, null, false);
    }

    /**
     * ensureFullscreen 的一步。haveShell = 查过 am stack list（t 是查到的任务，可能为 null）。
     * 判断：
     *  - 查过 shell：任务不是小窗、铺满眼镜屏，并且（眼镜屏默认全屏时）没有残留的标题栏；
     *  - 没查：眼镜屏默认全屏时没有标题栏就算好；否则标题栏横跨整屏才算好（老办法）。
     * 动作只用系统自己的路：点标题栏的最大化（SystemUI 自己做，画面跟着对），或者 am start 改成小窗。
     * （2026-11-15 试过让小服务直接发 WindowContainerTransaction 改全屏：窗口管理里是全屏了，
     *   但 ColorOS 的过渡动画没接住，画面停在原来小窗的位置——不要这么做。）
     */
    private void fullscreenStep(int windowId, String pkg, int clicks, int attempt, Shell.StuckTask t, boolean haveShell) {
        if (glassesId == -1 || exited()) { fsInFlight.remove(windowId); return; }
        AccessibilityWindowInfo app = windowById(windowId);
        if (app == null) { fsInFlight.remove(windowId); finishPkg(pkg); return; }
        Rect wb = new Rect();
        app.getBoundsInScreen(wb);
        Rect full = fullRect();
        Caption c = captionFor(wb);
        // 有 shell 时核对标题栏是不是这个任务自己的（别把盖在上面的小窗的标题栏算到它头上）：
        // 小窗的标题栏和任务一样宽；全屏任务残留的标题栏横跨整屏
        if (c != null && haveShell && t != null) {
            boolean own = "freeform".equals(t.mode)
                    ? Math.abs(c.bounds.left - t.bounds.left) <= 4 && Math.abs(c.bounds.right - t.bounds.right) <= 4
                    : c.spansDisplay(full);
            if (!own) c = null;
        }
        Log.d(TAG, "fs? " + pkg + " win=" + windowId + " " + wb.toShortString() + " caption="
                + (c == null ? "null" : c.bounds.toShortString()) + (haveShell ? " task=" + t : "")
                + " top=" + topAppPkg() + " clicks=" + clicks + " try=" + attempt);
        boolean clean;
        if (haveShell && t != null) clean = t.cleanFull(full.width(), full.height()) && !(glassesFs && c != null);
        else clean = glassesFs ? c == null : c != null && c.spansDisplay(full);
        //（眼镜屏默认全屏、又没有 shell 时分不出「全屏 + 旧尺寸」，只能当它好了，拔出后的修复会兜底）
        if (clean) {
            markFullscreen(windowId, pkg, wb, clicks);
            return;
        }
        if (clicks >= 4) {
            lastEvent = pkg + " 处理了 4 次还不是干净全屏" + (t != null ? "：" + t : "");
            logEvent(lastEvent);
            atRisk.add(pkg);
            fsDone.put(windowId, wb);
            fsInFlight.remove(windowId);
            finishPkg(pkg);
            return;
        }
        if (c != null && isTopApp(pkg)) {
            boolean ok = tapGlasses(c.button.centerX(), c.button.centerY());
            Log.i(TAG, "全屏 " + pkg + " 第 " + (clicks + 1) + " 次 window=" + wb.toShortString()
                    + " caption=" + c.bounds.toShortString() + (ok ? "" : " 注入失败"));
            h.postDelayed(() -> ensureFullscreen(windowId, pkg, clicks + 1, 0), 1200);
            return;
        }
        // 没有标题栏可点：小窗的标题栏跑到屏外了 → 拉回屏里；眼镜屏默认全屏时「全屏 + 旧尺寸」本来就没有标题栏
        // → am start 先改成小窗，标题栏出来再点最大化。等两轮，标题栏可能只是还没画出来。
        if (c == null && haveShell && t != null && attempt >= 2) {
            int g = glassesId, w = full.width(), hh = full.height();
            boolean ff = "freeform".equals(t.mode);
            String comp = t.component;
            fsExec.execute(() -> {
                if (ff) Shell.fitOnDisplay(pkg, g, w, hh);
                else if (Shell.safe(comp)) Shell.run("am start --display " + g + " --windowingMode 5 -n " + comp);
            });
            Log.i(TAG, "全屏 " + pkg + " 没有标题栏可点 → " + (ff ? "小窗拉回屏里" : "先改成小窗") + " " + t);
            h.postDelayed(() -> ensureFullscreen(windowId, pkg, clicks + 1, 0), 1000);
            return;
        }
        if (attempt < 8) {
            h.postDelayed(() -> ensureFullscreen(windowId, pkg, clicks, attempt + 1), 500);
        } else {
            Log.w(TAG, pkg + (c == null ? " 没找到标题栏 " : " 一直不在最上层（最上层是 " + topAppPkg() + "）")
                    + wb.toShortString());
            fsInFlight.remove(windowId);
            finishPkg(pkg);
        }
    }

    /** 确认是干净全屏了：记下来，这个窗口尺寸不变就不再处理 */
    private void markFullscreen(int windowId, String pkg, Rect wb, int fixes) {
        if (fixes > 0) { lastEvent = "已全屏 " + pkg + "（处理了 " + fixes + " 次）"; logEvent(lastEvent); }
        fsDone.put(windowId, wb);
        fsInFlight.remove(windowId);
        atRisk.remove(pkg);
        finishPkg(pkg);
        // 映射类 App（微信、抖音）被别的路径开到了眼镜上：现在是干净全屏，挪回手机不会卡尺寸 → 挪回去并映射
        if (isMirrorApp(pkg) && !restoring && !directTouch) {
            lastEvent = pkg + " 开到了眼镜上，挪回手机并映射";
            logEvent(lastEvent);
            h.postDelayed(() -> openMirrored(pkg, null), 200);
        }
    }

    /** 记下眼镜上哪些 App 不是干净全屏（拔出时会卡）。看不见的窗口无障碍不报，保留上次的判断。 */
    private void updateRisk() {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        Rect full = fullRect();
        Set<String> visible = new HashSet<>(), risky = new HashSet<>();
        for (AccessibilityWindowInfo w : wins) {
            String pkg = pkgOf(w);
            if (pkg == null || !isUserApp(pkg)) continue;
            visible.add(pkg);
            Rect wb = new Rect();
            w.getBoundsInScreen(wb);
            Caption c = captionFor(wb);
            if (c != null && (glassesFs || !c.spansDisplay(full))) risky.add(pkg);   // 默认全屏的屏上有标题栏 = 小窗
        }
        atRisk.removeIf(p -> visible.contains(p) && !risky.contains(p));
        atRisk.addAll(risky);
    }

    /** 眼镜上最上层的 App 窗口属于哪个包（标题栏是 SystemUI 的应用窗口、层级最高，不算） */
    private String topAppPkg() { return glassesId == -1 ? null : topPkgOn(glassesId); }

    /** 某块屏上最上层的 App 窗口属于哪个包 */
    private String topPkgOn(int displayId) {
        List<AccessibilityWindowInfo> wins = getWindowsOnAllDisplays().get(displayId);
        if (wins == null) return null;
        // 每个窗口只取一次包名：窗口随时会消失，第二次取可能就是 null（2026-11-15 插眼镜时在这里崩过一次）
        AccessibilityWindowInfo top = null;
        String topPkg = null;
        for (AccessibilityWindowInfo w : wins) {
            String p = pkgOf(w);
            if (p == null || p.startsWith("com.android.systemui")) continue;
            if (top == null || w.getLayer() > top.getLayer()) { top = w; topPkg = p; }
        }
        return topPkg;
    }

    private boolean isTopApp(String pkg) { return pkg.equals(topAppPkg()); }

    /** 任务栏用：眼镜上最上层的 App */
    String topGlassesPkg() { return topAppPkg(); }

    private boolean tapGlasses(float x, float y) {
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(x, y);
        return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                .setDisplayId(glassesId)
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 40))
                .build(), null, null);
    }

    // ---------------- 会话：记录与恢复 ----------------

    static final int MAX_SESSION = 8;

    /** 读出 session：pkg → 记录，按「最久没在最上面」到「最近在最上面」排 */
    private List<JSONObject> loadSession() {
        List<JSONObject> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs().getString("session", "[]"));
            for (int i = 0; i < arr.length(); i++) list.add(arr.getJSONObject(i));
        } catch (Exception ignored) { }
        return list;
    }

    private void saveSession(List<JSONObject> list) {
        while (list.size() > MAX_SESSION) list.remove(0);
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        String json = arr.toString();
        if (!json.equals(prefs().getString("session", ""))) {
            prefs().edit().putString("session", json).apply();
            Log.i(TAG, "session " + json);
        }
    }

    private static int indexOf(List<JSONObject> list, String pkg) {
        for (int i = 0; i < list.size(); i++) if (pkg.equals(list.get(i).optString("pkg"))) return i;
        return -1;
    }

    /**
     * 累积记录：系统只汇报「看得见」的窗口，铺满的 App 会把下面的挡住，
     * 所以这里只增不减——看得见的更新位置并按层级挪到末尾（=最近在上面），看不见的保留。
     * 只有点标题栏 ✕ 关掉（onCaptionClose）才删除。
     */
    private void snapshot() {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;    // 屏已经没了：不写
        List<AccessibilityWindowInfo> sorted = new ArrayList<>(wins);
        sorted.sort((a, b) -> Integer.compare(a.getLayer(), b.getLayer()));   // 底层在前
        Rect full = fullRect();
        List<JSONObject> session = loadSession();
        // 映射类 App（微信、抖音）不在眼镜上恢复，也不进任务栏，记下来只会挤掉真正的眼镜 App（最多记 8 个）
        session.removeIf(o -> isMirrorApp(o.optString("pkg")));
        for (AccessibilityWindowInfo w : sorted) {
            String pkg = pkgOf(w);
            if (pkg == null || !isUserApp(pkg) || isMirrorApp(pkg)) continue;
            Rect r = new Rect();
            w.getBoundsInScreen(r);
            if (r.isEmpty()) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("pkg", pkg);
                o.put("l", r.left); o.put("t", r.top); o.put("r", r.right); o.put("b", r.bottom);
                o.put("full", nearlyFull(r, full));
                int i = indexOf(session, pkg);
                if (i >= 0) session.remove(i);
                session.add(o);
            } catch (Exception ignored) { }
        }
        saveSession(session);
    }

    /** 点了标题栏的 ✕：标题栏是 SystemUI 的独立窗口，紧贴在它所属 App 窗口的顶上 */
    private void onCaptionClose(AccessibilityNodeInfo src) {
        Rect cb = new Rect();
        src.getBoundsInScreen(cb);
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        String best = null;
        int bestDist = Integer.MAX_VALUE;
        for (AccessibilityWindowInfo w : wins) {
            String pkg = pkgOf(w);
            if (pkg == null || !isUserApp(pkg)) continue;
            Rect r = new Rect();
            w.getBoundsInScreen(r);
            if (cb.centerX() < r.left || cb.centerX() > r.right) continue;
            int d = Math.abs(cb.centerY() - r.top);
            if (d < bestDist && d < 120) { bestDist = d; best = pkg; }
        }
        if (best == null) return;
        List<JSONObject> session = loadSession();
        int i = indexOf(session, best);
        if (i >= 0) { session.remove(i); saveSession(session); }
        atRisk.remove(best);
        lastEvent = "关闭了 " + best + "，不再恢复";
        logEvent(lastEvent);
    }

    /**
     * 按「最久 → 最近」的顺序一个一个打开：开一个、等它变成干净全屏，再开下一个。
     * 一起开的话后开的会盖住先开的，正在点标题栏的那个会被挡住，注入的点击也可能落到别的 App 上。
     */
    void restore(int id) {
        String json = prefs().getString("session", "[]");
        JSONArray arr;
        try { arr = new JSONArray(json); } catch (Exception e) { arr = new JSONArray(); }
        if (arr.length() == 0) { lastEvent = "眼镜模式（没有上次的窗口）"; return; }
        restoring = true;
        restoreQueue.clear();
        // 插上秒开：只恢复最后在用的那一个（session 末尾 = 最近在最上面），其余的在桌面「最近」和任务栏里，点到才开。
        // 以前全部恢复：7 个 App 每个要点两下最大化，近 30 秒，眼镜里窗口一个个闪。
        for (int i = arr.length() - 1; i >= 0 && restoreQueue.isEmpty(); i--) {
            JSONObject o = arr.optJSONObject(i);
            String p = o == null ? "" : o.optString("pkg");
            if (!p.isEmpty() && !isMirrorApp(p) && getPackageManager().getLaunchIntentForPackage(p) != null) {
                restoreQueue.add(p);                                       // 映射类 App 留在手机上，不挪到眼镜
            }
        }
        restoreTotal = restoreQueue.size();
        h.postDelayed(this::restoreNext, 400);
    }

    private final java.util.ArrayDeque<String> restoreQueue = new java.util.ArrayDeque<>();
    private String restoringPkg;
    private int restoreTotal;
    private final Runnable restoreTimeout = () -> {
        Log.w(TAG, "restore 等太久，跳过 " + restoringPkg);
        restoreNext();
    };

    private void restoreNext() {
        h.removeCallbacks(restoreTimeout);
        restoringPkg = null;
        String pkg = glassesId == -1 ? null : restoreQueue.poll();
        if (pkg == null) {
            restoreQueue.clear();
            if (restoring && glassesId != -1) {
                lastEvent = "已恢复上次的窗口";
                h.postDelayed(this::snapshot, 800);
                h.removeCallbacks(riskCheck);
                h.postDelayed(riskCheck, 1500);
            }
            restoring = false;
            return;
        }
        restoringPkg = pkg;
        launchOn(pkg, glassesId, null);
        h.postDelayed(restoreTimeout, 10000);
        h.postDelayed(() -> pollRestoreTarget(pkg, 0), 700);
    }

    /** 恢复时主动去眼镜上找刚打开的 App 窗口，不靠窗口事件：已经全屏的直接下一个，没全屏的马上处理 */
    private void pollRestoreTarget(String pkg, int n) {
        if (!pkg.equals(restoringPkg)) return;
        AccessibilityWindowInfo w = visibleWindowOf(pkg);
        if (w != null) {
            int id = w.getId();
            if (isDone(w)) { finishPkg(pkg); return; }
            if (!fsInFlight.contains(id)) { fsInFlight.add(id); ensureFullscreen(id, pkg, 0, 0); }
            return;                                  // 正在处理的，处理完会调 finishPkg
        }
        if (n < 12) h.postDelayed(() -> pollRestoreTarget(pkg, n + 1), 700);
        else Log.w(TAG, "restore 没在眼镜上看到 " + pkg + " 的窗口，最上层是 " + topAppPkg());
    }

    private AccessibilityWindowInfo visibleWindowOf(String pkg) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) if (pkg.equals(pkgOf(w))) return w;
        return null;
    }

    /** ensureFullscreen 处理完某个包（全屏了 / 放弃 / 被盖住）：恢复中就接着开下一个 */
    private void finishPkg(String pkg) {
        if (pkg.equals(restoringPkg)) {
            restoringPkg = null;
            h.removeCallbacks(restoreTimeout);
            h.postDelayed(this::restoreNext, 300);
        }
    }

    private void launchOn(String pkg, int displayId, Rect bounds) {
        if (displayId != glassesId) return;
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return;
        Log.i(TAG, "restore " + pkg);
        launchOnGlasses(i.getComponent());
    }

    // ---------------- 映射：微信这类 App 留在手机上跑，把手机画面映射到眼镜 ----------------
    //  微信按手机主屏的 480 dpi 画界面，直接开在眼镜上会放大三倍；映射过去就是正常的手机样子。
    //  映射期间手机「直接触摸」：撤黑屏和触控板，屏幕调到最暗但亮着，右上角一个「返回眼镜」。

    /**
     * 默认映射名单：微信（在眼镜上画得太大）、抖音（在手机上直接划最顺手，眼镜上还会开透明浮层挡住 GlassDesk）、
     * 美团（RN 页面字号按手机主屏 480 dpi 算、排版按所在屏算，开在眼镜上字比格子大、被切掉；
     * 2026-11-15 实测眼镜 213/160 dpi 都切字。我选了直接用手机主屏，不用虚拟屏窗口）
     */
    static final Set<String> DEFAULT_MIRROR = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.tencent.mm", "com.ss.android.ugc.aweme", "com.sankuai.meituan"));

    Set<String> mirrorPkgs() {
        // 改过名单的（存了 mirror_pkgs）也补上美团一次；之后在主页里去掉就不再加回来
        if (!prefs().getBoolean("mirror_add_meituan", false)) {
            Set<String> cur = prefs().getStringSet("mirror_pkgs", null);
            SharedPreferences.Editor ed = prefs().edit().putBoolean("mirror_add_meituan", true);
            if (cur != null && !cur.contains("com.sankuai.meituan")) {
                Set<String> n = new HashSet<>(cur);
                n.add("com.sankuai.meituan");
                ed.putStringSet("mirror_pkgs", n);
            }
            ed.apply();
        }
        return prefs().getStringSet("mirror_pkgs", DEFAULT_MIRROR);
    }

    boolean isMirrorApp(String pkg) { return pkg != null && mirrorPkgs().contains(pkg); }

    private boolean directTouch = false;
    private View dimView, backBtn;
    private Runnable pendingPhoneLaunch;

    /**
     * 在手机上打开 pkg（或执行 launchOnPhone，比如通知的跳转），并把手机画面映射到眼镜。
     * pkg 为 null：不打开任何 App，直接映射手机现在的画面（眼镜胶囊上的「📱 手机」）。
     */
    void openMirrored(String pkg, Runnable launchOnPhone) {
        if (glassesId == -1 || exited()) return;
        if (pkg != null && launchOnPhone == null && isWindowApp(pkg) && Server.alive()) { openInWindow(pkg, null); return; }
        Runnable launch = launchOnPhone != null ? launchOnPhone : pkg == null ? () -> { } : () -> launchOnPhone(pkg);
        enterDirectTouch();
        if (MirrorService.instance != null) {
            launch.run();
            showMirrorWindow();
        } else {
            pendingPhoneLaunch = launch;                 // 授权完再打开，免得被授权框盖住
            try {
                Intent i = new Intent(this, MirrorConsentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ActivityOptions o = ActivityOptions.makeBasic();
                o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
                startActivity(i, o.toBundle());
            } catch (Exception e) {
                Log.w(TAG, "consent failed " + e);
                backToGlasses();
            }
        }
        lastEvent = "映射 " + pkg;
        logEvent(lastEvent);
    }

    // ---------------- 眼镜上的 App 窗口（虚拟屏）：微信 ----------------
    //  shell 小服务在跑时，微信不再映射手机屏，而是放进一块虚拟屏、在眼镜上开成独立窗口，用触控板操作，手机不亮。
    //  小服务不在时退回映射。抖音仍然映射（要在手机上直接划）。

    static final Set<String> DEFAULT_WINDOW = new java.util.HashSet<>(java.util.Collections.singletonList("com.tencent.mm"));

    Set<String> windowPkgs() { return prefs().getStringSet("window_pkgs", DEFAULT_WINDOW); }

    /**
     * 横屏铺满的眼镜窗口：飞书。聊天这些原生界面在眼镜大屏上好用，但审批、汇报、日报这些网页/小程序
     * 不管开在哪块屏上都按手机密度（3 倍）排版，直接开在眼镜上字大两倍多、排不下（2026-11-16 实测）。
     * 放进按手机密度画、再缩小铺满眼镜的虚拟屏：原生界面还是宽屏，网页是一条手机宽的竖栏，都正常。
     * 不能等网页出现了再挪进去：任务换屏时飞书的网页页面会被重建，一重建就自己关了（2026-11-16 试过）。
     */
    static final Set<String> DEFAULT_WIDE_WINDOW = new java.util.HashSet<>(java.util.Collections.singletonList("com.ss.android.lark"));

    Set<String> wideWindowPkgs() { return prefs().getStringSet("window_wide_pkgs", DEFAULT_WIDE_WINDOW); }

    boolean isWideWindowApp(String pkg) { return pkg != null && wideWindowPkgs().contains(pkg); }

    boolean isWindowApp(String pkg) { return pkg != null && (windowPkgs().contains(pkg) || isWideWindowApp(pkg)); }

    /** 在眼镜的 App 窗口里打开 pkg；onDisplay 拿到虚拟屏 id 后执行（通知跳到某条消息用），可以为 null */
    void openInWindow(String pkg, java.util.function.IntConsumer onDisplay) {
        if (glassesId == -1 || exited()) return;
        if (!Server.alive()) { openMirrored(pkg, null); return; }
        if (directTouch) backToGlasses();
        try {
            Intent i = new Intent(this, AppWindowActivity.class).putExtra(AppWindowActivity.EXTRA_PKG, pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(glassesId);
            startActivity(i, o.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "app window failed " + e);
            openMirrored(pkg, null);
            return;
        }
        if (onDisplay != null) waitForWindow(onDisplay, 0);
        logEvent("眼镜窗口打开 " + pkg);
    }

    private void waitForWindow(java.util.function.IntConsumer onDisplay, int n) {
        AppWindowActivity w = AppWindowActivity.instance;
        if (w != null && w.displayId() >= 0) { w.runOnVirtualDisplay(() -> onDisplay.accept(w.displayId())); return; }
        if (n < 30) h.postDelayed(() -> waitForWindow(onDisplay, n + 1), 200);
    }

    /** 用 shell 把 pkg 开到某块屏（App 窗口的虚拟屏）上；手机上已经在跑的会整个挪过去 */
    void launchOnDisplay(String pkg, int displayId, Runnable done) {
        Intent li = getPackageManager().getLaunchIntentForPackage(pkg);
        String comp = li == null || li.getComponent() == null ? null : li.getComponent().flattenToShortString();
        if (comp == null || !Shell.safe(comp)) return;
        Display vd = dm.getDisplay(displayId);
        Point size = new Point();
        if (vd != null) vd.getRealSize(size);
        new Thread(() -> {
            String out = Shell.run("am start --display " + displayId + " -f 0x10200000"
                    + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n " + comp);
            Log.i(TAG, "open " + comp + " on display " + displayId + " → " + (out == null ? "null" : out.trim()));
            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
            if (size.x > 0) logEvent("眼镜窗口 " + pkg + (Shell.fillDisplay(pkg, displayId, size.x, size.y) ? " 已铺满" : " 没能铺满"));
            if (done != null) h.post(done);
        }, "glassdesk-launchvd").start();
    }

    /** App 窗口关了、虚拟屏放掉以后：App 回到手机，尺寸不对就修（和拔眼镜一样） */
    void repairAfterWindow(String pkg) {
        if (pkg == null || !Shell.trusted()) return;
        Display d0 = dm.getDisplay(Display.DEFAULT_DISPLAY);
        Point ps = new Point();
        if (d0 != null) d0.getRealSize(ps); else ps.set(1080, 2376);
        int w = Math.min(ps.x, ps.y), hh = Math.max(ps.x, ps.y);
        new Thread(() -> {
            try { Thread.sleep(800); } catch (InterruptedException ignored) { }
            for (Shell.StuckTask t : Shell.findStuck(java.util.Collections.singleton(pkg), w, hh)) {
                logEvent("眼镜窗口关了，" + pkg + (Shell.repair(t, w, hh) ? " 回手机修好" : " 回手机修不好，已移除"));
            }
        }, "glassdesk-winrepair").start();
    }

    private void closeAppWindow() {
        AppWindowActivity w = AppWindowActivity.instance;
        if (w != null) { w.markClosing(); w.finishAndRemoveTask(); }
    }

    private void launchOnPhone(String pkg) {
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
        try { startActivity(i, o.toBundle()); } catch (Exception e) { Log.w(TAG, "phone launch failed " + e); }
    }

    /** MirrorService 拿到授权 */
    void onMirrorReady() {
        h.post(() -> {
            Runnable r = pendingPhoneLaunch;
            pendingPhoneLaunch = null;
            if (r != null) r.run();
            if (directTouch) showMirrorWindow();
        });
    }

    /** 用户在授权框里点了取消 */
    void onMirrorDenied() {
        h.post(() -> {
            pendingPhoneLaunch = null;
            lastEvent = "没有授权屏幕映射";
            logEvent(lastEvent);
            backToGlasses();
        });
    }

    /** 映射被停掉（系统、用户在通知里停止，或拔眼镜） */
    void onMirrorStopped() {
        h.post(() -> { if (directTouch) backToGlasses(); });
    }

    private void showMirrorWindow() {
        if (glassesId == -1) return;
        try {
            Intent i = new Intent(this, MirrorActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(glassesId);
            startActivity(i, o.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "mirror window failed " + e);
        }
    }

    /** 手机进入直接触摸：撤黑屏和触控板，屏幕最暗但亮着（触摸穿透给手机上的 App），放一个可拖动的悬浮球 */
    private void enterDirectTouch() {
        if (directTouch) return;
        directTouch = true;
        hideBlackout();
        if (!Settings.canDrawOverlays(this)) return;
        Context wc = createDisplayContext(dm.getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        WindowManager wm = wc.getSystemService(WindowManager.class);
        dimView = new View(wc);
        WindowManager.LayoutParams dlp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSPARENT);
        dlp.screenBrightness = 0.05f;
        dlp.setTitle("GlassDeskDim");
        View ball = buildMirrorBall(wc, wm);
        WindowManager.LayoutParams blp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        blp.gravity = Gravity.TOP | Gravity.START;
        Rect screen = wm.getCurrentWindowMetrics().getBounds();
        blp.x = prefs().getInt("ball_x", 0);
        blp.y = prefs().getInt("ball_y", Math.round(screen.height() * 0.45f));
        blp.setTitle("GlassDeskBall");
        ballLp = blp;
        try {
            wm.addView(dimView, dlp);
            wm.addView(ball, blp);
            backBtn = ball;
            directWm = wm;
            startDirectTouchGuards();
            setTouchDots(true);
        } catch (Exception e) {
            Log.e(TAG, "direct touch overlay failed", e);
        }
    }

    // ---------------- 映射时的悬浮球 ----------------
    //  不能放状态栏：ColorOS 投放时把状态栏那一条屏蔽掉（眼镜里看不到），而且系统状态栏盖在所有悬浮层上面，点不到。
    //  放在内容区又会压住 App 自己的按钮，所以做成可拖动的小圆球：默认贴左边缘中间（抖音的按钮在右边），
    //  哪里碍事就拖走，位置记住。悬浮层会被映射进眼镜（实测），看着眼镜就能点。
    //  点一下展开面板，按「在哪儿跑」分组，一个面板在手机和眼镜之间任意跳：
    //    操作：👓 回到眼镜 · 👓 移出映射（手机上正开着映射 App 时；有它时下一行才是 🏠 手机桌面 · 🔔 通知）
    //    手机上：映射名单里的 App（点了在手机上切过去，留在映射里）
    //    眼镜上：最近在眼镜上用过的 App（点了回到眼镜并打开它）
    //  6 秒不点自动收起。

    private WindowManager.LayoutParams ballLp;
    private android.widget.LinearLayout ballMenu;
    private Context ballCtx;
    private int ballHomeX;
    private final Runnable collapseBall = () -> setBallExpanded(false);

    private View buildMirrorBall(Context wc, WindowManager wm) {
        ballCtx = wc;
        float dp = wc.getResources().getDisplayMetrics().density;
        int size = Math.round(46 * dp);
        android.widget.LinearLayout root = new android.widget.LinearLayout(wc);
        root.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.TOP);
        // 球的窗口收「外面」的按下（FLAG_WATCH_OUTSIDE_TOUCH）：拿不到位置，只用来知道「你还在碰手机」，给闲置超时用
        root.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) lastDirectTouch = System.currentTimeMillis();
            return false;
        });

        TextView ball = new TextView(wc);
        ball.setText("👓");
        ball.setTextSize(20);
        ball.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable bb = new android.graphics.drawable.GradientDrawable();
        bb.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        bb.setColor(0xB3333333);
        bb.setStroke(Math.round(1.5f * dp), 0x80FFFFFF);
        ball.setBackground(bb);
        root.addView(ball, new android.widget.LinearLayout.LayoutParams(size, size));

        ballMenu = new android.widget.LinearLayout(wc);
        ballMenu.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(10 * dp);
        ballMenu.setPadding(pad, pad, pad, pad);
        android.graphics.drawable.GradientDrawable mb = new android.graphics.drawable.GradientDrawable();
        mb.setCornerRadius(18 * dp);
        mb.setColor(0xEE2A2A2A);
        ballMenu.setBackground(mb);
        ballMenu.setVisibility(View.GONE);
        android.widget.LinearLayout.LayoutParams mlp = new android.widget.LinearLayout.LayoutParams(-2, -2);
        mlp.leftMargin = Math.round(8 * dp);
        root.addView(ballMenu, mlp);

        // 按住拖动挪位置（松手记住）；轻点展开/收起
        ball.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy;
            int ox, oy;
            boolean drag;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (ballLp == null || directWm == null || backBtn == null) return false;
                lastDirectTouch = System.currentTimeMillis();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ox = ballLp.x; oy = ballLp.y; drag = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                        if (!drag && Math.hypot(dx, dy) > 12 * dp) { drag = true; setBallExpanded(false); }
                        if (drag) {
                            Rect b = directWm.getCurrentWindowMetrics().getBounds();
                            ballLp.x = Math.max(0, Math.min(b.width() - size, Math.round(ox + dx)));
                            ballLp.y = Math.max(0, Math.min(b.height() - size, Math.round(oy + dy)));
                            try { directWm.updateViewLayout(backBtn, ballLp); } catch (Exception ignored) { }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (drag) prefs().edit().putInt("ball_x", ballLp.x).putInt("ball_y", ballLp.y).apply();
                        else setBallExpanded(ballMenu.getVisibility() != View.VISIBLE);
                        return true;
                }
                return false;
            }
        });
        return root;
    }

    /** 每次展开都重建面板，「眼镜上」那一行跟着最近用过的变 */
    private void fillBallMenu() {
        if (ballMenu == null || ballCtx == null) return;
        Context wc = ballCtx;
        float dp = wc.getResources().getDisplayMetrics().density;
        int icon = Math.round(40 * dp), gap = Math.round(6 * dp);
        ballMenu.removeAllViews();
        android.content.pm.PackageManager pm = getPackageManager();

        android.widget.LinearLayout ops = ballRow(wc);
        ops.addView(ballChip(wc, "👓 回到眼镜", this::backToGlasses));
        // 和眼镜顶栏的「📲 加入映射」成对：手机上正开着的映射 App，加错了（或者它在眼镜上其实正常）就点。
        // 手机屏只有 360dp 宽、球还占一块，四个放一行挤不下 → 有它时「桌面、通知」挪到下一行
        String cur = topPkgOn(Display.DEFAULT_DISPLAY);
        android.widget.LinearLayout ops2 = ops;
        if (cur != null && mirrorPkgs().contains(cur)) {
            ops.addView(ballChip(wc, "👓 移出映射", () -> removeFromMirror(cur)));
            ballMenu.addView(ops);
            ops2 = ballRow(wc);
        }
        ops2.addView(ballChip(wc, "🏠 手机桌面", () -> { setBallExpanded(false); goPhoneHome(); }));
        ops2.addView(ballChip(wc, "🔔 通知", () -> { backToGlasses(); openLauncherOn("通知"); }));
        ballMenu.addView(ops2);

        List<String> phone = new ArrayList<>(mirrorPkgs());
        java.util.Collections.sort(phone);
        addBallAppRow(wc, pm, "手机上", phone, icon, gap, pkg -> { setBallExpanded(false); launchOnPhone(pkg); });

        List<String> glasses = new ArrayList<>();
        for (String p : recentPkgs()) if (!isMirrorApp(p) && glasses.size() < 6) glasses.add(p);
        addBallAppRow(wc, pm, "眼镜上", glasses, icon, gap, pkg -> { backToGlasses(); bringToFront(pkg); });
    }

    private android.widget.LinearLayout ballRow(Context wc) {
        android.widget.LinearLayout r = new android.widget.LinearLayout(wc);
        r.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private TextView ballChip(Context wc, String text, Runnable r) {
        float dp = wc.getResources().getDisplayMetrics().density;
        TextView t = new TextView(wc);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        int p = Math.round(8 * dp);
        t.setPadding(p, p, p, p);
        t.setOnClickListener(v -> r.run());
        return t;
    }

    private void addBallAppRow(Context wc, android.content.pm.PackageManager pm, String title, List<String> pkgs,
                               int icon, int gap, java.util.function.Consumer<String> onTap) {
        android.widget.LinearLayout row = ballRow(wc);
        int added = 0;
        for (String pkg : pkgs) {
            android.graphics.drawable.Drawable d;
            try { d = pm.getApplicationIcon(pkg); } catch (Exception e) { continue; }   // 没装就不放
            android.widget.ImageView iv = new android.widget.ImageView(wc);
            iv.setImageDrawable(d);
            iv.setPadding(gap / 2, gap / 2, gap / 2, gap / 2);
            iv.setOnClickListener(v -> onTap.accept(pkg));
            row.addView(iv, new android.widget.LinearLayout.LayoutParams(icon + gap, icon + gap));
            added++;
        }
        if (added == 0) return;
        TextView label = new TextView(wc);
        label.setText(title);
        label.setTextColor(0xFF9AA0A6);
        label.setTextSize(12);
        label.setPadding(gap, gap, 0, 0);
        ballMenu.addView(label);
        ballMenu.addView(row);
    }

    /** 展开时整块面板要放得下：靠右/靠下时先挪进屏幕，收起再挪回球原来的位置 */
    private void setBallExpanded(boolean on) {
        if (ballMenu == null || ballLp == null || directWm == null || backBtn == null) return;
        h.removeCallbacks(collapseBall);
        if (on) {
            ballHomeX = ballLp.x;
            ballHomeY = ballLp.y;
            fillBallMenu();
            ballMenu.setVisibility(View.VISIBLE);
            backBtn.post(() -> {
                if (ballLp == null || directWm == null || backBtn == null) return;
                Rect b = directWm.getCurrentWindowMetrics().getBounds();
                int x = Math.max(0, Math.min(ballLp.x, b.width() - backBtn.getWidth()));
                int y = Math.max(0, Math.min(ballLp.y, b.height() - backBtn.getHeight()));
                if (x != ballLp.x || y != ballLp.y) {
                    ballLp.x = x;
                    ballLp.y = y;
                    try { directWm.updateViewLayout(backBtn, ballLp); } catch (Exception ignored) { }
                }
            });
            h.postDelayed(collapseBall, 6000);
        } else {
            ballMenu.setVisibility(View.GONE);
            if (ballLp.x != ballHomeX || ballLp.y != ballHomeY) {
                ballLp.x = ballHomeX;
                ballLp.y = ballHomeY;
                try { directWm.updateViewLayout(backBtn, ballLp); } catch (Exception ignored) { }
            }
        }
    }

    private int ballHomeY;

    // ---------------- 映射时的自动收尾：揣兜里、长时间不碰 ----------------
    //  映射时手机屏是亮的（最暗）：放进兜里会误触、一直亮着耗电。
    //  距离传感器被挡住 1.5 秒 → 回到眼镜（手机重新黑屏当触控板）；10 分钟没碰过手机也回去。
    //  只按「碰没碰手机」算，不按画面变化算，所以刷视频不会被打断。

    private long lastDirectTouch;
    private android.hardware.SensorEventListener proxListener;
    private final Runnable proxCovered = () -> {
        lastEvent = "手机被挡住（放兜里了？），回到眼镜";
        logEvent(lastEvent);
        backToGlasses();
    };
    private final Runnable idleCheck = new Runnable() {
        @Override public void run() {
            if (!directTouch) return;
            if (System.currentTimeMillis() - lastDirectTouch > 10 * 60_000L) {
                lastEvent = "10 分钟没碰手机，回到眼镜";
                logEvent(lastEvent);
                backToGlasses();
                return;
            }
            h.postDelayed(this, 30_000);
        }
    };

    /** 增强模式：「点按圆点」只在映射时开（平时关着，用 touches_managed 记住是我们在管） */
    private void setTouchDots(boolean on) {
        if (!Shell.trusted()) return;
        new Thread(() -> {
            Shell.run("settings put system show_touches " + (on ? "1" : "0"));
            prefs().edit().putBoolean("touches_managed", true).apply();
        }, "glassdesk-touches").start();
    }

    private void startDirectTouchGuards() {
        lastDirectTouch = System.currentTimeMillis();
        h.removeCallbacks(idleCheck);
        h.postDelayed(idleCheck, 30_000);
        android.hardware.SensorManager sm = getSystemService(android.hardware.SensorManager.class);
        android.hardware.Sensor prox = sm == null ? null : sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY);
        if (prox == null) return;
        float far = prox.getMaximumRange();
        proxListener = new android.hardware.SensorEventListener() {
            @Override public void onSensorChanged(android.hardware.SensorEvent e) {
                boolean near = e.values[0] < far && e.values[0] < 3f;
                h.removeCallbacks(proxCovered);
                if (near) h.postDelayed(proxCovered, 1500);
            }
            @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) { }
        };
        sm.registerListener(proxListener, prox, android.hardware.SensorManager.SENSOR_DELAY_NORMAL, h);
    }

    private void stopDirectTouchGuards() {
        h.removeCallbacks(idleCheck);
        h.removeCallbacks(proxCovered);
        if (proxListener != null) {
            android.hardware.SensorManager sm = getSystemService(android.hardware.SensorManager.class);
            if (sm != null) sm.unregisterListener(proxListener);
            proxListener = null;
        }
    }

    /** 调试：挪悬浮球（--ei x --ei y，手机像素） */
    private void moveMirrorBar(int x, int y) {
        if (backBtn == null || directWm == null || ballLp == null) return;
        ballLp.x = x;
        ballLp.y = y;
        ballHomeX = x;
        ballHomeY = y;
        try { directWm.updateViewLayout(backBtn, ballLp); } catch (Exception e) { Log.w(TAG, "move ball " + e); }
        Log.i(TAG, "mirror ball at " + x + "," + y);
    }

    private WindowManager directWm;

    private void leaveDirectTouch() {
        if (directTouch) setTouchDots(false);
        directTouch = false;
        stopDirectTouchGuards();
        if (directWm != null) {
            try { if (dimView != null) directWm.removeView(dimView); } catch (Exception ignored) { }
            try { if (backBtn != null) directWm.removeView(backBtn); } catch (Exception ignored) { }
        }
        h.removeCallbacks(collapseBall);
        dimView = null;
        backBtn = null;
        directWm = null;
        ballLp = null;
        ballMenu = null;
        ballCtx = null;
    }

    /** 「返回眼镜」：关掉映射窗口（映射授权留着，下次不用再点），手机回到黑屏触控板 */
    void backToGlasses() {
        leaveDirectTouch();
        MirrorActivity ma = MirrorActivity.instance;
        if (ma != null) ma.finishAndRemoveTask();
        if (glassesId != -1 && !exited() && !simGlasses()
                && !plugKey(glassesId).equals(prefs().getString("black_off", ""))) {
            showBlackout();
        }
    }

    // ---------------- 映射授权的保留：一天基本只点一次 ----------------
    //  系统的录屏授权一次只能用一个会话，会话一停就要重新点。所以插着眼镜期间一直留着；
    //  拔掉眼镜后再留 30 分钟（期间再插回来不用点），之后自动结束。总开关关掉、或通知里点「结束映射」立刻结束。
    //  留着的时候状态栏会有录屏/投屏的小图标。手机深睡时 Handler 的计时会停，所以亮屏/解锁时再按真实时间查一次。

    static final long MIRROR_GRACE_MS = 30 * 60_000L;
    private long mirrorParkedAt = 0;
    private final Runnable mirrorExpiry = this::expireParkedMirror;

    /** 拔眼镜：退出映射界面，录屏会话留着待命 */
    private void parkMirror() {
        pendingPhoneLaunch = null;
        leaveDirectTouch();
        MirrorActivity ma = MirrorActivity.instance;
        if (ma != null) ma.finishAndRemoveTask();
        MirrorService m = MirrorService.instance;
        if (m == null) return;
        mirrorParkedAt = android.os.SystemClock.elapsedRealtime();
        m.setParked(true);
        h.removeCallbacks(mirrorExpiry);
        h.postDelayed(mirrorExpiry, MIRROR_GRACE_MS + 1000);
        Log.i(TAG, "映射待命，30 分钟内再插眼镜不用重新授权");
    }

    private void unparkMirror() {
        h.removeCallbacks(mirrorExpiry);
        mirrorParkedAt = 0;
        MirrorService m = MirrorService.instance;
        if (m != null) m.setParked(false);
    }

    private void expireParkedMirror() {
        if (mirrorParkedAt == 0 || glassesId != -1) return;
        if (android.os.SystemClock.elapsedRealtime() - mirrorParkedAt < MIRROR_GRACE_MS) return;
        mirrorParkedAt = 0;
        MirrorService m = MirrorService.instance;
        if (m != null) { Log.i(TAG, "拔眼镜超过 30 分钟，结束映射会话"); m.stopMirror(); }
    }

    /** 眼镜上的映射窗口露出来了：手机自动变直接触摸（授权没了会弹系统框） */
    void onMirrorWindowShown() {
        if (glassesId == -1 || exited() || directTouch) return;
        Log.i(TAG, "映射窗口回到眼镜最前面，手机切到直接触摸");
        openMirrored(null, null);
    }

    /** 映射窗口被眼镜上别的 App 盖住了：手机自动回到黑屏触控板（眼镜息屏/摘下引起的不算） */
    void onMirrorWindowHidden() {
        h.postDelayed(() -> {
            if (!directTouch || glassesId == -1) return;
            MirrorActivity ma = MirrorActivity.instance;
            if (ma != null && ma.visible) return;
            Display d = dm.getDisplay(glassesId);
            if (d == null || d.getState() != Display.STATE_ON) return;
            lastEvent = "映射窗口被盖住（眼镜最上层：" + topAppPkg() + "），手机回到触控板";
            logEvent(lastEvent);
            backToGlasses();
        }, 500);
    }

    /** 拔眼镜 / 退出眼镜模式：映射整个停掉 */
    private void stopMirrorAll() {
        h.removeCallbacks(mirrorExpiry);
        mirrorParkedAt = 0;
        pendingPhoneLaunch = null;
        leaveDirectTouch();
        MirrorActivity ma = MirrorActivity.instance;
        if (ma != null) ma.finishAndRemoveTask();
        MirrorService m = MirrorService.instance;
        if (m != null) m.stopMirror();
    }

    // ---------------- 手机屏黑屏遮罩 ----------------

    void toggleBlackout() {
        setBlackoutByUser(black == null);
    }

    void showBlackout() {
        if (black != null || directTouch) return;
        if (!Settings.canDrawOverlays(this)) { lastEvent = "缺悬浮窗权限，没法黑屏"; return; }
        Display main = dm.getDisplay(Display.DEFAULT_DISPLAY);
        Context wc = createDisplayContext(main)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        blackWm = wc.getSystemService(WindowManager.class);

        FrameLayout root = new FrameLayout(wc);
        root.setBackgroundColor(Color.BLACK);
        TextView hint = new TextView(wc);
        hint.setText("眼镜触控板 · 三指按住 1 秒退出");
        hint.setTextColor(0xFF333333);
        hint.setTextSize(14);
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        h.postDelayed(() -> hint.setVisibility(View.GONE), 3000);

        // 黑屏同时是眼镜的触控板
        if (touchpad != null) touchpad.destroy();
        touchpad = glassesId != -1 ? new Touchpad(this, glassesId) : null;
        if (touchpad != null) touchpad.attachHaptics(root);
        root.setOnTouchListener((v, ev) -> touchpad != null && touchpad.onTouch(ev));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE);
        lp.screenBrightness = 0f;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.gravity = Gravity.TOP | Gravity.START;
        try {
            blackWm.addView(root, lp);
            black = root;
        } catch (Exception e) {
            Log.e(TAG, "blackout failed", e);
            lastEvent = "黑屏失败: " + e.getMessage();
        }
    }

    private Touchpad touchpad;

    boolean gyroMode() { return !"touchpad".equals(prefs().getString("pointer_mode", "gyro")); }

    /** 手机/眼镜上的按钮切模式：存偏好，触控板在用就立刻生效 */
    void setGyroMode(boolean on) {
        if (touchpad != null) touchpad.setGyro(on);
        else prefs().edit().putString("pointer_mode", on ? "gyro" : "touchpad").apply();
    }

    void hideBlackout() {
        if (black != null && blackWm != null) {
            try { blackWm.removeView(black); } catch (Exception ignored) { }
        }
        black = null;
        if (touchpad != null) { touchpad.destroy(); touchpad = null; }
    }

    // ---------------- 调试：把眼镜上的窗口和节点树写到文件 ----------------

    void dumpGlasses() {
        StringBuilder sb = new StringBuilder();
        SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
        for (int k = 0; k < all.size(); k++) {
            int did = all.keyAt(k);
            sb.append("=== display ").append(did).append(did == glassesId ? " (glasses)" : "").append('\n');
            for (AccessibilityWindowInfo w : all.valueAt(k)) {
                Rect r = new Rect();
                w.getBoundsInScreen(r);
                sb.append("window id=").append(w.getId()).append(" type=").append(w.getType())
                        .append(" layer=").append(w.getLayer()).append(" title=").append(w.getTitle())
                        .append(" bounds=").append(r.toShortString()).append('\n');
                dumpNode(w.getRoot(), sb, 1);
            }
        }
        try {
            File f = new File(getExternalFilesDir(null), "dump.txt");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            lastEvent = "dump 写到 " + f;
        } catch (Exception e) {
            lastEvent = "dump 失败 " + e;
        }
        logEvent(lastEvent);
    }

    private void dumpNode(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 25) return;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(n.getClassName()).append(" pkg=").append(n.getPackageName())
                .append(" id=").append(n.getViewIdResourceName())
                .append(" text=").append(n.getText())
                .append(" desc=").append(n.getContentDescription())
                .append(n.isClickable() ? " CLICK" : "")
                .append(n.isSelected() ? " SELECTED" : "")
                .append(n.isChecked() ? " CHECKED" : "")
                .append(n.getStateDescription() != null ? " state=" + n.getStateDescription() : "")
                .append(n.getTooltipText() != null ? " tip=" + n.getTooltipText() : "")
                .append(n.getHintText() != null ? " hint=" + n.getHintText() : "")
                .append(n.getActionList().size() > 1 ? " actions=" + n.getActionList().size() : "")
                .append(' ').append(b.toShortString()).append('\n');
        for (int i = 0; i < n.getChildCount(); i++) dumpNode(n.getChild(i), sb, depth + 1);
    }
}
