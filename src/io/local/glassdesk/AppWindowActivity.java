package io.local.glassdesk;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 眼镜上的「App 窗口」：微信这类按手机 dpi 排版的 App，放进 shell 小服务建的一块虚拟屏里跑，
 * 画面直接画进这个窗口（不经过手机屏，手机不亮），用触控板在眼镜上直接操作。
 *  - 虚拟屏按窗口的像素大小建，dpi 让 App 以 400dp 宽排版：和手机上一样的布局，眼镜上字更大更清楚；
 *  - 触控板的点击/拖动（注入到这个窗口的触摸）、鼠标悬停和滚轮，按坐标原样转发到虚拟屏；
 *  - 返回（双指轻点、边缘右滑）转成虚拟屏上的返回键；键盘弹在虚拟屏里，眼镜上看得见；
 *  - 关掉窗口 = 释放虚拟屏，App 回到手机（不会被关掉）。
 * 小服务不在时不会走到这里（GlassService.openInWindow 退回映射）。
 */
public class AppWindowActivity extends Activity implements SurfaceHolder.Callback {
    static final String TAG = "GlassDesk.AppWin";
    static final String EXTRA_PKG = "pkg";
    /** App 排版用的宽度（dp）：和手机差不多，布局不变形 */
    static final int LAYOUT_DP = 400;
    /** 横屏铺满的窗口（飞书）：App 看到的高度（dp）。1944 像素 @480 dpi，缩小放进眼镜的 1080 */
    static final int WIDE_LAYOUT_DP_H = 648;

    static volatile AppWindowActivity instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    /**
     * 虚拟屏的建/改尺寸/换画布/释放都排在这一条线程上，按发生的先后执行。
     * 以前每次各开一条线程：窗口一闪（飞书开审批页、再点一次打开）画布先销毁再重建，
     * 「设成空画布」偶尔比「设成新画布」后到，虚拟屏就一直是关着的（state OFF），App 被系统当成睡着了，整块黑屏
     * （2026-11-16 抓到：VirtualDisplayAdapter 只收到一次 Update surface，之后屏一直 OFF）。
     */
    private static final java.util.concurrent.ExecutorService vdExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private SurfaceView sv;
    private TextView hint;
    private String pkg;
    private volatile int displayId = -1;
    private int vw, vh, vdpi;
    private boolean launched;
    /** App 开进虚拟屏的时间（uptime）；刚开的头两秒虚拟屏上闪过它自己的空桌面不算「退到底」 */
    long launchedAt;
    /** 在眼镜最前面（resumed）：触控板的返回发给这个窗口里的 App */
    volatile boolean onTop;

    @Override protected void onResume() { super.onResume(); onTop = true; }
    @Override protected void onPause() { onTop = false; super.onPause(); }
    private Runnable afterLaunch;
    private long touchDown;

    int displayId() { return displayId; }
    void markClosing() { closing = true; }
    String pkg() { return pkg; }
    /** 这个 App 用横屏铺满的窗口（而不是竖着的手机形状） */
    private boolean wide;
    private FrameLayout rootView;

    private static boolean isWide(String p) {
        GlassService s = GlassService.instance;
        return s != null && s.isWideWindowApp(p);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        pkg = getIntent().getStringExtra(EXTRA_PKG);
        wide = isWide(pkg);
        // 这个窗口不拿焦点：眼镜上每点一下，鼠标先按在这个窗口上，它要是能拿焦点，系统就把焦点挪到眼镜屏，
        // 输入法跟着去服务这个窗口、从虚拟屏里的飞书身上撤下来——键盘一点就没（2026-11-17 抓到：
        // isSecurity attribute.packageName=io.local.glassdesk、Touched window was removed: InputMethod）。
        // 不拿焦点后焦点一直留在虚拟屏里的 App 上；返回由触控板直接发给虚拟屏（sendBack），不靠这个窗口收按键。
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        FrameLayout root = new FrameLayout(this);
        rootView = root;
        root.setBackgroundColor(0xFF0B0D11);
        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, e) -> { forwardTouch(e); return true; });
        sv.setOnGenericMotionListener((v, e) -> forwardGeneric(e));
        root.addView(sv, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        hint = new TextView(this);
        hint.setTextColor(0xFF8A93A3);
        hint.setTextSize(16);
        hint.setText("正在打开…");
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);
        // 窗口大小一变（被最大化、眼镜分辨率变）就重新排，虚拟屏跟着改尺寸
        root.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> {
            if (r - l != or - ol || btm - t != ob - ot) root.post(() -> layoutSurface(root));
        });
    }

    /** 同一个窗口里换一个 App（或者通知要跳到某条消息） */
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        String p = i.getStringExtra(EXTRA_PKG);
        if (p != null && !p.equals(pkg)) { pkg = p; launched = false; }
        boolean wasWide = wide;
        wide = isWide(pkg);
        if (wide != wasWide && rootView != null) layoutSurface(rootView);   // 换了形状：虚拟屏跟着改尺寸
        if (displayId >= 0) launchApp();
    }

    /** 通知跳转这类：虚拟屏好了以后在上面执行 */
    void runOnVirtualDisplay(Runnable r) {
        if (displayId >= 0 && launched) r.run(); else afterLaunch = r;
    }

    /** 虚拟屏像素 / 窗口像素：虚拟屏按手机的像素密度画，再缩小放进窗口 */
    private float scale = 1f;

    float scale() { return scale; }

    /** 眼镜屏坐标 → 虚拟屏坐标；不在窗口画面里返回 null */
    int[] glassesToVirtual(int gx, int gy) {
        if (sv == null || sv.getWidth() <= 0) return null;
        int[] loc = new int[2];
        sv.getLocationOnScreen(loc);
        float lx = gx - loc[0], ly = gy - loc[1];
        if (lx < 0 || ly < 0 || lx >= sv.getWidth() || ly >= sv.getHeight()) return null;
        return new int[]{Math.round(lx * scale), Math.round(ly * scale)};
    }

    /** 虚拟屏坐标 → 眼镜屏坐标 */
    int[] virtualToGlasses(int vx, int vy) {
        int[] loc = new int[2];
        sv.getLocationOnScreen(loc);
        return new int[]{loc[0] + Math.round(vx / scale), loc[1] + Math.round(vy / scale)};
    }

    /**
     * 竖着的手机形状，尽量高；宽高比 0.62，App 看到的是 400dp 宽。
     * 虚拟屏用手机自己的像素密度（480 dpi）画、再缩小放进窗口，而不是按窗口像素用低 dpi 画：
     * 飞书的网页/小程序（审批、汇报……）不管在哪块屏上都按手机的密度（3 倍）排版，
     * 虚拟屏要是 268 dpi，网页就只有 220 来个 CSS 像素宽、字放大将近一倍、排不下（2026-11-16 实测）。
     * 虚拟屏和手机同一个密度，原生界面和网页就对上了，看起来和手机上一模一样（缩小版），字也更清楚。
     */
    private void layoutSurface(FrameLayout root) {
        int ww = root.getWidth(), wh = root.getHeight();
        if (ww <= 0 || wh <= 0) return;
        float phone = android.content.res.Resources.getSystem().getDisplayMetrics().density;
        int w, hgt, bw, bh;
        if (wide) {
            // 横屏铺满整个眼镜：聊天这些原生界面和直接开在眼镜上一样是宽屏；
            // 网页/小程序（锁竖屏）在里面是一条手机宽（约 364dp）的竖栏，密度对、字正常
            w = ww - ww % 2;
            hgt = wh - wh % 2;
            bh = Math.max(hgt, Math.round(WIDE_LAYOUT_DP_H * phone));
            bh -= bh % 2;
            scale = (float) bh / hgt;
            bw = Math.round(w * scale);
            bw -= bw % 2;
        } else {
            hgt = wh - (wh % 2);
            w = Math.min(ww, Math.round(hgt * 0.62f));
            w -= w % 2;
            bw = Math.max(w, Math.round(LAYOUT_DP * phone));
            bw -= bw % 2;
            bh = Math.round(hgt * (float) bw / w);
            bh -= bh % 2;
            scale = (float) bw / w;
        }
        sv.getHolder().setFixedSize(bw, bh);
        sv.setLayoutParams(new FrameLayout.LayoutParams(w, hgt, Gravity.CENTER));
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
    }

    // ---------------- 虚拟屏 ----------------

    @Override public void surfaceCreated(SurfaceHolder holder) { }

    private volatile boolean closing;

    /** 只在眼镜上、没在关的时候建/改虚拟屏（关窗口时系统可能先把它挪回手机，那时不能再建一块） */
    private boolean onGlasses() {
        GlassService s = GlassService.instance;
        return !closing && !isFinishing() && s != null && getDisplay() != null && getDisplay().getDisplayId() == s.glassesId();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int hgt) {
        if (w < 50 || hgt < 50 || !onGlasses()) return;
        // 放大画的（scale > 1）就用手机自己的密度；没放大（手机密度很低时）退回按窗口宽排 400dp
        int dpi = scale > 1.01f ? android.content.res.Resources.getSystem().getDisplayMetrics().densityDpi
                : Math.max(120, Math.round(w * 160f / LAYOUT_DP));
        android.view.Surface surface = holder.getSurface();
        vdExec.execute(() -> {
            if (displayId < 0) {
                if (!onGlasses()) return;
                int id = Server.createDisplay("GlassDesk " + pkg, w, hgt, dpi, surface);
                if (id >= 0 && closing) {                              // 建的时候窗口关了：等一会儿再放（见 SystemUI 那个坑）
                    try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                    Server.releaseDisplay(id);
                    return;
                }
                if (id < 0) { h.post(() -> hint.setText("建不了虚拟屏（小服务没在跑）")); return; }
                displayId = id;
                vw = w; vh = hgt; vdpi = dpi;
                Log.i(TAG, "virtual display " + id + " " + w + "x" + hgt + "@" + dpi + " for " + pkg);
                h.post(() -> { hint.setVisibility(android.view.View.GONE); launchApp(); });
            } else {
                boolean resized = w != vw || hgt != vh || dpi != vdpi;
                if (resized) { Server.resizeDisplay(displayId, w, hgt, dpi); vw = w; vh = hgt; vdpi = dpi; }
                if (surface.isValid()) Server.setSurface(displayId, surface);
                if (resized && launched) Shell.fillDisplay(pkg, displayId, w, hgt);   // 窗口被最大化：App 跟着铺满新尺寸
            }
        });
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        int id = displayId;
        if (id >= 0) vdExec.execute(() -> Server.setSurface(id, null));
    }

    private void launchApp() {
        GlassService s = GlassService.instance;
        if (s == null || pkg == null || displayId < 0) return;
        int id = displayId;
        s.launchOnDisplay(pkg, id, () -> {
            launched = true;
            launchedAt = android.os.SystemClock.uptimeMillis();
            // 在开完的时候才取：开的过程中（am start 要几百毫秒）才登记进来的也要执行
            // （以前开始时就取走，「回到会议」、通知跳转这类晚一步登记的就被丢了，2026-11-20 抓到）
            Runnable after = afterLaunch;
            afterLaunch = null;
            if (after != null) h.postDelayed(after, 600);
        });
    }

    // ---------------- 输入转发 ----------------
    //  窗口里的坐标乘以 scale 就是虚拟屏的坐标（虚拟屏按手机密度画、缩小显示，见 layoutSurface）。

    private void forwardTouch(MotionEvent e) {
        int id = displayId;
        if (id < 0) return;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) touchDown = android.os.SystemClock.uptimeMillis();
        if (a != MotionEvent.ACTION_DOWN && a != MotionEvent.ACTION_MOVE && a != MotionEvent.ACTION_UP
                && a != MotionEvent.ACTION_CANCEL) return;
        Server.inject(id, ShellServer.KIND_TOUCH, a == MotionEvent.ACTION_CANCEL ? MotionEvent.ACTION_UP : a,
                e.getX() * scale, e.getY() * scale, 0, 0, 0, touchDown);
    }

    private boolean forwardGeneric(MotionEvent e) {
        int id = displayId;
        if (id < 0) return false;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_HOVER_ENTER) {
            Server.inject(id, ShellServer.KIND_MOUSE, MotionEvent.ACTION_HOVER_MOVE, e.getX() * scale, e.getY() * scale, 0, 0, 0, 0);
            return true;
        }
        if (a == MotionEvent.ACTION_SCROLL) {
            Server.inject(id, ShellServer.KIND_MOUSE, MotionEvent.ACTION_SCROLL, e.getX() * scale, e.getY() * scale, 0,
                    e.getAxisValue(MotionEvent.AXIS_VSCROLL), e.getAxisValue(MotionEvent.AXIS_HSCROLL), 0);
            return true;
        }
        return false;
    }

    /** 返回 → 虚拟屏上 App 的返回（App 自己退到底了也不关这个窗口；关窗口用标题栏的 ✕） */
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && displayId >= 0) { sendBack(); return true; }
        return super.onKeyDown(keyCode, event);
    }

    @Override public void onBackPressed() {
        if (displayId >= 0) sendBack();
        else super.onBackPressed();
    }

    /** 返回：发给虚拟屏上的 App，然后看它是不是退到底了（触控板、按键都走这里） */
    void sendBack() {
        Log.i(TAG, "返回 → 虚拟屏 " + displayId);
        Server.key(displayId, KeyEvent.KEYCODE_BACK);
        GlassService s = GlassService.instance;
        if (s != null) s.afterWindowBack(this);
    }

    // ---------------- 收尾 ----------------

    @Override public void finish() {
        closing = true;
        super.finish();
    }

    @Override protected void onDestroy() {
        closing = true;
        int id = displayId;
        displayId = -1;
        String p = pkg;
        if (id >= 0) vdExec.execute(() -> {
            Server.releaseDisplay(id);                                   // App 回到手机
            GlassService s = GlassService.instance;
            if (s != null) s.repairAfterWindow(p);
        });
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
