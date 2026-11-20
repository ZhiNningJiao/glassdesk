package io.local.glassdesk;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;

/**
 * 手机黑屏 = 眼镜的触控板。
 *  单指滑动 → 移动眼镜上的光标（GlassDesk 自己画的）
 *  单指轻点 → 在光标处点击
 *  单指按住 0.4s（震一下）→ 进入「按住」：不动松手 = 长按；接着移动 = 拖拽
 *      （拖拽 = 在眼镜上按住光标处并跟着手指拖，3D 视图转视角、拖窗口、选文字都靠它）
 *  双指上下滑 → 滚动；双指捏合/张开 → 缩放；双指轻点 → 返回
 *  双指按住 0.6s → 按眼镜上 Typeless 键盘的麦克风（开始/结束说话）
 *  三指轻点 → 眼镜启动器；三指按住 1s → 退出黑屏触控板
 *  四指轻点 → 切换「陀螺仪 / 触控板」模式（眼镜上会提示当前模式）
 *  手机陀螺仪 = 空鼠：转动/倾斜手机移动光标（速度自适应低通滤波）。陀螺仪模式下手机屏分区（见「分区」一节）：
 *      上方：桌面 | 多任务；中间一整块：点击（真鼠标：手指按下 = 键按下，按着转手机 = 拖，松手 = 抬起），
 *      左右边缘往里滑 = 返回，双指滑 = 滚轮；最下面：复位
 * 注入：有 shell 小服务时走真鼠标（悬停、按键、滚轮）；没有时退回无障碍 dispatchGesture + setDisplayId(眼镜)。
 * 上面这些多指手势是触控板模式的；陀螺仪模式下多指手势照样能用（第二根手指落下时分区动作作废）。
 */
final class Touchpad {
    static final String TAG = "GlassDesk.Touchpad";

    private final GlassService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final int displayId;
    private final int screenW, screenH;

    private WindowManager pointerWm;
    private View pointer;
    private WindowManager.LayoutParams pointerLp;
    float px, py;                       // 光标位置（眼镜屏像素）
    private float hx, hy;               // 注入的那根手指要去的位置（拖拽时 = 光标；滚动时只动 y）
    private boolean scrolling;          // 当前这根注入手指是在做双指滚动

    // ---- 边缘手势（像手机一样）：底部上滑 = 多任务；顶部下滑 = 通知；左/右边缘往里滑 = 返回
    private static final int EDGE_NONE = 0, EDGE_BOTTOM = 1, EDGE_TOP = 2, EDGE_LEFT = 3, EDGE_RIGHT = 4;
    private int edge;
    private float edgeX0, edgeY0;

    private int edgeAt(float x, float y) {
        if (hapticView == null) return EDGE_NONE;
        int w = hapticView.getWidth(), hh = hapticView.getHeight();
        if (w == 0 || hh == 0) return EDGE_NONE;
        if (y < hh * 0.10f) return EDGE_TOP;
        if (x < w * 0.07f) return EDGE_LEFT;
        if (x > w * 0.93f) return EDGE_RIGHT;
        return EDGE_NONE;
    }

    /** 抬手时判断边缘手势是否成立；成立返回 true（这一下就不再当点击/移动处理） */
    private boolean finishEdge(float x, float y) {
        if (edge == EDGE_NONE || hapticView == null) return false;
        int w = hapticView.getWidth(), hh = hapticView.getHeight();
        float dx = x - edgeX0, dy = y - edgeY0;
        int e = edge;
        edge = EDGE_NONE;
        if (e == EDGE_TOP && dy > hh * 0.10f) { haptic(HapticFeedbackConstants.LONG_PRESS); svc.openLauncherOn("通知"); return true; }
        if ((e == EDGE_LEFT && dx > w * 0.22f) || (e == EDGE_RIGHT && dx < -w * 0.22f)) {
            haptic(HapticFeedbackConstants.KEYBOARD_TAP);
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            return true;
        }
        return false;
    }

    // ---- 上划看后台（我定的口径）：手机屏下 1/4 起手，往上划一段就算，不要求速度
    //  不锁光标：划的过程中光标照常走，判定成功后把光标退回按下时的位置
    static final float FLICK_ZONE = 0.75f;      // 起手点在手机屏下 1/4
    static final float FLICK_MIN_DY = 0.06f;    // 至少往上划屏高的 6%（约 140px）
    static final long FLICK_MAX_MS = 2000;      // 只排除拖泥带水超过 2 秒的
    private boolean flickCandidate;
    private float flickPx, flickPy;             // 按下时的光标位置

    private boolean finishFlick(float x, float y, long dt) {
        if (!flickCandidate || hapticView == null) return false;
        flickCandidate = false;
        int hh = hapticView.getHeight();
        float dx = x - edgeX0, dy = y - edgeY0;
        if (dy > -hh * FLICK_MIN_DY) return false;                 // 不够往上
        if (Math.abs(dx) > Math.abs(dy) * 0.9f) return false;      // 太斜，当成普通移动
        float speed = -dy / Math.max(1, dt);
        if (dt > FLICK_MAX_MS) return false;
        px = flickPx;
        py = flickPy;
        placePointer();
        haptic(HapticFeedbackConstants.LONG_PRESS);
        showRecents();
        Log.i(TAG, "flick up: dy=" + Math.round(dy) + " dt=" + dt + " speed=" + String.format(java.util.Locale.ROOT, "%.2f", speed));
        return true;
    }

    // ---------------- 多任务：眼镜上弹一排卡片，光标点哪个切到哪个 ----------------

    private View recents;
    private WindowManager recentsWm;

    boolean recentsShown() { return recents != null; }

    void showRecents() {
        hideRecents();
        DisplayManager dm = svc.getSystemService(DisplayManager.class);
        Display d = dm.getDisplay(displayId);
        if (d == null) return;
        try {
            Context wc = svc.createDisplayContext(d);
            float dp = wc.getResources().getDisplayMetrics().density;
            android.widget.FrameLayout dim = new android.widget.FrameLayout(wc);
            dim.setBackgroundColor(0xB3000000);
            dim.setOnClickListener(v -> hideRecents());             // 点空白处关掉

            LinearLayout col = new LinearLayout(wc);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            android.widget.TextView title = new android.widget.TextView(wc);
            title.setText("后台 · 点卡片切换，点卡片右上角 ✕ 从列表移除，点空白处返回");
            title.setTextColor(0xFFB8C0CC);
            title.setTextSize(14);
            title.setPadding(0, 0, 0, Math.round(18 * dp));
            col.addView(title);

            LinearLayout row = new LinearLayout(wc);
            row.setOrientation(LinearLayout.HORIZONTAL);
            android.content.pm.PackageManager pm = svc.getPackageManager();
            java.util.List<String> pkgs = new java.util.ArrayList<>();
            pkgs.add(svc.getPackageName());                           // 第一张永远是「桌面」
            for (String p : svc.recentPkgs()) if (!pkgs.contains(p)) pkgs.add(p);
            for (String pkg : pkgs) {
                boolean home = pkg.equals(svc.getPackageName());
                LinearLayout card = new LinearLayout(wc);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                int pad = Math.round(14 * dp);
                card.setPadding(pad, pad, pad, pad);
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(0xFF222833);
                bg.setCornerRadius(18 * dp);
                bg.setStroke(Math.round(dp), 0x33FFFFFF);
                card.setBackground(bg);
                android.widget.TextView x = new android.widget.TextView(wc);
                x.setText(home ? " " : "✕");
                x.setTextColor(0xFF8A93A3);
                x.setTextSize(14);
                x.setGravity(Gravity.END);
                if (!home) x.setOnClickListener(v -> { svc.forgetApp(pkg); showRecents(); });
                card.addView(x, new LinearLayout.LayoutParams(-1, -2));
                android.widget.ImageView iv = new android.widget.ImageView(wc);
                try { iv.setImageDrawable(home ? wc.getDrawable(android.R.drawable.ic_menu_view) : pm.getApplicationIcon(pkg)); } catch (Exception ignored) { }
                card.addView(iv, new LinearLayout.LayoutParams(Math.round(72 * dp), Math.round(72 * dp)));
                android.widget.TextView name = new android.widget.TextView(wc);
                String label = home ? "桌面" : pkg;
                if (!home) try { label = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))); } catch (Exception ignored) { }
                name.setText(label);
                name.setTextColor(Color.WHITE);
                name.setTextSize(15);
                name.setGravity(Gravity.CENTER);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(Math.round(120 * dp), -2);
                nlp.topMargin = Math.round(10 * dp);
                card.addView(name, nlp);
                card.setOnClickListener(v -> {
                    hideRecents();
                    if (home) svc.openLauncherOn(null); else svc.bringToFront(pkg);
                });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                clp.setMargins(Math.round(10 * dp), 0, Math.round(10 * dp), 0);
                row.addView(card, clp);
            }
            android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(wc);
            hs.addView(row);
            col.addView(hs);
            dim.addView(col, new android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            recentsWm = wc.getSystemService(WindowManager.class);
            recentsWm.addView(dim, lp);
            recents = dim;
            if (dock != null) dock.hide();
            raisePointer();                                            // 光标要盖在多任务层上面
        } catch (Exception e) {
            Log.w(TAG, "recents failed " + e);
        }
    }

    void hideRecents() {
        if (recents != null && recentsWm != null) {
            try { recentsWm.removeView(recents); } catch (Exception ignored) { }
        }
        recents = null;
    }

    // ---- 手势状态 ----
    private int maxFingers;
    private long downTime;
    private float lastX, lastY;                 // 单指
    private float lastCx, lastCy;               // 多指质心
    private float totalMove;
    private boolean threeHoldFired;
    private boolean gestureInFlight;

    // 双指：先判定是滚动还是捏合，判定后锁定
    private static final int TWO_UNDECIDED = 0, TWO_SCROLL = 1, TWO_PINCH = 2;
    private int twoMode;
    private float twoStartDist, twoStartCx, twoStartCy, lastDist, pinchSentDist;
    private float scrollAccum;

    // 按住/拖拽：一条持续的注入笔画，分段 continueStroke
    private boolean holding;            // 已进入按住状态（注入的手指已按下）
    private boolean holdEnding;
    private boolean dragMoved;
    private long holdStart;
    private GestureDescription.StrokeDescription holdStroke;
    private float sentX, sentY;
    private boolean holdInFlight;

    static final float TAP_SLOP = 18f;          // 手机像素
    static final long TAP_MAX_MS = 220;
    static final long HOLD_MS = 400;
    static final long LONG_PRESS_MIN_MS = 650;  // 不动松手时，注入的按住至少这么久，App 才认长按
    static final long THREE_HOLD_MS = 1000;
    static final float GAIN = 1.5f;             // 光标基础倍率
    static final float ACCEL = 0.035f;          // 速度加成
    static final float DRAG_GAIN = 1.3f;        // 拖拽时不加速，便于精细转视角
    static final float SCROLL_GAIN = 2.2f;

    private final Runnable holdTimer = this::onHold;
    private final Runnable threeHold = this::onThreeHold;
    private final Runnable twoHold = this::onTwoHold;
    private boolean twoHoldFired;
    static final long TWO_HOLD_MS = 600;

    private void onTwoHold() {
        if (maxFingers == 2 && twoMode == TWO_UNDECIDED && totalMove < TAP_SLOP * 3) {
            twoHoldFired = true;
            pressVoiceKey();
        }
    }
    private final Runnable holdKeepAlive = this::pumpHold;

    private View hapticView;

    Touchpad(GlassService svc, int displayId) {
        this.svc = svc;
        this.displayId = displayId;
        DisplayManager dm = svc.getSystemService(DisplayManager.class);
        Display d = dm.getDisplay(displayId);
        Point p = new Point();
        if (d != null) d.getRealSize(p); else p.set(1920, 1080);
        screenW = p.x;
        screenH = p.y;
        px = screenW / 2f;
        py = screenH / 2f;
        if (d != null) showPointer(d);
        gyroOn = !"touchpad".equals(svc.prefs().getString("pointer_mode", "gyro"));
        startGyro();
        if (d != null) showPill(d);
        dock = new Dock(svc, this, d, screenH);
        if (d != null) {
            try { wheelUnit = android.view.ViewConfiguration.get(svc.createDisplayContext(d)).getScaledVerticalScrollFactor(); }
            catch (Exception ignored) { }
            if (wheelUnit < 8) wheelUnit = 64f;
        }
        h.postDelayed(() -> showHint(gyroOn ? "陀螺仪模式 · 点 = 点击 · 双指滑 = 滚动 · 边缘往里滑 = 返回 · 光标碰顶边出顶栏" : "触控板模式 · 四指轻点切到陀螺仪"), 800);
    }

    // ---------------- 模式：陀螺仪 / 触控板 ----------------

    boolean isGyro() { return gyroOn; }

    void setGyro(boolean on) {
        gyroOn = on;
        svc.prefs().edit().putString("pointer_mode", on ? "gyro" : "touchpad").apply();
        showHint(on ? "陀螺仪模式：转手机移光标，点屏幕 = 点击，双指滑 = 滚动，边缘往里滑 = 返回，最下面复位" : "触控板模式：手指滑动移动光标");
        if (zoneView != null) zoneView.invalidate();
        updatePill();
        Log.i(TAG, "mode " + (on ? "gyro" : "touchpad"));
    }

    // ---------------- 眼镜顶栏：平时藏着，光标碰到最顶边才滑出来（和底部任务栏一样） ----------------
    //  [陀螺仪/触控板] [📱 手机] [🔔 未读] [🏠 通用 / 💼 工作中] [时间 电量] | 某 App [📲 加入映射] [✕ 关闭]，用光标点
    //  后面三个只在眼镜最上层是普通 App 时出现：
    //   - 加入映射：看着不对劲（字被切掉之类）就点，加进映射名单、马上改到手机主屏上跑；
    //     成对的「移出映射」在映射时手机上 👓 悬浮球面板的第一行（映射时眼镜上没有光标，点的是手机）；
    //   - 关闭：眼镜屏默认全屏后全屏 App 没有系统标题栏了，关 App 的 ✕ 挪到这里（要增强模式）。

    static final long PILL_REVEAL_MS = 120, PILL_HIDE_MS = 450;
    private LinearLayout pill;
    private android.widget.TextView pillMode, pillBell, pillPhone, pillWork, pillMeet, pillStatus, pillApp, pillMirror, pillClose;
    private String pillAppPkg;
    private WindowManager pillWm;
    private WindowManager.LayoutParams pillLp;
    private boolean pillShown, pillWant;
    private int pillBottom;
    private final Runnable pillReveal = () -> setPillShown(true);
    private final Runnable pillConceal = () -> setPillShown(false);

    /** 光标每动一下都调：到最顶边就准备滑出，离开顶栏一段就准备收起 */
    private void pillOnPointer(float y) {
        if (pill == null) return;
        if (!pillShown) {
            boolean atEdge = y <= 2;
            if (atEdge && !pillWant) { pillWant = true; h.postDelayed(pillReveal, PILL_REVEAL_MS); }
            else if (!atEdge && pillWant) { pillWant = false; h.removeCallbacks(pillReveal); }
        } else {
            boolean away = y > pillBottom + 60;
            if (away) { if (!h.hasCallbacks(pillConceal)) h.postDelayed(pillConceal, PILL_HIDE_MS); }
            else h.removeCallbacks(pillConceal);
        }
    }

    private void setPillShown(boolean on) {
        pillWant = false;
        if (pill == null || pillWm == null || on == pillShown) return;
        try {
            if (on) {
                updatePill();
                svc.refreshMeeting(changed -> { if (changed) updatePill(); });   // 有没有会议在开：查完再补上按钮
                pillWm.addView(pill, pillLp);
                pill.post(() -> pillBottom = pillLp.y + pill.getHeight());
                raisePointer();
            } else {
                pillWm.removeView(pill);
            }
            pillShown = on;
        } catch (Exception e) {
            Log.w(TAG, "pill " + on + " failed " + e);
        }
    }

    private void showPill(Display d) {
        try {
            Context wc = svc.createDisplayContext(d);
            float dp = wc.getResources().getDisplayMetrics().density;
            pill = new LinearLayout(wc);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xF0202630);
            bg.setCornerRadius(16 * dp);
            pill.setBackground(bg);
            int ph = Math.round(12 * dp), pv = Math.round(5 * dp);
            pillMode = new android.widget.TextView(wc);
            pillMode.setTextColor(Color.WHITE);
            pillMode.setTextSize(13);
            pillMode.setPadding(ph, pv, ph, pv);
            pillMode.setOnClickListener(v -> setGyro(!gyroOn));
            pillBell = new android.widget.TextView(wc);
            pillBell.setTextColor(Color.WHITE);
            pillBell.setTextSize(13);
            pillBell.setPadding(ph, pv, ph, pv);
            pillBell.setOnClickListener(v -> svc.openLauncherOn("通知"));
            // 切到「手滑」：把手机现在的画面映射到眼镜，直接在手机上操作
            pillPhone = new android.widget.TextView(wc);
            pillPhone.setTextColor(Color.WHITE);
            pillPhone.setTextSize(13);
            pillPhone.setPadding(ph, pv, ph, pv);
            pillPhone.setText("📱 手机");
            pillPhone.setOnClickListener(v -> svc.openMirrored(null, null));
            // 通用 / 工作模式开关
            pillWork = new android.widget.TextView(wc);
            pillWork.setTextColor(Color.WHITE);
            pillWork.setTextSize(13);
            pillWork.setPadding(ph, pv, ph, pv);
            pillWork.setOnClickListener(v -> { setPillShown(false); svc.toggleWorkMode(); });
            // 飞书会议在开：回到会议（会议的悬浮窗在手机主屏上，眼镜里点不着）
            pillMeet = new android.widget.TextView(wc);
            pillMeet.setTextColor(0xFF7CE0A0);
            pillMeet.setTextSize(13);
            pillMeet.setPadding(ph, pv, ph, pv);
            pillMeet.setText("📞 回到会议");
            pillMeet.setOnClickListener(v -> { setPillShown(false); svc.openMeeting(); });
            pillStatus = new android.widget.TextView(wc);
            pillStatus.setTextColor(0xFFB8C0CC);
            pillStatus.setTextSize(13);
            pillStatus.setPadding(ph, pv, ph, pv);
            pillApp = new android.widget.TextView(wc);
            pillApp.setTextColor(0xFF8A93A3);
            pillApp.setTextSize(13);
            pillApp.setPadding(ph, pv, 0, pv);
            pillMirror = new android.widget.TextView(wc);
            pillMirror.setTextColor(0xFF8AB4F8);
            pillMirror.setTextSize(13);
            pillMirror.setPadding(ph, pv, ph, pv);
            pillMirror.setText("📲 加入映射");
            pillMirror.setOnClickListener(v -> {
                String p = pillAppPkg;
                setPillShown(false);
                if (p != null) { showHint(svc.appLabel(p) + " 以后都在手机上跑、映射过来"); svc.addToMirror(p); }
            });
            pillClose = new android.widget.TextView(wc);
            pillClose.setTextColor(0xFFFF8A80);
            pillClose.setTextSize(13);
            pillClose.setPadding(ph, pv, ph, pv);
            pillClose.setText("✕ 关闭");
            pillClose.setOnClickListener(v -> {
                String p = pillAppPkg;
                setPillShown(false);
                if (p != null) { svc.closeOnGlasses(p); showHint("已关闭 " + svc.appLabel(p)); }
            });
            pill.addView(pillMode);
            pill.addView(pillPhone);
            pill.addView(pillBell);
            pill.addView(pillWork);
            pill.addView(pillMeet);
            pill.addView(pillStatus);
            pill.addView(pillApp);
            pill.addView(pillMirror);
            pill.addView(pillClose);
            pillLp = new WindowManager.LayoutParams(-2, -2,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            pillLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            pillLp.y = Math.round(4 * dp);
            pillWm = wc.getSystemService(WindowManager.class);
            updatePill();
        } catch (Exception e) {
            Log.w(TAG, "pill failed " + e);
        }
    }

    void updatePill() {
        if (pillMode == null) return;
        pillMode.setText(gyroOn ? "🎯 陀螺仪" : "👆 触控板");
        boolean work = svc.workMode();
        pillWork.setText(work ? "💼 工作中" : "🏠 通用");
        pillWork.setTextColor(work ? 0xFF8AB4F8 : Color.WHITE);
        pillMeet.setVisibility(svc.meetingActive ? View.VISIBLE : View.GONE);
        // 顶栏已经露出来时内容变了（比如「回到会议」后补上）：窗口按新内容重新量宽，不然字会被挤成竖排
        if (pillShown && pill != null && pillWm != null) {
            try { pillWm.updateViewLayout(pill, pillLp); } catch (Exception ignored) { }
        }
        int n = Notifs.unread();
        pillBell.setText(n > 0 ? "🔔 " + n : "🔔");
        int bat = -1;
        try { bat = svc.getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY); }
        catch (Exception ignored) { }
        pillStatus.setText(new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(new java.util.Date())
                + (bat >= 0 ? "   🔋 " + bat + "%" : ""));
        pillAppPkg = svc.topUserAppOnGlasses();
        boolean app = pillAppPkg != null;
        pillApp.setVisibility(app ? View.VISIBLE : View.GONE);
        pillMirror.setVisibility(app ? View.VISIBLE : View.GONE);
        pillClose.setVisibility(app && svc.closablePkg() != null ? View.VISIBLE : View.GONE);
        if (app) pillApp.setText("│  " + svc.appLabel(pillAppPkg));
    }

    private View hint;
    private final Runnable hideHint = this::removeHint;

    /** 在眼镜顶部中间显示一行提示，1.8 秒后消失（无障碍层，键盘上面也看得见） */
    void showHint(String text) {
        removeHint();
        DisplayManager dm = svc.getSystemService(DisplayManager.class);
        Display d = dm.getDisplay(displayId);
        if (d == null) return;
        try {
            Context wc = svc.createDisplayContext(d);
            android.widget.TextView tv = new android.widget.TextView(wc);
            tv.setText(text);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(18);
            int pad = Math.round(14 * wc.getResources().getDisplayMetrics().density);
            tv.setPadding(pad, pad / 2, pad, pad / 2);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xCC202630);
            bg.setCornerRadius(pad);
            tv.setBackground(bg);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-2, -2,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = Math.round(70 * wc.getResources().getDisplayMetrics().density);
            wc.getSystemService(WindowManager.class).addView(tv, lp);
            hint = tv;
            h.postDelayed(hideHint, 1800);
        } catch (Exception e) {
            Log.w(TAG, "hint failed " + e);
        }
    }

    private void removeHint() {
        h.removeCallbacks(hideHint);
        if (hint != null) {
            try { ((WindowManager) hint.getContext().getSystemService(Context.WINDOW_SERVICE)).removeView(hint); } catch (Exception ignored) { }
            hint = null;
        }
    }

    // ---------------- 眼镜上的光标 ----------------

    private static final class PointerView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        boolean pressed;

        PointerView(Context c, float s) {
            super(c);
            stroke.setColor(Color.BLACK);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.6f * s);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            path.moveTo(2 * s, 2 * s);
            path.lineTo(2 * s, 22 * s);
            path.lineTo(7.5f * s, 17 * s);
            path.lineTo(11 * s, 25 * s);
            path.lineTo(14.5f * s, 23.5f * s);
            path.lineTo(11 * s, 15.5f * s);
            path.lineTo(18 * s, 15.5f * s);
            path.close();
        }

        @Override protected void onDraw(Canvas c) {
            fill.setColor(pressed ? 0xFFFFC107 : Color.WHITE);   // 按住/拖拽时变黄
            c.drawPath(path, fill);
            c.drawPath(path, stroke);
        }
    }

    private void showPointer(Display d) {
        // 优先放在无障碍层：在输入法（Typeless 键盘）之上，键盘弹出来光标也看得见。
        // AccessibilityService.createDisplayContext 返回的 context 自带无障碍 token。
        if (addPointer(d, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)) return;
        addPointer(d, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
    }

    private boolean addPointer(Display d, int type) {
        try {
            Context wc = svc.createDisplayContext(d);
            if (type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) wc = wc.createWindowContext(type, null);
            pointerWm = wc.getSystemService(WindowManager.class);
            float s = wc.getResources().getDisplayMetrics().density * 1.2f;
            pointer = new PointerView(wc, s);
            int size = Math.round(28 * s);
            pointerLp = new WindowManager.LayoutParams(size, size,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            pointerLp.gravity = Gravity.TOP | Gravity.START;
            pointerLp.setFitInsetsTypes(0);
            pointerLp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            pointerLp.setTitle("GlassDeskPointer");
            placePointer();
            pointerWm.addView(pointer, pointerLp);
            Log.i(TAG, "pointer window type=" + type);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "pointer type " + type + " failed: " + e);
            pointer = null;
            pointerLp = null;
            return false;
        }
    }

    // ---------------- 手机陀螺仪 = 空鼠 ----------------
    //  左右：绕「竖直方向」的角速度（用重力投影，手机竖着拿/平着拿都对）
    //  上下：绕手机自身 X 轴（屏幕左右方向那根轴）的角速度
    //  按下时不冻结光标（我要「真鼠标」手感：按下那一刻光标在哪就按在哪，按着转手机就是拖）

    static final float GYRO_GAIN = 2250f;      // 像素 / 弧度（2026-11-15 我要比 1500 灵敏 1.5 倍）
    // 滤波参数：最低截止 1.2Hz；每 1 rad/s 的速度把截止频率抬高 10Hz；速度估计本身 4Hz 低通
    static final float F_MIN_CUTOFF = 1.2f, F_BETA = 10f, F_SPEED_CUTOFF = 4f;
    static final float TIGHTEN = 0.04f;        // rad/s：比这慢的按比例压小（软死区）
    private float fYaw, fPitch, fSpeed;
    private boolean fInit;
    private long lastPlaceMs;

    // ---------------- 地铁上点得准：按下锁光标 + 回退到按下前 ----------------
    //  车一晃，按着的时候光标跟着动，鼠标键按着就成了「拖」，App 当成滑动、点不中（小输入框、小按钮最明显）；
    //  手指敲手机那一下也会把手机碰歪，光标在按下的瞬间跳一下。所以在陀螺仪模式的点击区：
    //   - 按下时光标退回到 REWIND_MS 之前的位置（敲击前还没被碰歪的地方）再按下；
    //   - 按着期间光标锁住不动，转手机的量先攒着；攒够 DRAG_UNLOCK 像素、而且按了 DRAG_UNLOCK_MS 以上，
    //     才算真想拖，解锁并接着拖（拖拽 / 选字 / 转 3D 视角照样能用）；
    //   - 手指在手机上滑的量没到 TAP_SLOP 也不动光标（手指在玻璃上的微滑）。
    static final long REWIND_MS = 70;
    static final float DRAG_UNLOCK = 48f;           // 眼镜像素
    static final long DRAG_UNLOCK_MS = 220;
    private boolean clickLock;
    private float lockDx, lockDy;
    private final float[] histX = new float[48], histY = new float[48];
    private final long[] histT = new long[48];
    private int histN;

    private void recordPointer(long now) {
        int i = histN % histX.length;
        histX[i] = px;
        histY[i] = py;
        histT[i] = now;
        histN++;
    }

    /** 光标退回到 ms 毫秒前的位置（找不到那么早的记录就不动） */
    private void rewindPointer(long now, long ms) {
        int n = Math.min(histN, histX.length);
        for (int k = 1; k <= n; k++) {
            int i = (histN - k) % histX.length;
            if (now - histT[i] > 400) break;
            if (now - histT[i] >= ms) {
                if (Math.abs(histX[i] - px) + Math.abs(histY[i] - py) > 0.5f) {
                    px = histX[i];
                    py = histY[i];
                    placePointer();
                }
                return;
            }
        }
    }

    private static float alpha(float cutoffHz, float dt) {
        float tau = (float) (1.0 / (2 * Math.PI * cutoffHz));
        return 1f / (1f + tau / dt);
    }

    boolean gyroOn = true;
    private android.hardware.SensorManager sm;
    private final float[] grav = {0, 9.8f, 0};
    private long lastGyroNs, lastLagLog;
    private final android.hardware.SensorEventListener gyro = new android.hardware.SensorEventListener() {
        @Override public void onSensorChanged(android.hardware.SensorEvent ev) {
            onSensor(ev.sensor.getType(), ev.timestamp, ev.values[0], ev.values[1], ev.values[2], false);
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) { }
    };

    /**
     * 小服务（shell 身份）转发来的陀螺仪/重力。ColorOS 每次切到 GlassDesk 自己的界面（回眼镜桌面、开眼镜窗口）
     * 都会掐掉本 App 的传感器约 6 秒，shell 那份不受影响。两路是同一个传感器、同样的时间戳，
     * 谁先到用谁（onSensor 里时间戳不比上一个新的直接丢掉），平时就是两路互为备份。
     */
    private final android.os.Binder sensorSink = new android.os.Binder() {
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) {
            if (code != ShellServer.SENSOR_EVENT) return false;
            if (android.os.Binder.getCallingUid() != android.os.Process.SHELL_UID) return false;
            int type = data.readInt();
            long ts = data.readLong();
            float x = data.readFloat(), y = data.readFloat(), z = data.readFloat();
            h.post(() -> onSensor(type, ts, x, y, z, true));
            return true;
        }
    };
    private boolean relayOn;

    /** 调试：两路各用上了多少个陀螺仪事件（GYROSTAT 广播打出来并清零） */
    private int usedLocal, usedRemote;

    String gyroStats() {
        String r = "陀螺仪事件 本机 " + usedLocal + " / 小服务 " + usedRemote + " 转发" + (relayOn ? "开" : "关");
        usedLocal = usedRemote = 0;
        return r;
    }

    private void onSensor(int type, long ts, float x0, float y0, float z0, boolean remote) {
        {
            if (type == android.hardware.Sensor.TYPE_GRAVITY) {
                grav[0] = x0; grav[1] = y0; grav[2] = z0;
                return;
            }
            if (type != android.hardware.Sensor.TYPE_GYROSCOPE) return;
            if (ts <= lastGyroNs) return;                // 另一路已经送过这一个（或更新的）了
            if (remote) usedRemote++; else usedLocal++;
            long last = lastGyroNs;
            lastGyroNs = ts;
            lastGyroAt = SystemClock.uptimeMillis();
            long lagMs = (SystemClock.elapsedRealtimeNanos() - ts) / 1_000_000;
            if (lagMs > 80 && SystemClock.uptimeMillis() - lastLagLog > 500) {
                lastLagLog = SystemClock.uptimeMillis();
                Log.w(TAG, "gyro lag " + lagMs + "ms（主线程被占着）");
            }
            if (last == 0 || !gyroOn) return;
            float dt = (ts - last) / 1e9f;
            if (dt <= 0 || dt > 0.1f) return;
            if (maxFingers >= 2) return;                    // 多指手势时不动光标
            float gn = (float) Math.sqrt(grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2]);
            if (gn < 1) return;
            float wx = x0, wy = y0, wz = z0;
            float yaw = (wx * grav[0] + wy * grav[1] + wz * grav[2]) / gn;   // 绕竖直轴
            float pitch = wx;                                                // 绕手机 X 轴
            // 按速度自适应的低通（1€ 滤波的思路）：慢 → 截止频率低、平滑强（手抖、车晃 5~12Hz 被滤掉）；
            // 快 → 截止频率高、几乎不滞后。速度本身也先轻滤一下，防止一个尖峰把截止频率拉高。
            float raw = (float) Math.hypot(yaw, pitch);
            if (!fInit) { fYaw = yaw; fPitch = pitch; fSpeed = raw; fInit = true; }
            fSpeed += alpha(F_SPEED_CUTOFF, dt) * (raw - fSpeed);
            float al = alpha(F_MIN_CUTOFF + F_BETA * fSpeed, dt);
            fYaw += al * (yaw - fYaw);
            fPitch += al * (pitch - fPitch);
            // 极慢的那点（手的微颤、陀螺仪零漂）按比例压小，不硬切：慢慢挪也挪得动
            float sp = (float) Math.hypot(fYaw, fPitch);
            float k = sp < TIGHTEN ? sp / TIGHTEN : 1f;
            float nx = clamp(px - fYaw * k * dt * GYRO_GAIN, 0, screenW - 1);
            float ny = clamp(py - fPitch * k * dt * GYRO_GAIN, 0, screenH - 1);
            if (Math.abs(nx - px) < 0.01f && Math.abs(ny - py) < 0.01f) return;
            long now = SystemClock.uptimeMillis();
            if (clickLock) {
                lockDx += nx - px;
                lockDy += ny - py;
                if (Math.hypot(lockDx, lockDy) < DRAG_UNLOCK || now - btnDownAt < DRAG_UNLOCK_MS) return;
                clickLock = false;                            // 真在转手机：解锁，从锁住的地方接着拖
                nx = clamp(px + lockDx, 0, screenW - 1);
                ny = clamp(py + lockDy, 0, screenH - 1);
                Log.i(TAG, "click lock → drag");
            }
            px = nx;
            py = ny;
            if (!btnDown) recordPointer(now);
            if (now - lastPlaceMs < 7) return;               // 200Hz 的传感器，画光标 ~140Hz 就够
            lastPlaceMs = now;
            placePointer();
            if (holding && !scrolling) { hx = px; hy = py; pumpHold(); }
        }
    }

    /**
     * 陀螺仪断流：ColorOS 在 GlassDesk 自己的界面切到最前面（回眼镜桌面、开眼镜窗口）时，按 uid 掐掉传感器约 6 秒
     * （SensorServiceExtImpl.setSensorInterceptStats；重新注册、降采样率、moveTaskToFront 都绕不过去，2026-11-16 试过）。
     * 绕法：shell 小服务也读一份转发过来（见 sensorSink）。
     */
    private long lastGyroAt;
    private final Runnable gyroWatch = new Runnable() {
        @Override public void run() {
            // 小服务在跑就让它也转发一份陀螺仪（小服务重启过要重新开）
            boolean alive = Server.alive();
            if (!alive) relayOn = false;
            if (alive && relayOn && !gyroOn) {             // 切到触控板模式：不用陀螺仪了，转发也停
                relayOn = false;
                new Thread(() -> Server.sensors(null, 0), "glassdesk-relay").start();
            }
            if (alive && !relayOn && gyroOn) {
                relayOn = true;
                new Thread(() -> {
                    boolean ok = Server.sensors(sensorSink, gyroUs);
                    Log.i(TAG, "shell 转发陀螺仪 " + (ok ? "开了" : "没开成"));
                    if (!ok) h.post(() -> relayOn = false);
                }, "glassdesk-relay").start();
            }
            h.postDelayed(this, 1000);
        }
    };

    private final int gyroUs = 5000;

    private void startGyro() {
        sm = svc.getSystemService(android.hardware.SensorManager.class);
        if (sm == null) return;
        h.removeCallbacks(gyroWatch);
        h.postDelayed(gyroWatch, 1000);
        android.hardware.Sensor g = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
        android.hardware.Sensor gr = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY);
        if (g != null) sm.registerListener(gyro, g, 5000, h);        // 200Hz：滤波和光标都更顺（不需要高采样率权限）
        if (gr != null) sm.registerListener(gyro, gr, android.hardware.SensorManager.SENSOR_DELAY_UI, h);
        Log.i(TAG, "gyro " + (g != null) + " gravity " + (gr != null));
    }

    // ---------------- Typeless 语音键 ----------------

    /** 双指按住：点眼镜上输入法的大麦克风键（开始/结束说话），不用瞄准 */
    private void pressVoiceKey() {
        android.util.SparseArray<java.util.List<android.view.accessibility.AccessibilityWindowInfo>> all =
                svc.getWindowsOnAllDisplays();
        java.util.List<android.view.accessibility.AccessibilityWindowInfo> wins = all.get(displayId);
        if (wins == null) return;
        for (android.view.accessibility.AccessibilityWindowInfo w : wins) {
            if (w.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            android.graphics.Rect r = new android.graphics.Rect();
            w.getBoundsInScreen(r);
            // Typeless 的麦克风是键盘正中偏下的大圆键（实测键盘 [0,681][1920,1080]、麦克风在 y≈870）
            float x = r.centerX(), y = r.top + r.height() * 0.47f;
            haptic(HapticFeedbackConstants.LONG_PRESS);
            dispatchStroke(x, y, x, y, 40);
            Log.i(TAG, "voice key at " + Math.round(x) + "," + Math.round(y));
            return;
        }
        Log.i(TAG, "voice key: no keyboard on glasses");
    }

    private Dock dock;

    private void placePointer() {
        if (pointerLp == null) return;
        pointerLp.x = Math.round(px);
        pointerLp.y = Math.round(py);
        if (pointer != null && pointer.isAttachedToWindow()) pointerWm.updateViewLayout(pointer, pointerLp);
        if (dock != null && recents == null) dock.onPointer(px, py);
        if (recents == null) pillOnPointer(py);
        hover();
    }

    // ---------------- 真鼠标（shell 小服务在跑时） ----------------
    //  光标移动 = 鼠标悬停（网页的悬停菜单、提示、链接高亮都有了）；双指滑 = 鼠标滚轮（上下左右，松手带惯性）。
    //  点击、按住拖拽还是原来的手势注入，手感不变。小服务不在时全部退回手势注入。

    private long lastHover;
    private float wheelUnit = 64f;
    private float wheelVx, wheelVy;
    private long lastWheelAt;
    private boolean wheeling;

    private boolean mouse() { return Server.alive(); }

    private void hover() {
        if (!mouse()) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastHover < 12) return;
        if (btnDown) {                                   // 左键按着：光标移动 = 拖
            lastHover = now;
            Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_MOVE, px, py, MotionEvent.BUTTON_PRIMARY, 0, 0, btnDownAt);
            return;
        }
        if (holding || maxFingers >= 2) return;
        lastHover = now;
        Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_HOVER_MOVE, px, py, 0, 0, 0, 0);
    }

    // ---------------- 真鼠标左键 ----------------
    //  手指按下 = 鼠标键按下（DOWN + BUTTON_PRESS），手指一直按着 = 键一直按着，光标走 = 拖，松手 = 抬起。
    //  App 自己按「按下多久」区分点击/长按，和接了一只真鼠标一样。

    private boolean btnDown;
    private long btnDownAt;

    private void pressLeft() {
        if (mouse()) {
            btnDown = true;
            btnDownAt = SystemClock.uptimeMillis();
            setPressedLook(true);
            Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_DOWN, px, py, MotionEvent.BUTTON_PRIMARY, 0, 0, btnDownAt);
            Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_BUTTON_PRESS, px, py, MotionEvent.BUTTON_PRIMARY, 0, 0, btnDownAt);
        } else if (!gestureInFlight) {
            startInjected(px, py, false);                // 没有小服务：注入的手指也是立刻按下
        }
    }

    /** cancel = 第二根手指落下，这一下作废（不能变成一次点击） */
    private void releaseLeft(boolean cancel, long heldMs, boolean moved) {
        if (btnDown) {
            long t = btnDownAt;
            btnDown = false;
            if (cancel) {
                Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_CANCEL, px, py, 0, 0, 0, t);
            } else {
                Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_BUTTON_RELEASE, px, py, 0, 0, 0, t);
                Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_UP, px, py, 0, 0, 0, t);
                // 一次干脆的点击：要是点在输入框边上差一点（没点中），GlassService 会帮忙补点进去
                if (!moved && heldMs < 600 && !assisting) svc.assistEditClick(Math.round(px), Math.round(py));
            }
            setPressedLook(false);
            lastHover = 0;
            hover();
        } else if (holding) {
            // 手势注入的退路：快速松手是点击，不要被凑成长按
            if (heldMs < HOLD_MS || moved) dragMoved = true;
            endHold();
        }
    }

    /** 双指位移 → 滚轮。和触屏一样「内容跟着手指走」 */
    private void wheel(float dx, float dy) {
        long now = SystemClock.uptimeMillis();
        long dt = Math.max(1, now - lastWheelAt);
        lastWheelAt = now;
        float vx = dx / dt, vy = dy / dt;
        wheelVx = wheelVx * 0.6f + vx * 0.4f;
        wheelVy = wheelVy * 0.6f + vy * 0.4f;
        sendWheel(dx, dy);
    }

    private void sendWheel(float dx, float dy) {
        float vs = dy * SCROLL_GAIN / wheelUnit, hs = -dx * SCROLL_GAIN / wheelUnit;
        if (Math.abs(vs) < 0.01f && Math.abs(hs) < 0.01f) return;
        Server.inject(displayId, ShellServer.KIND_MOUSE, MotionEvent.ACTION_SCROLL, px, py, 0, vs, hs, 0);
    }

    private final Runnable inertia = new Runnable() {
        @Override public void run() {
            wheelVx *= 0.93f;
            wheelVy *= 0.93f;
            if (Math.abs(wheelVx) < 0.04f && Math.abs(wheelVy) < 0.04f) { wheeling = false; return; }
            sendWheel(wheelVx * 16, wheelVy * 16);
            h.postDelayed(this, 16);
        }
    };

    private void stopInertia() {
        h.removeCallbacks(inertia);
        wheeling = false;
    }

    /** 新的无障碍层（多任务、任务栏）盖上来之后，把光标窗口重新挂一次，保持在最上面 */
    void raisePointer() {
        if (pointer != null && pointerWm != null) {
            try { pointerWm.removeView(pointer); pointerWm.addView(pointer, pointerLp); } catch (Exception ignored) { }
        }
    }

    private void setPressedLook(boolean on) {
        if (pointer instanceof PointerView) {
            ((PointerView) pointer).pressed = on;
            pointer.invalidate();
        }
    }

    /** 调试：不碰屏幕，纯注入一次「按住 1s → 向右拖 300px → 松开」，区分是续接写法的问题还是真实触摸打断 */
    void debugDrag(boolean singleStroke) {
        if (singleStroke) {
            Path p = new Path();
            p.moveTo(px, py);
            p.lineTo(px + 1, py);
            p.lineTo(px + 300, py);
            send(new GestureDescription.Builder().setDisplayId(displayId)
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 1600)).build());
            Log.i(TAG, "debug single-stroke drag 1600ms");
            return;
        }
        maxFingers = 1; totalMove = 0;
        onHold();
        final float x0 = px;
        for (int i = 1; i <= 20; i++) {
            final int k = i;
            h.postDelayed(() -> { px = x0 + k * 15; hx = px; placePointer(); pumpHold(); }, 1000 + i * 30);
        }
        h.postDelayed(() -> { maxFingers = 0; endHold(); }, 1900);
    }

    /** 调试：光标挪到某处，按和手指轻点完全一样的路径点一下（悬停 → 按下 → holdMs 后松开） */
    void debugClick(float x, float y, long holdMs) {
        moveTo(x, y);
        lastHover = 0;
        hover();
        h.postDelayed(() -> {
            pressLeft();
            h.postDelayed(() -> releaseLeft(false, holdMs, false), holdMs);
        }, 60);
    }

    private boolean assisting;

    /** GlassService 补的那一下点击：光标吸到输入框里再点一次（手指还按着、正在拖的时候不补） */
    void assistClick(float x, float y) {
        if (btnDown || !mouse()) return;
        assisting = true;
        moveTo(x, y);
        lastHover = 0;
        hover();
        h.postDelayed(() -> {
            if (btnDown) { assisting = false; return; }
            pressLeft();
            h.postDelayed(() -> { releaseLeft(false, 60, false); assisting = false; }, 60);
        }, 40);
    }

    /** 调试：直接把光标放到某处 */
    void moveTo(float x, float y) {
        px = clamp(x, 0, screenW - 1);
        py = clamp(y, 0, screenH - 1);
        placePointer();
    }

    void destroy() {
        if (btnDown) releaseLeft(true, 0, true);         // 别把眼镜上的鼠标键留在按下状态
        if (zoneView != null && zoneView.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) zoneView.getParent()).removeView(zoneView);
        }
        zoneView = null;
        if (dock != null) { dock.destroy(); dock = null; }
        hideRecents();
        removeHint();
        if (pill != null && pillWm != null) {
            try { pillWm.removeView(pill); } catch (Exception ignored) { }
            pill = null;
        }
        if (sm != null) sm.unregisterListener(gyro);
        if (relayOn) { relayOn = false; new Thread(() -> Server.sensors(null, 0), "glassdesk-relay").start(); }
        h.removeCallbacksAndMessages(null);
        if (pointer != null && pointerWm != null) {
            try { pointerWm.removeView(pointer); } catch (Exception ignored) { }
        }
        pointer = null;
    }

    // ---------------- 手机屏手势 ----------------

    void attachHaptics(View v) {
        hapticView = v;
        if (v instanceof android.view.ViewGroup) {
            zoneView = new ZoneView(v.getContext());
            ((android.view.ViewGroup) v).addView(zoneView, 0, new android.view.ViewGroup.LayoutParams(-1, -1));
        }
    }

    private void haptic(int kind) {
        if (hapticView != null) hapticView.performHapticFeedback(kind, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
    }

    private static float cx(MotionEvent e) {
        float s = 0;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getX(i);
        return s / e.getPointerCount();
    }

    private static float cy(MotionEvent e) {
        float s = 0;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getY(i);
        return s / e.getPointerCount();
    }

    private static float dist(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0;
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    // ---------------- 分区（陀螺仪模式，照手机的习惯） ----------------
    //  中间一整块 = 点（真鼠标左键）；左右边缘往里滑 = 返回；双指滑 = 滚轮（交给原来的多指手势）。
    //  上方不好够，放不常用的「桌面 | 多任务」；最下面拇指往下一勾就是复位。

    static final float Z_TOP = 0.20f, Z_BOTTOM = 0.86f, Z_EDGE = 0.07f;
    static final int Z_NONE = 0, Z_CLICK = 1, Z_EDGE_L = 2, Z_EDGE_R = 3, Z_RECENTER = 4, Z_HOME = 5, Z_RECENTS = 6;
    static final float EDGE_BACK_DX = 0.14f;     // 从边缘往里滑过屏宽的 14% 就算返回（松手生效，像手机）
    private int zone;
    private boolean edgeArmed;
    private ZoneView zoneView;

    private boolean zoneMode() { return gyroOn && hapticView != null && hapticView.getWidth() > 0; }

    private int zoneAt(float x, float y) {
        int w = hapticView.getWidth(), hh = hapticView.getHeight();
        if (y < hh * Z_TOP) return x < w / 2f ? Z_HOME : Z_RECENTS;
        if (y >= hh * Z_BOTTOM) return Z_RECENTER;
        if (x < w * Z_EDGE) return Z_EDGE_L;
        if (x > w * (1 - Z_EDGE)) return Z_EDGE_R;
        return Z_CLICK;
    }

    /** 处理了返回 true；返回 false 交给原来的触控板手势（多指） */
    private boolean onZoneTouch(MotionEvent e) {
        int a = e.getActionMasked();
        long now = SystemClock.uptimeMillis();
        if (a == MotionEvent.ACTION_DOWN) {
            stopInertia();
            zone = zoneAt(e.getX(), e.getY());
            // 多指手势要用的状态也在这里备好（第二根手指落下时交给原来的逻辑）
            maxFingers = 1;
            downTime = now;
            lastX = lastCx = e.getX();
            lastY = lastCy = e.getY();
            totalMove = 0;
            threeHoldFired = false;
            twoHoldFired = false;
            scrollAccum = 0;
            twoMode = TWO_UNDECIDED;
            edge = EDGE_NONE;
            edgeX0 = e.getX();
            edgeY0 = e.getY();
            flickCandidate = false;
            edgeArmed = false;
            if (zoneView != null) zoneView.press(zone);
            switch (zone) {
                case Z_CLICK:
                    haptic(HapticFeedbackConstants.VIRTUAL_KEY);
                    rewindPointer(now, REWIND_MS);
                    clickLock = true;
                    lockDx = lockDy = 0;
                    pressLeft();
                    break;
                case Z_RECENTER:
                    haptic(HapticFeedbackConstants.LONG_PRESS);
                    recenter();
                    break;
                default:
                    break;
            }
            return true;
        }
        if (zone == Z_NONE) return false;
        if (a == MotionEvent.ACTION_POINTER_DOWN) {
            // 第二根手指：这一下的分区动作作废，按多指手势处理（双指滑 = 滚轮，双指点 = 返回，捏合 = 缩放）
            clickLock = false;
            if (zone == Z_CLICK) releaseLeft(true, now - downTime, true);
            zone = Z_NONE;
            if (zoneView != null) zoneView.press(Z_NONE);
            return false;
        }
        if (a == MotionEvent.ACTION_MOVE) {
            float dx = e.getX() - lastX, dy = e.getY() - lastY;
            lastX = e.getX();
            lastY = e.getY();
            totalMove += Math.abs(dx) + Math.abs(dy);
            if (zone == Z_CLICK) {
                // 按着再滑手指 = 用手指拖（比转手机细），和按着转手机是一回事；手指的微滑（没过 TAP_SLOP）不算
                if (clickLock && totalMove < TAP_SLOP) return true;
                if (clickLock) {
                    clickLock = false;
                    px = clamp(px + lockDx, 0, screenW - 1);
                    py = clamp(py + lockDy, 0, screenH - 1);
                }
                px = clamp(px + dx * DRAG_GAIN, 0, screenW - 1);
                py = clamp(py + dy * DRAG_GAIN, 0, screenH - 1);
                placePointer();
                if (holding && !scrolling) { hx = px; hy = py; pumpHold(); }
            } else if (zone == Z_EDGE_L || zone == Z_EDGE_R) {
                float in = zone == Z_EDGE_L ? e.getX() - edgeX0 : edgeX0 - e.getX();
                boolean armed = in > hapticView.getWidth() * EDGE_BACK_DX;
                if (armed && !edgeArmed) haptic(HapticFeedbackConstants.CLOCK_TICK);   // 到位震一下，松手就返回
                edgeArmed = armed;
            }
            return true;
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            long dt = now - downTime;
            boolean tap = a == MotionEvent.ACTION_UP && totalMove < TAP_SLOP * 2 && dt < 600;
            switch (zone) {
                case Z_CLICK:
                    boolean wasLocked = clickLock;
                    clickLock = false;
                    releaseLeft(a == MotionEvent.ACTION_CANCEL, dt, !wasLocked);
                    if (wasLocked && (lockDx != 0 || lockDy != 0)) {
                        // 按着时攒下的晃动不追加给光标：点完光标留在点的地方，不会「啪」地跳走
                        lockDx = lockDy = 0;
                    }
                    break;
                case Z_EDGE_L:
                case Z_EDGE_R:
                    if (edgeArmed && a == MotionEvent.ACTION_UP) { haptic(HapticFeedbackConstants.KEYBOARD_TAP); back(); }
                    else if (tap) { pressLeft(); releaseLeft(false, 0, false); }      // 边上轻点一下也算点
                    break;
                case Z_HOME:
                    if (tap) { haptic(HapticFeedbackConstants.KEYBOARD_TAP); hideRecents(); goGlassesHome(); }
                    break;
                case Z_RECENTS:
                    if (tap) { haptic(HapticFeedbackConstants.KEYBOARD_TAP); if (recentsShown()) hideRecents(); else showRecents(); }
                    break;
                default:
                    break;
            }
            Log.i(TAG, "zone " + zone + " up tap=" + tap + " dt=" + dt + " ptr=" + Math.round(px) + "," + Math.round(py));
            zone = Z_NONE;
            maxFingers = 0;
            if (zoneView != null) zoneView.press(Z_NONE);
            return true;
        }
        return true;
    }

    /** 右键 = 返回：发给眼镜那块屏（小服务在时按返回键，不在时无障碍返回） */
    void back() {
        if (recentsShown()) { hideRecents(); return; }
        // 眼镜窗口（飞书、微信）在最前面：返回发给窗口里的 App，退到底就关窗口回眼镜桌面
        AppWindowActivity w = AppWindowActivity.instance;
        if (w != null && w.onTop && w.displayId() >= 0) { w.sendBack(); return; }
        if (!(mouse() && Server.key(displayId, android.view.KeyEvent.KEYCODE_BACK))) {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        }
    }

    /** 复位：光标回眼镜正中，此刻手机指的方向就算正前方（陀螺仪是相对的，回中就是复位） */
    void recenter() {
        px = screenW / 2f;
        py = screenH / 2f;
        histN = 0;                                      // 复位前的位置作废，紧接着点也不会被「回退」到复位前
        placePointer();
        showHint("已复位");
        Log.i(TAG, "recenter");
    }

    /** 手机屏上把分区画出来（亮度最低也能看个轮廓），按下的那块亮一点 */
    private final class ZoneView extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF r = new android.graphics.RectF();
        private int pressed = Z_NONE;

        ZoneView(Context c) {
            super(c);
            float d = c.getResources().getDisplayMetrics().density;
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(1.5f * d);
            line.setColor(0xFF4A4A4A);
            fill.setColor(0xFF262626);
            text.setColor(0xFF6A6A6A);
            text.setTextSize(18 * d);
            text.setTextAlign(Paint.Align.CENTER);
        }

        void press(int z) {
            if (pressed != z) { pressed = z; invalidate(); }
        }

        @Override protected void onDraw(Canvas c) {
            if (!gyroOn) return;
            float w = getWidth(), hh = getHeight(), g = 10 * getResources().getDisplayMetrics().density;
            float top = hh * Z_TOP, bot = hh * Z_BOTTOM, xl = w * Z_EDGE, xr = w * (1 - Z_EDGE);
            cell(c, Z_HOME, g, g, w / 2 - g / 2, top - g / 2, "桌面");
            cell(c, Z_RECENTS, w / 2 + g / 2, g, w - g, top - g / 2, "多任务");
            cell(c, Z_CLICK, xl, top + g / 2, xr, bot - g / 2, "点击 · 双指滑滚动");
            // 左右边缘：只画一道竖线提示「从这里往里滑 = 返回」
            float m = (top + bot) / 2, half = (bot - top) * 0.18f;
            line.setColor(pressed == Z_EDGE_L ? 0xFF8A8A8A : 0xFF4A4A4A);
            c.drawLine(xl / 2, m - half, xl / 2, m + half, line);
            line.setColor(pressed == Z_EDGE_R ? 0xFF8A8A8A : 0xFF4A4A4A);
            c.drawLine((xr + w) / 2, m - half, (xr + w) / 2, m + half, line);
            line.setColor(0xFF4A4A4A);
            cell(c, Z_RECENTER, g, bot + g / 2, w - g, hh - g, "复位");
        }

        private void cell(Canvas c, int z, float l, float t, float rr, float b, String label) {
            r.set(l, t, rr, b);
            float rad = 18 * getResources().getDisplayMetrics().density;
            if (pressed == z) c.drawRoundRect(r, rad, rad, fill);
            c.drawRoundRect(r, rad, rad, line);
            c.drawText(label, r.centerX(), r.centerY() + text.getTextSize() / 3, text);
        }
    }

    boolean onTouch(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN ? zoneMode() && onZoneTouch(e) : zone != Z_NONE && onZoneTouch(e)) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                stopInertia();
                maxFingers = 1;
                downTime = SystemClock.uptimeMillis();
                lastX = e.getX();
                lastY = e.getY();
                edge = edgeAt(lastX, lastY);
                edgeX0 = lastX;
                edgeY0 = lastY;
                flickCandidate = edge == EDGE_NONE && hapticView != null && lastY > hapticView.getHeight() * FLICK_ZONE;
                flickPx = px;
                flickPy = py;
                lastCx = lastX;
                lastCy = lastY;
                totalMove = 0;
                threeHoldFired = false;
                twoHoldFired = false;
                scrollAccum = 0;
                twoMode = TWO_UNDECIDED;
                if (edge == EDGE_NONE) h.postDelayed(holdTimer, HOLD_MS);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                edge = EDGE_NONE;                     // 多指就不是边缘手势了
                flickCandidate = false;
                maxFingers = Math.max(maxFingers, e.getPointerCount());
                h.removeCallbacks(holdTimer);
                if (holding && !scrolling) endHold();   // 拖拽中又放下手指：先松开注入的那根
                lastCx = cx(e);
                lastCy = cy(e);
                if (e.getPointerCount() == 2) {
                    twoStartDist = lastDist = pinchSentDist = dist(e);
                    twoStartCx = lastCx;
                    twoStartCy = lastCy;
                    twoMode = TWO_UNDECIDED;
                }
                if (e.getPointerCount() == 2) h.postDelayed(twoHold, TWO_HOLD_MS);
                if (e.getPointerCount() == 3) { h.removeCallbacks(twoHold); h.postDelayed(threeHold, THREE_HOLD_MS); }
                return true;

            case MotionEvent.ACTION_MOVE: {
                int n = e.getPointerCount();
                if (n == 1 && maxFingers == 1 && edge != EDGE_NONE) {
                    lastX = e.getX();
                    lastY = e.getY();
                    totalMove += 1;
                } else if (n == 1 && maxFingers == 1) {
                    float dx = e.getX() - lastX, dy = e.getY() - lastY;
                    lastX = e.getX();
                    lastY = e.getY();
                    totalMove += Math.abs(dx) + Math.abs(dy);
                    if (!holding && totalMove > TAP_SLOP) h.removeCallbacks(holdTimer);
                    float g;
                    if (holding) {
                        g = DRAG_GAIN;
                        if (totalMove > TAP_SLOP) dragMoved = true;
                    } else {
                        g = GAIN + ACCEL * (float) Math.hypot(dx, dy);
                    }
                    px = clamp(px + dx * g, 0, screenW - 1);
                    py = clamp(py + dy * g, 0, screenH - 1);
                    placePointer();
                    if (holding && !scrolling) { hx = px; hy = py; pumpHold(); }
                } else if (n == 2) {
                    float c1 = cx(e), c2 = cy(e), d = dist(e);
                    float dy = c2 - lastCy, dxc = c1 - lastCx;
                    totalMove += Math.abs(c1 - lastCx) + Math.abs(dy) + Math.abs(d - lastDist);
                    lastCx = c1;
                    lastCy = c2;
                    lastDist = d;
                    if (twoMode == TWO_UNDECIDED) {
                        float dDist = Math.abs(d - twoStartDist);
                        float dCen = (float) Math.hypot(c1 - twoStartCx, c2 - twoStartCy);
                        if (dDist > 45 && dDist > dCen) twoMode = TWO_PINCH;
                        else if (dCen > 35) twoMode = TWO_SCROLL;
                    }
                    if (twoMode != TWO_UNDECIDED) h.removeCallbacks(twoHold);
                    if (twoMode == TWO_SCROLL && (wheeling || (!holding && mouse()))) {
                        if (!wheeling) { wheeling = true; wheelVx = wheelVy = 0; lastWheelAt = SystemClock.uptimeMillis(); }
                        wheel(dxc, dy);
                    } else if (twoMode == TWO_SCROLL) {
                        // 跟手滚动：在光标处按下一根注入手指，跟着双指的位移连续拖（像直接在触屏上划）
                        if (!holding && !gestureInFlight) startInjected(px, clamp(py, 12, screenH - 12), true);
                        if (holding && scrolling) {
                            hy = clamp(hy + dy * SCROLL_GAIN, 6, screenH - 6);
                            pumpHold();
                        }
                    } else if (twoMode == TWO_PINCH) {
                        flushPinch(false);
                    }
                } else if (n >= 3) {
                    float c1 = cx(e), c2 = cy(e);
                    totalMove += Math.abs(c1 - lastCx) + Math.abs(c2 - lastCy);
                    lastCx = c1;
                    lastCy = c2;
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP:
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                h.removeCallbacks(holdTimer);
                h.removeCallbacks(threeHold);
                h.removeCallbacks(twoHold);
                long dt = SystemClock.uptimeMillis() - downTime;
                boolean tap = e.getActionMasked() == MotionEvent.ACTION_UP && dt < TAP_MAX_MS + 120 * (maxFingers - 1)
                        && totalMove < TAP_SLOP * maxFingers;
                if (maxFingers == 1 && !holding && finishFlick(e.getX(), e.getY(), dt)) {
                    // 上划看后台已处理
                } else if (maxFingers == 1 && !holding && finishEdge(e.getX(), e.getY())) {
                    // 边缘手势已处理
                } else if (holding) {
                    endHold();
                } else if (maxFingers == 1 && tap) {
                    haptic(HapticFeedbackConstants.KEYBOARD_TAP);
                    dispatchStroke(px, py, px, py, 40);
                } else if (maxFingers == 2) {
                    if (twoHoldFired) {
                        // 已经按过语音键
                    } else if (tap) {
                        haptic(HapticFeedbackConstants.KEYBOARD_TAP);
                        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    } else if (twoMode == TWO_SCROLL && wheeling) {
                        h.post(inertia);                     // 松手后按最后的速度再滑一会儿
                    } else if (twoMode == TWO_SCROLL) {
                        endHold();
                    } else if (twoMode == TWO_PINCH) {
                        flushPinch(true);
                    }
                } else if (maxFingers == 4 && tap) {
                    haptic(HapticFeedbackConstants.LONG_PRESS);
                    setGyro(!gyroOn);
                } else if (maxFingers == 3 && tap && !threeHoldFired) {
                    haptic(HapticFeedbackConstants.KEYBOARD_TAP);
                    goGlassesHome();
                }
                Log.i(TAG, "up fingers=" + maxFingers + " tap=" + tap + " two=" + twoMode
                        + " ptr=" + Math.round(px) + "," + Math.round(py));
                maxFingers = 0;
                return true;
            }
        }
        return true;
    }

    private void onThreeHold() {
        if (maxFingers == 3 && totalMove < TAP_SLOP * 3) {
            threeHoldFired = true;
            haptic(HapticFeedbackConstants.LONG_PRESS);
            svc.setBlackoutByUser(false);
        }
    }

    // ---------------- 按住 / 拖拽 ----------------

    private void onHold() {
        if (maxFingers != 1 || totalMove >= TAP_SLOP || gestureInFlight) return;
        haptic(HapticFeedbackConstants.LONG_PRESS);
        startInjected(px, py, false);
    }

    /** 在 (x,y) 按下一根注入的手指并保持，之后 pumpHold 让它跟着 hx/hy 走 */
    private void startInjected(float x, float y, boolean forScroll) {
        if (holding) return;
        holding = true;
        holdEnding = false;
        scrolling = forScroll;
        dragMoved = forScroll;           // 滚动松手不需要凑长按时长
        holdStart = SystemClock.uptimeMillis();
        hx = x;
        hy = y;
        if (!forScroll) setPressedLook(true);
        // 第一段也不能是零长度：系统按「上一段的终点」去对续接的起点，零长度笔画没有可对的终点
        Path p = new Path();
        float x0 = Math.round(hx), y0 = Math.round(hy);
        p.moveTo(x0, y0);
        p.lineTo(x0 + 1, y0);
        holdStroke = new GestureDescription.StrokeDescription(p, 0, 40, true);
        sentX = x0 + 1;
        sentY = y0;
        jitter = 1f;
        segs = 0;
        Log.i(TAG, "hold start at " + Math.round(px) + "," + Math.round(py));
        sendHold(holdStroke);
    }

    private int segs;

    private void endHold() {
        if (!holding) return;
        holdEnding = true;
        pumpHold();
    }

    /** 把注入的手指挪到当前光标处；停着不动时每 80ms 续一段，防止注入的按住被系统当成结束 */
    private void pumpHold() {
        h.removeCallbacks(holdKeepAlive);
        if (!holding || holdInFlight || holdStroke == null) return;
        Path p = new Path();
        p.moveTo(sentX, sentY);
        boolean moved = Math.abs(hx - sentX) >= 1 || Math.abs(hy - sentY) >= 1;
        // 续接的轨迹不能是零长度（系统会当成非法续接、取消整个按住）：
        // 手指停着时来回挪 0.5px 保活，肉眼看不出来
        // 全用整数坐标：系统要求续接起点和上一段终点「完全相等」，小数会因浮点误差对不上而取消整个按住
        float tx = moved ? Math.round(hx) : sentX + (jitter = -jitter);
        float ty = moved ? Math.round(hy) : sentY;
        if (tx == sentX && ty == sentY) tx = sentX + (jitter = -jitter);
        p.lineTo(tx, ty);
        long dur = 40;                          // 拖动段和保活段同一时长（混用 24/120ms 时，拖完转保活那一段会被系统取消）
        boolean last = holdEnding;
        if (last && !dragMoved) {
            // 没拖就松手 = 长按：保证总按住时长够 App 认
            long held = SystemClock.uptimeMillis() - holdStart;
            dur = Math.max(dur, LONG_PRESS_MIN_MS - held);
        }
        try {
            holdStroke = holdStroke.continueStroke(p, 0, Math.max(1, dur), !last);
        } catch (Exception ex) {
            Log.w(TAG, "continueStroke failed", ex);
            resetHold();
            return;
        }
        lastSeg = String.format(java.util.Locale.ROOT, "(%.2f,%.2f)->(%.2f,%.2f) %dms cont=%b", sentX, sentY, tx, ty, Math.max(1, dur), !last);
        sentX = tx;
        sentY = ty;
        sendHold(holdStroke);
    }

    private float jitter = 0.5f;
    private String lastSeg = "";

    private void sendHold(GestureDescription.StrokeDescription s) {
        GestureDescription g = new GestureDescription.Builder()
                .setDisplayId(displayId).addStroke(s).build();
        holdInFlight = true;
        final boolean last = !s.willContinue();
        boolean ok = svc.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) {
                holdInFlight = false;
                segs++;
                if (last) { Log.i(TAG, "hold end after " + segs + " segs, " + (SystemClock.uptimeMillis() - holdStart) + "ms"); resetHold(); return; }
                if (holdEnding || Math.abs(hx - sentX) >= 1 || Math.abs(hy - sentY) >= 1) pumpHold();
                else pumpHold();                        // 立刻续一段（保活段本身 120ms）
            }
            @Override public void onCancelled(GestureDescription d) {
                Log.w(TAG, "hold stroke cancelled after " + segs + " segs, " + (SystemClock.uptimeMillis() - holdStart) + "ms, last seg " + lastSeg);
                resetHold();
            }
        }, h);
        if (!ok) { Log.w(TAG, "hold dispatch rejected"); resetHold(); }
    }

    private void resetHold() {
        h.removeCallbacks(holdKeepAlive);
        holding = false;
        holdEnding = false;
        holdInFlight = false;
        holdStroke = null;
        scrolling = false;
        setPressedLook(false);
    }

    // ---------------- 滚动 / 缩放 / 点击 注入 ----------------

    /** 双指滚动：攒够一段位移就注入一次滑动（和手指同向，跟触屏手感一致） */
    private void flushScroll(boolean force) {
        if (gestureInFlight) return;
        if (Math.abs(scrollAccum) < (force ? 8 : 40)) return;
        float d = clamp(scrollAccum, -screenH * 0.45f, screenH * 0.45f);
        scrollAccum -= d;
        float y0 = clamp(py, screenH * 0.1f, screenH * 0.9f);
        float y1 = clamp(y0 + d, 2, screenH - 2);
        dispatchStroke(px, y0, px, y1, 140);
    }

    /** 双指捏合：在光标处注入一次两指捏合，比例跟手机上手指间距的变化一致 */
    private void flushPinch(boolean force) {
        if (gestureInFlight || pinchSentDist <= 0) return;
        float ratio = lastDist / pinchSentDist;
        if (Math.abs(lastDist - pinchSentDist) < (force ? 10 : 30)) return;
        pinchSentDist = lastDist;
        ratio = clamp(ratio, 0.5f, 2.0f);
        float r0 = 160f, r1 = clamp(r0 * ratio, 40f, 420f);
        float cxp = clamp(px, r1 + 4, screenW - r1 - 4);
        float cyp = clamp(py, 40, screenH - 40);
        Path a = new Path(), b = new Path();
        a.moveTo(cxp - r0, cyp);
        a.lineTo(cxp - r1, cyp);
        b.moveTo(cxp + r0, cyp);
        b.lineTo(cxp + r1, cyp);
        GestureDescription g = new GestureDescription.Builder()
                .setDisplayId(displayId)
                .addStroke(new GestureDescription.StrokeDescription(a, 0, 120))
                .addStroke(new GestureDescription.StrokeDescription(b, 0, 120))
                .build();
        send(g);
    }

    private void dispatchStroke(float x0, float y0, float x1, float y1, long durMs) {
        Path p = new Path();
        p.moveTo(x0, y0);
        if (x1 != x0 || y1 != y0) p.lineTo(x1, y1);
        send(new GestureDescription.Builder()
                .setDisplayId(displayId)
                .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(1, durMs)))
                .build());
    }

    private void send(GestureDescription g) {
        gestureInFlight = true;
        boolean ok = svc.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { gestureInFlight = false; }
            @Override public void onCancelled(GestureDescription d) { gestureInFlight = false; }
        }, h);
        if (!ok) {
            gestureInFlight = false;
            Log.w(TAG, "dispatchGesture rejected");
        }
    }

    void goGlassesHome() {
        svc.openLauncherOn(null);
    }

    private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
}
