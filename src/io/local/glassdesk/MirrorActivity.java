package io.local.glassdesk;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 眼镜上的映射窗口：手机形状、居中，实时显示手机画面（MirrorService 的虚拟屏画进这里的 Surface）。
 * 在手机上直接操作；手机右上角的「返回眼镜」回到眼镜上的其他 App。
 */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback, DisplayManager.DisplayListener {
    static volatile MirrorActivity instance;

    private SurfaceView sv;
    private FrameLayout root;
    private DisplayManager dm;
    private TextView rotateHint;
    private boolean phoneLandscape;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        dm = getSystemService(DisplayManager.class);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        root.addView(sv);
        TextView hint = new TextView(this);
        hint.setText("手机画面映射中 · 直接在手机上操作 · 点手机上的 👓 悬浮球切换 App 或回到眼镜");
        hint.setTextColor(0xFF666666);
        hint.setTextSize(12);
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START));
        // 手机被 App 转成横屏（抖音全屏）：你还竖着拿的话，划的方向全错了，提示一下
        rotateHint = new TextView(this);
        rotateHint.setText("手机横屏了 · 把手机横过来拿，划动方向才对");
        rotateHint.setTextColor(Color.WHITE);
        rotateHint.setTextSize(18);
        rotateHint.setPadding(32, 16, 32, 16);
        android.graphics.drawable.GradientDrawable hb = new android.graphics.drawable.GradientDrawable();
        hb.setCornerRadius(24);
        hb.setColor(0xCC000000);
        rotateHint.setBackground(hb);
        rotateHint.setVisibility(android.view.View.GONE);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hlp.topMargin = 40;
        root.addView(rotateHint, hlp);
        setContentView(root);
        dm.registerDisplayListener(this, null);
        root.post(this::layoutMirror);
    }

    /** 按手机屏现在的方向和比例，在窗口里摆一个尽量大的同比例画面 */
    private void layoutMirror() {
        Rect win = getWindowManager().getCurrentWindowMetrics().getBounds();
        int ww = root.getWidth() > 0 ? root.getWidth() : win.width();
        int wh = root.getHeight() > 0 ? root.getHeight() : win.height();
        Display phone = dm.getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        if (phone != null) phone.getRealSize(p); else p.set(1080, 2376);
        if (ww <= 0 || wh <= 0 || p.x <= 0 || p.y <= 0) return;
        float scale = Math.min(ww / (float) p.x, wh / (float) p.y);
        int w = Math.round(p.x * scale), hgt = Math.round(p.y * scale);
        w -= w % 2; hgt -= hgt % 2;
        sv.getHolder().setFixedSize(w, hgt);
        sv.setLayoutParams(new FrameLayout.LayoutParams(w, hgt, Gravity.CENTER));
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        root.post(this::layoutMirror);           // 被最大化、或眼镜分辨率变了
    }

    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY) return;
        root.post(this::layoutMirror);                       // 手机转横/转竖
        Display phone = dm.getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        if (phone != null) phone.getRealSize(p);
        boolean land = p.x > p.y;
        if (land && !phoneLandscape) {
            rotateHint.setVisibility(android.view.View.VISIBLE);
            root.postDelayed(() -> rotateHint.setVisibility(android.view.View.GONE), 3500);
        }
        phoneLandscape = land;
    }
    @Override public void onDisplayAdded(int id) { }
    @Override public void onDisplayRemoved(int id) { }

    @Override public void surfaceCreated(SurfaceHolder holder) { }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int hgt) {
        MirrorService m = MirrorService.instance;
        if (m != null) m.attach(holder.getSurface(), w, hgt);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        MirrorService m = MirrorService.instance;
        if (m != null) m.detach();
    }

    /** 在眼镜上看得见（onStart 到 onStop 之间） */
    volatile boolean visible;

    @Override protected void onStart() {
        super.onStart();
        visible = true;
    }

    /** 露出来 = 你在看手机画面：手机自动变直接触摸 */
    @Override protected void onResume() {
        super.onResume();
        GlassService s = GlassService.instance;
        if (s != null) s.onMirrorWindowShown();
    }

    /** 被眼镜上别的 App 盖住：手机自动回到黑屏触控板（自己关掉的不算） */
    @Override protected void onStop() {
        visible = false;
        super.onStop();
        GlassService s = GlassService.instance;
        if (s != null && !isFinishing()) s.onMirrorWindowHidden();
    }

    @Override protected void onDestroy() {
        dm.unregisterDisplayListener(this);
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
