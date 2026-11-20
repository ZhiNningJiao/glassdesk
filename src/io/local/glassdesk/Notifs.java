package io.local.glassdesk;

import android.app.ActivityOptions;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 眼镜上的通知：无障碍本来就能收到通知事件（带 Notification 本体），不用再开「通知使用权」。
 *  - 新通知 → 眼镜右上角弹横幅 5 秒，光标点它 = 在眼镜上打开（发通知自带的 PendingIntent，指定眼镜屏）
 *  - 最近 50 条存在内存里，眼镜启动器的「通知」栏能翻
 */
final class Notifs {
    static final String TAG = "GlassDesk.Notifs";
    static final int MAX = 50;

    static final class Item {
        String pkg, app, title, text;
        long when;
        PendingIntent intent;
        boolean read;
    }

    static final List<Item> items = new ArrayList<>();   // 新的在前
    static int unread() {
        int n = 0;
        for (Item i : items) if (!i.read) n++;
        return n;
    }

    private final GlassService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private View banner;
    private WindowManager bannerWm;
    private final Runnable hideBanner = this::removeBanner;

    Notifs(GlassService svc) { this.svc = svc; }

    void onEvent(AccessibilityEvent e) {
        if (e.getPackageName() == null) return;
        String pkg = e.getPackageName().toString();
        if (pkg.equals(svc.getPackageName()) || pkg.equals("android") || pkg.startsWith("com.android.systemui")) return;
        if (!(e.getParcelableData() instanceof Notification)) return;     // Toast 也走这个事件，过滤掉
        Notification n = (Notification) e.getParcelableData();
        // 飞书会议的前台通知（「xxx 的视频会议 · 会议进行中」）：记下它的跳转，「回到会议」用；不当普通通知弹
        if (GlassService.LARK.equals(pkg) && "vc_foreground".equals(n.getChannelId())) {
            svc.meetingIntent = n.contentIntent;
            return;
        }
        if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;     // 下载进度、音乐播放这类常驻的不弹
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        Bundle ex = n.extras;
        Item it = new Item();
        it.pkg = pkg;
        it.app = appLabel(pkg);
        it.title = ex == null ? null : str(ex.getCharSequence(Notification.EXTRA_TITLE));
        it.text = ex == null ? null : str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (TextUtils.isEmpty(it.text) && ex != null) it.text = str(ex.getCharSequence(Notification.EXTRA_TEXT));
        if (TextUtils.isEmpty(it.title) && TextUtils.isEmpty(it.text)) {
            List<CharSequence> t = e.getText();
            it.text = t == null || t.isEmpty() ? null : str(t.get(0));
        }
        if (TextUtils.isEmpty(it.title) && TextUtils.isEmpty(it.text)) return;
        it.when = n.when > 0 ? n.when : System.currentTimeMillis();
        it.intent = n.contentIntent;
        // 同一个 App 同样标题的更新，替换掉旧的（聊天连发、进度更新不刷屏）
        for (int i = 0; i < items.size(); i++) {
            Item o = items.get(i);
            if (o.pkg.equals(it.pkg) && TextUtils.equals(o.title, it.title) && TextUtils.equals(o.text, it.text)) {
                items.remove(i);
                break;
            }
        }
        items.add(0, it);
        while (items.size() > MAX) items.remove(items.size() - 1);
        Log.i(TAG, it.app + " | " + it.title + " | " + it.text);
        if (svc.glassesId() != -1) showBanner(it);
        svc.onNotifsChanged();
    }

    /** 在指定屏上打开通知的跳转（失败就打开 App 首页） */
    private void openOn(Item it, int did) {
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(did);
        o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
        try {
            if (it.intent != null) { it.intent.send(svc, 0, null, null, null, null, o.toBundle()); return; }
        } catch (Exception e) {
            Log.w(TAG, "contentIntent failed " + e);
        }
        Intent li = svc.getPackageManager().getLaunchIntentForPackage(it.pkg);
        if (li != null) {
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { svc.startActivity(li, o.toBundle()); } catch (Exception e) { Log.w(TAG, "launch failed " + e); }
        }
    }

    private static String str(CharSequence c) { return c == null ? null : c.toString().trim(); }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = svc.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) {
            return pkg;
        }
    }

    Drawable appIcon(String pkg) {
        try { return svc.getPackageManager().getApplicationIcon(pkg); } catch (Exception e) { return null; }
    }

    // ---------------- 打开 ----------------

    /** 在眼镜上打开这条通知：优先发通知自带的 PendingIntent，没有就打开对应 App */
    void open(Item it) {
        it.read = true;
        if (svc.isWindowApp(it.pkg) && Server.alive()) {   // 微信：在眼镜的 App 窗口（虚拟屏）里打开这条通知
            svc.openInWindow(it.pkg, id -> openOn(it, id));
            removeBanner();
            svc.onNotifsChanged();
            return;
        }
        if (svc.isMirrorApp(it.pkg)) {               // 微信这类：在手机上打开这条通知，再映射到眼镜
            svc.openMirrored(it.pkg, () -> openOn(it, android.view.Display.DEFAULT_DISPLAY));
            removeBanner();
            svc.onNotifsChanged();
            return;
        }
        int did = svc.glassesId();
        ActivityOptions o = ActivityOptions.makeBasic();
        if (did != -1) {
            o.setLaunchDisplayId(did);
            Display d = svc.getSystemService(DisplayManager.class).getDisplay(did);
            Point p = new Point();
            // 不用 setLaunchBounds：ColorOS 拔眼镜把窗口挪回手机时不清这个尺寸，App 会卡在 1920x1080 横屏（微信踩过）。靠无障碍点「最大化」铺满。
        }
        o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
        boolean ok = false;
        if (it.intent != null) {
            try {
                it.intent.send(svc, 0, null, null, null, null, o.toBundle());
                ok = true;
            } catch (Exception e) {
                Log.w(TAG, "contentIntent failed " + e);
            }
        }
        if (!ok) {
            Intent li = svc.getPackageManager().getLaunchIntentForPackage(it.pkg);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { svc.startActivity(li, o.toBundle()); } catch (Exception e) { Log.w(TAG, "launch failed " + e); }
            }
        }
        removeBanner();
        svc.onNotifsChanged();
    }

    // ---------------- 眼镜上的横幅 ----------------

    private void showBanner(Item it) {
        removeBanner();
        int did = svc.glassesId();
        Display d = svc.getSystemService(DisplayManager.class).getDisplay(did);
        if (d == null) return;
        try {
            Context wc = svc.createDisplayContext(d);
            float dp = wc.getResources().getDisplayMetrics().density;
            LinearLayout row = new LinearLayout(wc);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int pad = Math.round(12 * dp);
            row.setPadding(pad, pad, pad, pad);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xF0222833);
            bg.setCornerRadius(14 * dp);
            bg.setStroke(Math.round(dp), 0x33FFFFFF);
            row.setBackground(bg);

            ImageView iv = new ImageView(wc);
            iv.setImageDrawable(appIcon(it.pkg));
            row.addView(iv, new LinearLayout.LayoutParams(Math.round(40 * dp), Math.round(40 * dp)));

            LinearLayout col = new LinearLayout(wc);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(Math.round(12 * dp), 0, 0, 0);
            TextView t1 = new TextView(wc);
            t1.setText(it.app + (TextUtils.isEmpty(it.title) ? "" : " · " + it.title));
            t1.setTextColor(Color.WHITE);
            t1.setTextSize(15);
            t1.setSingleLine(true);
            t1.setEllipsize(TextUtils.TruncateAt.END);
            TextView t2 = new TextView(wc);
            t2.setText(it.text == null ? "" : it.text);
            t2.setTextColor(0xFFB8C0CC);
            t2.setTextSize(13);
            t2.setMaxLines(2);
            t2.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(t1);
            col.addView(t2);
            row.addView(col, new LinearLayout.LayoutParams(Math.round(340 * dp), -2));
            row.setOnClickListener(v -> open(it));

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-2, -2,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = Math.round(16 * dp);
            lp.y = Math.round(64 * dp);           // 让开窗口标题栏
            bannerWm = wc.getSystemService(WindowManager.class);
            bannerWm.addView(row, lp);
            banner = row;
            h.postDelayed(hideBanner, 6000);
        } catch (Exception e) {
            Log.w(TAG, "banner failed " + e);
        }
    }

    void removeBanner() {
        h.removeCallbacks(hideBanner);
        if (banner != null && bannerWm != null) {
            try { bannerWm.removeView(banner); } catch (Exception ignored) { }
        }
        banner = null;
    }
}
