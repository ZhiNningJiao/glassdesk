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
 *  2. 插上且已解锁 → 手机屏全黑遮罩（保持唤醒，否则眼镜跟着息屏）→ 按上次的位置恢复眼镜上的窗口
 *  3. 在眼镜上持续记录窗口（包名 + 位置），拔出前最后一次稳定的状态就是「上次」
 *  4. 眼镜上冒出没见过的 App 窗口 → 替你点 ColorOS 标题栏的「最大化」
 *  5. 拔出 → 撤遮罩，手机回桌面
 */
public class GlassService extends AccessibilityService implements DisplayManager.DisplayListener {
    static final String TAG = "GlassDesk";
    static final int XREAL_VENDOR = 13080;
    static final String ACTION_DUMP = "io.local.glassdesk.DUMP";
    static final String ACTION_RESTORE = "io.local.glassdesk.RESTORE";
    static final String ACTION_BLACK = "io.local.glassdesk.BLACK";
    static final String ACTION_POINTER = "io.local.glassdesk.POINTER";   // 调试：--ei x --ei y
    static final String ACTION_SYNC_FOLDERS = "io.local.glassdesk.SYNC_FOLDERS";
    static final String ACTION_LAUNCHER = "io.local.glassdesk.LAUNCHER";

    static volatile GlassService instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    private DisplayManager dm;
    private int glassesId = -1;
    private boolean pendingUnlock = false;
    private boolean restoring = false;
    private View black;
    private WindowManager blackWm;
    String lastEvent = "服务已启动";

    /** 眼镜上当前已知的窗口 id（判断「新窗口」用） */
    private final Set<Integer> seenWindowIds = new HashSet<>();
    /** 已经替它点过最大化、或用户自己摆过位置的包 */
    private final Set<String> handledPkgs = new HashSet<>();

    private final Runnable snapshotTask = this::snapshot;

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(a)) {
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
            } else if ("io.local.glassdesk.CLEANUP".equals(a)) {
                java.util.Set<String> ps = new java.util.LinkedHashSet<>(java.util.Arrays.asList(
                        String.valueOf(i.getStringExtra("pkgs")).split(",")));
                cleanupStuckTasks(ps);
            } else if (ACTION_LAUNCHER.equals(a)) {
                if (touchpad != null) touchpad.goGlassesHome();
            } else if (ACTION_SYNC_FOLDERS.equals(a)) {
                folders.sync();
            } else if (ACTION_POINTER.equals(a)) {
                if (touchpad != null) touchpad.moveTo(i.getIntExtra("x", 960), i.getIntExtra("y", 540));
            }
        }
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
        if (glassesId == -1 || pendingUnlock || restoring) return;
        if (folders != null && folders.isSyncing()) return;
        CharSequence cls = e.getClassName();
        if (cls == null || !cls.toString().contains("SecondaryDisplayLauncher")) return;
        long now = System.currentTimeMillis();
        if (now - lastTakeover < 1500) return;
        lastTakeover = now;
        // 只有系统空桌面「确实还在最上面」才接管（关窗口/切任务时它会闪一下，不能误顶）
        h.postDelayed(() -> { if (isTopApp("com.android.launcher")) openLauncherOn(null); }, 600);
    }

    /** 把某个 App 调到眼镜最前面（多任务卡片用） */
    void bringToFront(String pkg) {
        if (glassesId == -1) return;
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(glassesId);
        try { startActivity(i, o.toBundle()); } catch (Exception ex) { Log.w(TAG, "front failed " + ex); }
    }

    /** 眼镜上开过的 App（最近的在前），多任务用 */
    java.util.List<String> recentPkgs() {
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.List<JSONObject> s = loadSession();
        for (int i = s.size() - 1; i >= 0; i--) out.add(s.get(i).optString("pkg"));
        return out;
    }

    /** 从多任务里划掉：不再恢复（关不掉别人的进程，只是从列表里拿掉） */
    void forgetApp(String pkg) {
        java.util.List<JSONObject> s = loadSession();
        int i = indexOf(s, pkg);
        if (i >= 0) { s.remove(i); saveSession(s); }
    }

    @Override protected void onServiceConnected() {
        instance = this;
        dm = getSystemService(DisplayManager.class);
        if (folders == null) folders = new FolderSync(this);
        if (notifs == null) notifs = new Notifs(this);
        // ColorOS 在权限/设置变动时会反复回调 onServiceConnected，注册只做一次
        if (registered) { Log.i(TAG, "service reconnected"); h.postDelayed(this::scan, 800); return; }
        registered = true;
        dm.registerDisplayListener(this, h);
        IntentFilter f = new IntentFilter(Intent.ACTION_USER_PRESENT);
        f.addAction(ACTION_DUMP);
        f.addAction(ACTION_RESTORE);
        f.addAction(ACTION_BLACK);
        f.addAction(ACTION_POINTER);
        f.addAction(ACTION_SYNC_FOLDERS);
        f.addAction(ACTION_LAUNCHER);
        f.addAction("io.local.glassdesk.CLEANUP");
        f.addAction("io.local.glassdesk.DEBUG_DRAG");
        registerReceiver(rx, f, Context.RECEIVER_EXPORTED);
        handledPkgs.addAll(prefs().getStringSet("handled", new HashSet<>()));
        h.postDelayed(this::scan, 800);
        Log.i(TAG, "service connected");
    }

    @Override public boolean onUnbind(Intent intent) {
        instance = null;
        registered = false;
        try { dm.unregisterDisplayListener(this); } catch (Exception ignored) { }
        try { unregisterReceiver(rx); } catch (Exception ignored) { }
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
        if (!xrealOnUsb(this)) {
            if (attempt < 10) h.postDelayed(() -> onGlassesCandidate(id, attempt + 1), 500);
            else lastEvent = "外接屏 " + id + " 不是 XREAL，忽略";
            return;
        }
        glassesId = id;
        seenWindowIds.clear();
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
        boolean already = key.equals(prefs().getString("entered", ""));
        if (!key.equals(prefs().getString("black_off", ""))) showBlackout();
        if (already) {
            lastEvent = "服务重连，沿用这次插入的状态";
            Log.i(TAG, lastEvent + " " + key);
            return;
        }
        prefs().edit().putString("entered", key).apply();
        openLauncherOn(null);                       // 先把 GlassDesk 桌面垫在最底下
        h.postDelayed(() -> restore(id), 900);
    }

    /** 用户手动关/开黑屏：记在这次插入上，服务重建后照旧 */
    void setBlackoutByUser(boolean on) {
        if (on) showBlackout(); else hideBlackout();
        if (glassesId != -1) {
            prefs().edit().putString("black_off", on ? "" : plugKey(glassesId)).apply();
        }
    }

    @Override public void onDisplayAdded(int id) {
        Log.i(TAG, "display added " + id);
        h.postDelayed(() -> acceptCastDialog(), 600);
        h.postDelayed(() -> onGlassesCandidate(id, 0), 1200);
    }

    @Override public void onDisplayRemoved(int id) {
        Log.i(TAG, "display removed " + id);
        if (id != glassesId) return;
        h.removeCallbacks(snapshotTask);   // 拔出过程中窗口被挪走，不能把「空」记成上次
        glassesId = -1;
        pendingUnlock = false;
        restoring = false;
        seenWindowIds.clear();
        hideBlackout();
        if (notifs != null) notifs.removeBanner();
        LauncherActivity la = LauncherActivity.instance;
        if (la != null) la.finishAndRemoveTask();
        lastEvent = "眼镜已拔出";
        java.util.Set<String> toClean = new java.util.LinkedHashSet<>(plugPkgs);
        for (JSONObject o : loadSession()) toClean.add(o.optString("pkg"));
        plugPkgs.clear();
        h.postDelayed(() -> cleanupStuckTasks(toClean), 900);
    }

    /** ColorOS 在点「开始投屏」之前把外接屏设成 disabled，启用后会走 onDisplayChanged */
    @Override public void onDisplayChanged(int id) {
        if (glassesId == -1 && id != Display.DEFAULT_DISPLAY) onGlassesCandidate(id, 0);
    }

    // ---------------- ColorOS「是否开始投屏？」弹窗：插的是 XREAL 就替你点「开始」 ----------------

    private long lastCastClick = 0;
    private boolean castLoop = false;

    /** 入口：插入/事件/扫描都走这里，同一时刻只跑一个轮询 */
    private void acceptCastDialog() {
        if (castLoop) return;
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
                CharSequence title = w.getTitle();
                if (title == null || !title.toString().contains("投屏")) continue;
                dialog = true;
                btn = findByText(w.getRoot(), "开始");
                if (btn != null) break;
            }
        }
        if (attempt % 4 == 0) Log.i(TAG, "castTick " + attempt + " usb=" + usb + " dialog=" + dialog + " btn=" + (btn != null));
        if (usb && btn != null && System.currentTimeMillis() - lastCastClick > 3000) {
            lastCastClick = System.currentTimeMillis();
            boolean ok = btn.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            lastEvent = "自动点了「开始投屏」" + (ok ? "" : "（失败）");
            Log.i(TAG, lastEvent);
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

    // ---------------- 拔眼镜后清理卡住的窗口 ----------------
    //  ColorOS 把眼镜上的窗口挪回手机时不改尺寸，App 会卡在眼镜的 1920x1080 / 竖窗口尺寸（2026-11-13 实测，
    //  旋转屏幕也救不回来）。唯一有效的是把这些任务从多任务里划掉，再打开就是正常手机尺寸。
    //  所以拔出后：打开手机多任务 → 对准这些 App 的卡片往上划 → 回桌面。

    private final java.util.Set<String> plugPkgs = new java.util.LinkedHashSet<>();
    private final java.util.Set<String> cleanLabels = new java.util.HashSet<>();
    private int cleanRounds;

    private void cleanupStuckTasks(java.util.Set<String> pkgs) {
        Log.i(TAG, "cleanup " + pkgs + " shizuku=" + Shell.status());
        if (pkgs.isEmpty() || !Shell.granted()) {
            if (!pkgs.isEmpty()) lastEvent = "Shizuku " + Shell.status() + "，眼镜上用过的 App 可能要你自己在多任务里划掉";
            goPhoneHome();
            return;
        }
        Point ps = new Point();
        Display d0 = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d0 != null) d0.getRealSize(ps); else ps.set(1080, 2376);
        new Thread(() -> {
            java.util.List<String> removed = Shell.removeStuckTasks(pkgs, ps.x, ps.y);
            h.post(() -> {
                lastEvent = removed == null ? "Shizuku 调用失败" : "已修好 " + removed.size() + " 个从眼镜回来的窗口 " + removed;
                Log.i(TAG, lastEvent);
                goPhoneHome();
            });
        }, "glassdesk-cleanup").start();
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

    // ---------------- 窗口事件：记录 + 自动最大化 ----------------

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        int t = e.getEventType();
        if (t == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (notifs != null) notifs.onEvent(e);
            return;
        }
        if (folders != null && e.getDisplayId() == Display.DEFAULT_DISPLAY && e.getPackageName() != null
                && FolderSync.LAUNCHER.contentEquals(e.getPackageName())) {
            folders.onLauncherEvent();      // 被动同步桌面文件夹
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == AccessibilityEvent.TYPE_VIEW_SCROLLED) return;
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && glassesId != -1 && e.getDisplayId() == glassesId) {
            maybeTakeOverHome(e);
            if (e.getPackageName() != null && e.getClassName() != null) {
                lastActivity.put(e.getPackageName().toString(), e.getClassName().toString());
            }
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getDisplayId() == Display.DEFAULT_DISPLAY
                && e.getPackageName() != null && e.getPackageName().toString().startsWith("com.android.systemui")) {
            acceptCastDialog();
        }
        if (glassesId == -1 || pendingUnlock) return;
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

        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        Rect full = fullRect();
        for (AccessibilityWindowInfo w : wins) {
            if (seenWindowIds.contains(w.getId())) continue;
            seenWindowIds.add(w.getId());
            String pkg = pkgOf(w);
            if (pkg == null) continue;
            if (!isUserApp(pkg) && !pkg.equals(getPackageName())) continue;
            if (isUserApp(pkg)) plugPkgs.add(pkg);
            final int wid = w.getId();
            h.postDelayed(() -> autoMaximize(wid, pkg, 0), 700);
        }
        if (!restoring) {
            h.removeCallbacks(snapshotTask);
            h.postDelayed(snapshotTask, 1500);
        }
        // 不管是不是新窗口：最上层的 App 被铺满却只画中间一条（竖屏 App，或系统记住了上次的铺满）→ 撤回
        h.removeCallbacks(letterboxCheck);
        h.postDelayed(letterboxCheck, 1200);
    }

    private List<AccessibilityWindowInfo> glassesWindows() {
        if (glassesId == -1) return null;
        SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
        return all.get(glassesId);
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

    /** 在窗口的标题栏里找「最大化」按钮点一下 */
    private void autoMaximize(int windowId, String pkg, int attempt) {
        if (glassesId == -1) return;
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        AccessibilityWindowInfo target = null;
        for (AccessibilityWindowInfo w : wins) if (w.getId() == windowId) target = w;
        if (target == null) return;
        Rect wb = new Rect();
        target.getBoundsInScreen(wb);
        if (isLetterboxed(wb)) { undoMaximize(pkg, wb); return; }      // 已经被铺满、但 App 只画中间一条
        if (nearlyFull(wb, fullRect())) { markHandled(pkg); h.postDelayed(() -> undoIfLetterboxed(pkg), 1500); return; }
        if (keepPortrait(pkg)) {
            lastEvent = pkg + " 只支持竖屏，保持竖窗口";
            Log.i(TAG, lastEvent);
            return;
        }

        AccessibilityNodeInfo btn = null;
        for (AccessibilityWindowInfo w : wins) {          // 标题栏可能在 App 窗口里，也可能是 SystemUI 的独立窗口
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            btn = findMaximize(root, wb);
            if (btn != null) break;
        }
        if (btn != null) {
            boolean ok = btn.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            lastEvent = "自动最大化 " + pkg + (ok ? "" : "（点击失败）");
            Log.i(TAG, lastEvent);
            if (ok) {
                markHandled(pkg);
                h.postDelayed(() -> undoIfLetterboxed(pkg), 1500);
            }
        } else if (attempt < 4) {
            h.postDelayed(() -> autoMaximize(windowId, pkg, attempt + 1), 500);
        } else {
            lastEvent = "没找到 " + pkg + " 的最大化按钮";
            Log.w(TAG, lastEvent);
        }
    }

    /** 每个 App 最近一次在眼镜上显示的 Activity 类名（无障碍窗口事件里带的） */
    private final Map<String, String> lastActivity = new HashMap<>();
    private final Map<String, Boolean> portraitCache = new HashMap<>();

    /**
     * 这个 App 只能竖屏，就别强行铺满（我定的）：
     * Android 16 在大屏上会忽略「目标版本 36 及以上」App 的竖屏锁定，这类照样铺满；
     * 目标版本低、又在清单里锁了竖屏的（微信、网易云这类），铺满了也只是两边黑边，保持手机形状的竖窗口。
     */
    boolean keepPortrait(String pkg) {
        if (prefs().getStringSet("portrait_pkgs", new HashSet<>()).contains(pkg)) return true;
        String cls = lastActivity.get(pkg);
        String key = pkg + "/" + cls;
        Boolean c = portraitCache.get(key);
        if (c != null) return c;
        boolean keep = false;
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            if (ai.targetSdkVersion < 36) {
                android.content.pm.ActivityInfo act = null;
                if (cls != null && !cls.startsWith("android.")) {
                    try { act = pm.getActivityInfo(new android.content.ComponentName(pkg, cls), 0); } catch (Exception ignored) { }
                }
                if (act == null) {
                    Intent li = pm.getLaunchIntentForPackage(pkg);
                    android.content.pm.ResolveInfo ri = li == null ? null : pm.resolveActivity(li, 0);
                    if (ri != null) act = ri.activityInfo;
                }
                if (act != null) {
                    int o = act.screenOrientation;
                    keep = o == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            || o == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                            || o == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
                            || o == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT;
                }
                Log.i(TAG, "orientation " + key + " target=" + ai.targetSdkVersion
                        + " screenOrientation=" + (act == null ? "?" : act.screenOrientation) + " keepPortrait=" + keep);
            }
        } catch (Exception e) {
            Log.w(TAG, "orientation check failed " + pkg + " " + e);
        }
        portraitCache.put(key, keep);
        return keep;
    }

    /**
     * 最大化后 App 实际画的内容只占窗口宽度一小半（两边黑边）= 它在运行时把自己锁成了竖屏（微信就是，清单里看不出来）。
     * 这种就把最大化撤回成竖窗口，并记住，下次不再铺满。
     */
    private void undoIfLetterboxed(String pkg) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        for (AccessibilityWindowInfo w : wins) {
            if (!pkg.equals(pkgOf(w))) continue;
            Rect wb = new Rect(), rb = new Rect();
            w.getBoundsInScreen(wb);
            if (isLetterboxed(wb)) { undoMaximize(pkg, wb); return; }
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) return;
            // 根节点可能是整窗的 DecorView，往下找第一层「明显比窗口窄」的大块内容
            Rect content = widestChildBounds(root, wb);
            if (content == null) return;
            rb.set(content);
            Log.i(TAG, "letterbox check " + pkg + " window=" + wb.toShortString() + " content=" + rb.toShortString());
            if (rb.width() >= wb.width() * 0.6f) return;
            undoMaximize(pkg, wb);
            return;
        }
    }

    /** 窗口高度占满、宽度不到一半多：系统给竖屏 App 加了黑边（报给无障碍的窗口只剩中间那一条） */
    private boolean isLetterboxed(Rect wb) {
        Rect full = fullRect();
        if (!(wb.height() >= full.height() * 0.85f && wb.width() < full.width() * 0.6f)) return false;
        // 竖窗口（已撤回）和「铺满加黑边」的 App 窗口长得一样，区别在标题栏：铺满时标题栏横跨整屏
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return false;
        for (AccessibilityWindowInfo w : wins) {
            String p = pkgOf(w);
            if (p == null || !p.startsWith("com.android.systemui")) continue;
            Rect r = new Rect();
            w.getBoundsInScreen(r);
            if (r.top <= 2 && r.height() < 120) return r.width() >= full.width() * 0.9f && wb.top <= 2;
        }
        return false;
    }

    /** 撤回最大化：点眼镜顶部标题栏的最大化/还原键（加黑边时标题栏仍横跨整屏，所以不按窗口宽度限定），并记住这个 App */
    private void undoMaximize(String pkg, Rect wb) {
        if (pkg.equals(getPackageName())) return;                 // 自己的眼镜桌面永远铺满
        if (!isTopApp(pkg)) { Log.i(TAG, "undo skip, not top: " + pkg); return; }   // 顶部那排键属于最上层的窗口
        AccessibilityNodeInfo btn = captionButton("com.android.systemui:id/maximize_window", wb);
        if (btn == null) btn = captionButton("com.android.systemui:id/maximize_window", fullRect());
        // 已铺满的窗口，ColorOS 不认无障碍的 ACTION_CLICK 还原，要注入一次真实点击
        boolean ok = false;
        if (btn != null) {
            Rect r = new Rect();
            btn.getBoundsInScreen(r);
            ok = tapGlasses(r.centerX(), r.centerY());
            h.postDelayed(() -> centerWindow(pkg, 0), 900);
        }
        lastEvent = pkg + " 只支持竖屏，撤回最大化" + (ok ? "" : "（没点到还原键）");
        Log.i(TAG, lastEvent);
        java.util.Set<String> set = new HashSet<>(prefs().getStringSet("portrait_pkgs", new HashSet<>()));
        set.add(pkg);
        prefs().edit().putStringSet("portrait_pkgs", set).apply();
    }

    private final Map<String, Long> lastUndo = new HashMap<>();
    private final Runnable letterboxCheck = () -> {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : wins) {
            if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || pkgOf(w) == null) continue;
            if (pkgOf(w).startsWith("com.android.systemui")) continue;   // 窗口标题栏也是 SystemUI 的应用窗口，层级最高，不算
            if (top == null || w.getLayer() > top.getLayer()) top = w;
        }
        if (top == null) { Log.i(TAG, "lbcheck: no top app"); return; }
        String pkg = pkgOf(top);
        Rect wb = new Rect();
        top.getBoundsInScreen(wb);
        Log.i(TAG, "lbcheck top=" + pkg + " " + wb.toShortString() + " letterboxed=" + isLetterboxed(wb));
        if (pkg.equals(getPackageName()) || !isUserApp(pkg)) return;
        if (!isLetterboxed(wb)) return;
        long now = System.currentTimeMillis();
        Long last = lastUndo.get(pkg);
        if (last != null && now - last < 4000) return;            // 防抖：同一个 App 4 秒内只撤一次
        lastUndo.put(pkg, now);
        undoMaximize(pkg, wb);
    };

    /** pkg 是不是眼镜上最上层的 App 窗口 */
    private boolean isTopApp(String pkg) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return false;
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : wins) {
            if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || pkgOf(w) == null) continue;
            if (pkgOf(w).startsWith("com.android.systemui")) continue;   // 窗口标题栏也是 SystemUI 的应用窗口，层级最高，不算
            if (top == null || w.getLayer() > top.getLayer()) top = w;
        }
        return top != null && pkg.equals(pkgOf(top));
    }

    private boolean tapGlasses(float x, float y) {
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(x, y);
        return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                .setDisplayId(glassesId)
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 40))
                .build(), null, null);
    }

    /**
     * 还原后 ColorOS 常把竖窗口摆到屏幕外（实测微信落在 [276,684][804,1764]，下半截出屏）。
     * 模拟按住它的标题栏拖到屏幕正中、顶到最上面。
     */
    private void centerWindow(String pkg, int attempt) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return;
        Rect full = fullRect();
        Rect app = null, caption = null;
        for (AccessibilityWindowInfo w : wins) {
            if (pkg.equals(pkgOf(w))) { app = new Rect(); w.getBoundsInScreen(app); }
        }
        if (app == null) return;
        for (AccessibilityWindowInfo w : wins) {
            Rect r = new Rect();
            w.getBoundsInScreen(r);
            if (r.top == app.top && r.left == app.left && r.height() < 120 && r.width() == app.width()) caption = r;
        }
        int targetLeft = Math.max(0, (full.width() - app.width()) / 2);
        int dx = targetLeft - app.left, dy = -app.top;
        Log.i(TAG, "center " + pkg + " app=" + app.toShortString() + " caption=" + (caption == null ? "?" : caption.toShortString()) + " d=" + dx + "," + dy);
        if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
        if (caption == null) {
            if (attempt < 3) h.postDelayed(() -> centerWindow(pkg, attempt + 1), 500);
            return;
        }
        // 抓标题栏左段（避开右边的最小化/最大化/关闭键）
        float sx = caption.left + Math.min(120, caption.width() / 4f), sy = caption.centerY();
        float ex = clampF(sx + dx, 1, full.width() - 2), ey = clampF(sy + dy, 1, full.height() - 2);
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(sx, sy);
        p.lineTo(sx + 1, sy);
        p.lineTo(ex, ey);
        dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                .setDisplayId(glassesId)
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 700))
                .build(), null, null);
        if (attempt < 2) h.postDelayed(() -> centerWindow(pkg, attempt + 1), 1200);   // 拖完再看一眼，没到位再补一次
    }

    private static float clampF(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }

    /** 从根往下找：第一块高度接近整窗、但宽度明显不同于窗口的内容区域；都和窗口一样宽就返回窗口本身 */
    private static Rect widestChildBounds(AccessibilityNodeInfo n, Rect wb) {
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        q.add(n);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 60) {
            AccessibilityNodeInfo c = q.poll();
            Rect r = new Rect();
            c.getBoundsInScreen(r);
            if (r.height() >= wb.height() * 0.7f && r.width() < wb.width() * 0.95f && r.width() > 0) return r;
            for (int i = 0; i < c.getChildCount(); i++) {
                AccessibilityNodeInfo ch = c.getChild(i);
                if (ch != null) q.add(ch);
            }
        }
        return new Rect(wb);
    }

    /** 眼镜上某个窗口标题栏里的按钮（按 view id 找，限定在窗口顶部） */
    private AccessibilityNodeInfo captionButton(String viewId, Rect wb) {
        List<AccessibilityWindowInfo> wins = glassesWindows();
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(viewId);
            if (l == null) continue;
            for (AccessibilityNodeInfo b : l) {
                Rect r = new Rect();
                b.getBoundsInScreen(r);
                if (r.top >= wb.top - 80 && r.bottom <= wb.top + 120 && r.left >= wb.left - 10 && r.right <= wb.right + 10) return b;
            }
        }
        return null;
    }

    private static final String[] MAX_WORDS = {"最大化", "maximize", "maximise", "全屏", "放大"};

    private AccessibilityNodeInfo findMaximize(AccessibilityNodeInfo n, Rect winBounds) {
        if (n == null) return null;
        String s = ((n.getContentDescription() == null ? "" : n.getContentDescription()) + "|"
                + (n.getText() == null ? "" : n.getText()) + "|"
                + (n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName())).toLowerCase();
        for (String k : MAX_WORDS) {
            if (s.contains(k) && !s.contains("restore") && !s.contains("还原")) {
                Rect b = new Rect();
                n.getBoundsInScreen(b);
                // 必须在这个窗口顶部的标题栏范围内
                boolean inCaption = b.top >= winBounds.top - 80 && b.bottom <= winBounds.top + 120
                        && b.left >= winBounds.left - 10 && b.right <= winBounds.right + 10;
                if (inCaption) {
                    AccessibilityNodeInfo c = n;
                    while (c != null && !c.isClickable()) c = c.getParent();
                    if (c != null) return c;
                }
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findMaximize(n.getChild(i), winBounds);
            if (r != null) return r;
        }
        return null;
    }

    private void markHandled(String pkg) {
        handledPkgs.add(pkg);
        prefs().edit().putStringSet("handled", new HashSet<>(handledPkgs)).apply();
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
        for (AccessibilityWindowInfo w : sorted) {
            String pkg = pkgOf(w);
            if (pkg == null || !isUserApp(pkg)) continue;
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
        lastEvent = "关闭了 " + best + "，不再恢复";
        Log.i(TAG, lastEvent);
    }

    void restore(int id) {
        String json = prefs().getString("session", "[]");
        JSONArray arr;
        try { arr = new JSONArray(json); } catch (Exception e) { arr = new JSONArray(); }
        if (arr.length() == 0) { lastEvent = "眼镜模式（没有上次的窗口）"; return; }
        restoring = true;
        Rect full = fullRect();
        long delay = 400;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String pkg = o.optString("pkg");
            Rect r = o.optBoolean("full") ? new Rect(full)
                    : new Rect(o.optInt("l"), o.optInt("t"), o.optInt("r"), o.optInt("b"));
            h.postDelayed(() -> launchOn(pkg, id, r), delay);
            delay += 900;
        }
        final int n = arr.length();
        h.postDelayed(() -> { restoring = false; lastEvent = "已恢复 " + n + " 个窗口"; snapshot(); }, delay + 1500);
    }

    private void launchOn(String pkg, int displayId, Rect bounds) {
        if (displayId != glassesId) return;
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(displayId);
        // 不用 setLaunchBounds：ColorOS 拔眼镜把窗口挪回手机时不清这个尺寸，App 会卡在 1920x1080 横屏（微信踩过）。靠无障碍点「最大化」铺满。
        try {
            startActivity(i, o.toBundle());
            Log.i(TAG, "restore " + pkg + " " + bounds);
        } catch (Exception e) {
            Log.e(TAG, "restore failed " + pkg, e);
        }
    }

    // ---------------- 手机屏黑屏遮罩 ----------------

    void toggleBlackout() {
        setBlackoutByUser(black == null);
    }

    void showBlackout() {
        if (black != null) return;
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
        Log.i(TAG, lastEvent);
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
                .append(' ').append(b.toShortString()).append('\n');
        for (int i = 0; i < n.getChildCount(); i++) dumpNode(n.getChild(i), sb, depth + 1);
    }
}
