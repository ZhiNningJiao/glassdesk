package io.local.glassdesk;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 眼镜底部的任务栏：光标移到眼镜最底边（停一下）就升起来，光标离开就收起，不占内容的地方。
 *   [◀ 返回] [⌂ 桌面] │ 眼镜上用过的 App（当前这个下面有一道线）│ [📱 手机] [🔔 未读] 时间 · 电量
 * 点 App = 切到它；📱 = 把手机画面映射进眼镜，手机变直接触摸。
 * 和光标一样放在无障碍层（在 App 和输入法上面），点击就是触控板注入的普通点击。
 */
final class Dock {
    static final String TAG = "GlassDesk.Dock";
    static final long REVEAL_MS = 150, HIDE_MS = 450;
    static final int MAX_APPS = 8;

    private final GlassService svc;
    private final Touchpad touchpad;
    private final Display display;
    private final int screenH;
    private final Handler h = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private LinearLayout bar;
    private int barHeight;
    private boolean wantShown;

    Dock(GlassService svc, Touchpad pad, Display display, int screenH) {
        this.svc = svc;
        this.touchpad = pad;
        this.display = display;
        this.screenH = screenH;
    }

    boolean shown() { return bar != null; }

    private final Runnable reveal = this::show;
    private final Runnable conceal = this::hide;

    /** 光标每动一下都调：到了最底边就准备升起，离开任务栏一段就准备收起 */
    void onPointer(float x, float y) {
        if (bar == null) {
            boolean atEdge = y >= screenH - 3;
            if (atEdge && !wantShown) { wantShown = true; h.postDelayed(reveal, REVEAL_MS); }
            else if (!atEdge && wantShown) { wantShown = false; h.removeCallbacks(reveal); }
        } else {
            boolean away = y < screenH - barHeight - 48;
            if (away) { if (!h.hasCallbacks(conceal)) h.postDelayed(conceal, HIDE_MS); }
            else h.removeCallbacks(conceal);
        }
    }

    void show() {
        wantShown = false;
        if (bar != null || display == null) return;
        try {
            Context wc = svc.createDisplayContext(display);
            float dp = wc.getResources().getDisplayMetrics().density;
            int icon = Math.round(44 * dp), pad = Math.round(8 * dp);
            bar = new LinearLayout(wc);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(pad, pad / 2, pad * 2, pad / 2);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xE6202630);
            bg.setCornerRadius(18 * dp);
            bg.setStroke(Math.round(dp), 0x33FFFFFF);
            bar.setBackground(bg);

            bar.addView(textButton(wc, "◀", "返回", () -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)));
            bar.addView(textButton(wc, "⌂", "桌面", () -> svc.openLauncherOn(null)));
            bar.addView(divider(wc));

            android.content.pm.PackageManager pm = svc.getPackageManager();
            String top = svc.topGlassesPkg();
            int added = 0;
            for (String pkg : appList()) {
                android.graphics.drawable.Drawable d;
                try { d = pm.getApplicationIcon(pkg); } catch (Exception e) { continue; }
                LinearLayout cell = new LinearLayout(wc);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(pad / 2, pad / 2, pad / 2, 0);
                ImageView iv = new ImageView(wc);
                iv.setImageDrawable(d);
                cell.addView(iv, new LinearLayout.LayoutParams(icon, icon));
                View mark = new View(wc);
                GradientDrawable mb = new GradientDrawable();
                mb.setCornerRadius(2 * dp);
                mb.setColor(pkg.equals(top) ? 0xFF7CB7FF : Color.TRANSPARENT);
                mark.setBackground(mb);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Math.round(18 * dp), Math.round(3 * dp));
                mlp.topMargin = Math.round(3 * dp);
                cell.addView(mark, mlp);
                cell.setOnClickListener(v -> { hide(); svc.bringToFront(pkg); });
                bar.addView(cell);
                added++;
            }
            if (added > 0) bar.addView(divider(wc));

            bar.addView(textButton(wc, "📱", "手机", () -> svc.openMirrored(null, null)));
            int n = Notifs.unread();
            bar.addView(textButton(wc, "🔔", n > 0 ? String.valueOf(n) : "通知", () -> svc.openLauncherOn("通知")));

            TextView clock = new TextView(wc);
            clock.setText(new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(new java.util.Date())
                    + "\n" + battery() + "%");
            clock.setTextColor(0xFFB8C0CC);
            clock.setTextSize(13);
            clock.setGravity(Gravity.CENTER);
            clock.setPadding(pad, 0, 0, 0);
            bar.addView(clock);

            // 窗口用 WRAP_CONTENT 的话，系统先按「对话框宽度」量，最右边的时钟会被挤成 3px 宽、整条被撑高。
            // 先按内容自己量出需要的尺寸，再用这个尺寸开窗口。
            bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(bar.getMeasuredWidth(), bar.getMeasuredHeight(),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.y = Math.round(6 * dp);
            lp.setTitle("GlassDeskDock");
            wm = wc.getSystemService(WindowManager.class);
            wm.addView(bar, lp);
            barHeight = bar.getMeasuredHeight() + Math.round(6 * dp);
            touchpad.raisePointer();             // 光标要在任务栏上面
        } catch (Exception e) {
            Log.w(TAG, "dock failed " + e);
            bar = null;
        }
    }

    void hide() {
        h.removeCallbacks(conceal);
        h.removeCallbacks(reveal);
        wantShown = false;
        if (bar != null && wm != null) {
            try { wm.removeView(bar); } catch (Exception ignored) { }
        }
        bar = null;
    }

    void destroy() {
        hide();
        h.removeCallbacksAndMessages(null);
    }

    /** 眼镜上用过的 App（最近的在前），映射类的不放（它们在 📱 里） */
    private List<String> appList() {
        List<String> out = new ArrayList<>();
        for (String p : svc.recentPkgs()) {
            if (p == null || p.isEmpty() || svc.isMirrorApp(p) || out.contains(p)) continue;
            out.add(p);
            if (out.size() >= MAX_APPS) break;
        }
        return out;
    }

    private int battery() {
        BatteryManager bm = svc.getSystemService(BatteryManager.class);
        return bm == null ? 0 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
    }

    private View divider(Context wc) {
        float dp = wc.getResources().getDisplayMetrics().density;
        View v = new View(wc);
        v.setBackgroundColor(0x33FFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.round(dp), Math.round(36 * dp));
        lp.setMargins(Math.round(8 * dp), 0, Math.round(8 * dp), 0);
        v.setLayoutParams(lp);
        return v;
    }

    private View textButton(Context wc, String glyph, String label, Runnable r) {
        float dp = wc.getResources().getDisplayMetrics().density;
        TextView t = new TextView(wc);
        t.setText(glyph + "\n" + label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        int p = Math.round(8 * dp);
        t.setPadding(p, p / 2, p, p / 2);
        t.setMinWidth(Math.round(52 * dp));
        t.setOnClickListener(v -> { hide(); r.run(); });
        return t;
    }
}
