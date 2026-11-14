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

    static volatile AppWindowActivity instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    private SurfaceView sv;
    private TextView hint;
    private String pkg;
    private volatile int displayId = -1;
    private int vw, vh, vdpi;
    private boolean launched;
    private Runnable afterLaunch;
    private long touchDown;

    int displayId() { return displayId; }
    void markClosing() { closing = true; }
    String pkg() { return pkg; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        pkg = getIntent().getStringExtra(EXTRA_PKG);
        FrameLayout root = new FrameLayout(this);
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
        if (displayId >= 0) launchApp();
    }

    /** 通知跳转这类：虚拟屏好了以后在上面执行 */
    void runOnVirtualDisplay(Runnable r) {
        if (displayId >= 0 && launched) r.run(); else afterLaunch = r;
    }

    /** 竖着的手机形状，尽量高；宽高比 0.62，App 看到的是 400dp 宽 */
    private void layoutSurface(FrameLayout root) {
        int ww = root.getWidth(), wh = root.getHeight();
        if (ww <= 0 || wh <= 0) return;
        int hgt = wh - (wh % 2), w = Math.min(ww, Math.round(hgt * 0.62f));
        w -= w % 2;
        sv.getHolder().setFixedSize(w, hgt);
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
        int dpi = Math.max(120, Math.round(w * 160f / LAYOUT_DP));
        new Thread(() -> {
            if (displayId < 0) {
                if (!onGlasses()) return;
                int id = Server.createDisplay("GlassDesk " + pkg, w, hgt, dpi, holder.getSurface());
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
                Server.setSurface(displayId, holder.getSurface());
                if (resized && launched) Shell.fillDisplay(pkg, displayId, w, hgt);   // 窗口被最大化：App 跟着铺满新尺寸
            }
        }, "glassdesk-appwin").start();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        int id = displayId;
        if (id >= 0) new Thread(() -> Server.setSurface(id, null), "glassdesk-appwin").start();
    }

    private void launchApp() {
        GlassService s = GlassService.instance;
        if (s == null || pkg == null || displayId < 0) return;
        int id = displayId;
        Runnable after = afterLaunch;
        afterLaunch = null;
        s.launchOnDisplay(pkg, id, () -> {
            launched = true;
            if (after != null) h.postDelayed(after, 600);
        });
    }

    // ---------------- 输入转发 ----------------
    //  窗口里的坐标就是虚拟屏的坐标（虚拟屏按 SurfaceView 的像素大小建的）。

    private void forwardTouch(MotionEvent e) {
        int id = displayId;
        if (id < 0) return;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) touchDown = android.os.SystemClock.uptimeMillis();
        if (a != MotionEvent.ACTION_DOWN && a != MotionEvent.ACTION_MOVE && a != MotionEvent.ACTION_UP
                && a != MotionEvent.ACTION_CANCEL) return;
        Server.inject(id, ShellServer.KIND_TOUCH, a == MotionEvent.ACTION_CANCEL ? MotionEvent.ACTION_UP : a,
                e.getX(), e.getY(), 0, 0, 0, touchDown);
    }

    private boolean forwardGeneric(MotionEvent e) {
        int id = displayId;
        if (id < 0) return false;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_HOVER_ENTER) {
            Server.inject(id, ShellServer.KIND_MOUSE, MotionEvent.ACTION_HOVER_MOVE, e.getX(), e.getY(), 0, 0, 0, 0);
            return true;
        }
        if (a == MotionEvent.ACTION_SCROLL) {
            Server.inject(id, ShellServer.KIND_MOUSE, MotionEvent.ACTION_SCROLL, e.getX(), e.getY(), 0,
                    e.getAxisValue(MotionEvent.AXIS_VSCROLL), e.getAxisValue(MotionEvent.AXIS_HSCROLL), 0);
            return true;
        }
        return false;
    }

    /** 返回 → 虚拟屏上 App 的返回（App 自己退到底了也不关这个窗口；关窗口用标题栏的 ✕） */
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && displayId >= 0) { Server.key(displayId, KeyEvent.KEYCODE_BACK); return true; }
        return super.onKeyDown(keyCode, event);
    }

    @Override public void onBackPressed() {
        if (displayId >= 0) Server.key(displayId, KeyEvent.KEYCODE_BACK);
        else super.onBackPressed();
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
        if (id >= 0) new Thread(() -> {
            Server.releaseDisplay(id);                                   // App 回到手机
            GlassService s = GlassService.instance;
            if (s != null) s.repairAfterWindow(p);
        }, "glassdesk-appwin").start();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
