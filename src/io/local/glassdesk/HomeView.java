package io.local.glassdesk;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 眼镜桌面的主页，照着手机的 ColorOS 桌面摆：每一页、每个格子、文件夹、小组件的位置都和手机一样，
 * 几页并排放（眼镜是横屏，一眼能看三页多），底下是和手机一样的 Dock，右边接着眼镜上最近用过的 App。
 *  - 翻页：触控板双指上下划（往上 = 往后翻），或点两边的 ‹ ›、下面的页码点；
 *  - 文件夹：点开弹出面板（内容是你在手机上打开过它时同步来的）；
 *  - 小组件：画不出来，原位放一张写着名字的卡片，点了打开同名的 App。
 * 布局由 FolderSync 在你回到手机桌面时读来（prefs "home"）。
 */
final class HomeView {
    private static final int TXT = 0xFFF2F4F8, DIM = 0xFFB0B8C6;

    private final LauncherActivity a;
    private final float dp;
    final FrameLayout root;
    private Pager pager;
    private LinearLayout dots;
    private FrameLayout folderLayer;
    private TextView status;
    private int pageStride, pageCount;

    HomeView(LauncherActivity a) {
        this.a = a;
        this.dp = a.getResources().getDisplayMetrics().density;
        root = new FrameLayout(a);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF23324A, 0xFF121822, 0xFF07090D});
        root.setBackground(bg);
    }

    private int dp(float v) { return Math.round(v * dp); }

    boolean folderOpen() { return folderLayer != null; }

    void closeFolder() {
        if (folderLayer != null) { root.removeView(folderLayer); folderLayer = null; }
    }

    /** 时间以外的状态（电量、网络、通知数），30 秒刷一次 */
    void refreshStatus(String text) { if (status != null) status.setText(text); }

    /** 重建主页；翻到的位置保留 */
    void build(JSONObject home, Map<String, List<String>> folders, String statusText, int unread, String cursorMode, boolean work) {
        int keepX = pager == null || work != lastWork ? 0 : pager.getScrollX();
        lastWork = work;
        root.removeAllViews();
        folderLayer = null;
        // 两个模式一眼分得出来：工作模式偏蓝
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, work
                ? new int[]{0xFF14385C, 0xFF0D1C2E, 0xFF060B12}
                : new int[]{0xFF23324A, 0xFF121822, 0xFF07090D}));
        int cols = Math.max(1, home.optInt("cols", 4)), rows = Math.max(1, home.optInt("rows", 6));
        JSONArray pages = home.optJSONArray("pages");
        if (pages == null) pages = new JSONArray();

        android.graphics.Rect win = a.getWindowManager().getCurrentWindowMetrics().getBounds();
        int W = win.width(), H = win.height();
        int topInset = dp(44), topBarH = dp(40), dockH = dp(92), dotsH = dp(20);
        int availH = H - topInset - topBarH - dockH - dotsH - dp(12);
        int cellH = Math.min(dp(140), availH / rows);
        int cellW = Math.min(dp(120), Math.round(cellH * 0.9f));
        int icon = Math.min(dp(60), cellH - dp(46));
        int panelW = cols * cellW, gap = dp(48);
        pageStride = panelW + gap;
        List<String> bench = work ? new ArrayList<>() : a.workbench();
        int extra = bench.isEmpty() ? 0 : 1;               // 最前面多一页「常用工作台」
        if (work) pages = new JSONArray();                 // 工作桌面：不摆手机桌面那几页
        pageCount = pages.length() + extra;

        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, topInset, 0, 0);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // ---- 顶部栏 ----
        LinearLayout top = new LinearLayout(a);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(28), 0, dp(28), 0);
        top.addView(chip("🔔 通知" + (unread > 0 ? " " + unread : ""), () -> a.openCategory(LauncherActivity.NOTIF)));
        top.addView(chip("▦ 全部应用", () -> a.openCategory("全部")));
        top.addView(chip(cursorMode, a::toggleCursorMode));
        top.addView(modeChip(work));
        if (a.meetingActive()) {
            TextView meet = (TextView) chip("📞 回到会议", a::openMeeting);
            GradientDrawable mg = new GradientDrawable();
            mg.setCornerRadius(dp(16));
            mg.setColor(0x6633B36B);
            meet.setBackground(mg);
            top.addView(meet);
        }
        top.addView(new View(a), new LinearLayout.LayoutParams(0, 1, 1));
        android.widget.TextClock clock = new android.widget.TextClock(a);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("HH:mm");
        clock.setTextSize(22);
        clock.setTextColor(TXT);
        top.addView(clock);
        status = new TextView(a);
        status.setText(statusText);
        status.setTextSize(14);
        status.setTextColor(DIM);
        status.setPadding(dp(14), 0, 0, 0);
        top.addView(status);
        col.addView(top, new LinearLayout.LayoutParams(-1, topBarH));

        // ---- 一页页并排 ----
        FrameLayout pagesArea = new FrameLayout(a);
        pager = new Pager(a);
        pager.stride = pageStride;
        pager.setHorizontalScrollBarEnabled(false);
        pager.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout strip = new LinearLayout(a);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setPadding(dp(56), dp(6), dp(56), 0);
        if (extra == 1) strip.addView(benchPanel("常用工作台", bench, folders, cols, rows, cellW, cellH, icon), new LinearLayout.LayoutParams(panelW, rows * cellH));
        for (int p = 0; p < pages.length(); p++) {
            FrameLayout panel = new FrameLayout(a);
            JSONArray items = pages.optJSONArray(p);
            if (items != null) for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                int c = it.optInt("c"), r = it.optInt("r"), w = Math.max(1, it.optInt("w", 1)), h = Math.max(1, it.optInt("h", 1));
                String type = it.optString("t"), name = it.optString("n");
                View v;
                if ("folder".equals(type)) v = folderCell(name, folders.get(name), icon);
                else if ("widget".equals(type)) v = widgetCard(name);
                else v = appCell(name, icon);
                FrameLayout.LayoutParams lp;
                if ("widget".equals(type)) {
                    lp = new FrameLayout.LayoutParams(w * cellW - dp(12), h * cellH - dp(12));
                    lp.leftMargin = c * cellW + dp(6);
                    lp.topMargin = r * cellH + dp(6);
                } else {
                    lp = new FrameLayout.LayoutParams(cellW, cellH);
                    lp.leftMargin = c * cellW;
                    lp.topMargin = r * cellH;
                }
                panel.addView(v, lp);
            }
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(panelW, rows * cellH);
            if (p + extra > 0) plp.leftMargin = gap;
            strip.addView(panel, plp);
        }
        if (work) {
            // 工作桌面：一块居中的面板，工作 App 排满（一行最多 7 个）
            List<String> apps = a.workApps();
            int wc = Math.max(4, Math.min(7, apps.size()));
            int wr = Math.min(rows, 1 + (apps.size() + wc - 1) / wc);
            pagesArea.addView(benchPanel("💼 工作模式", apps, folders, wc, wr, cellW, cellH, icon),
                    new FrameLayout.LayoutParams(wc * cellW, wr * cellH + dp(8), Gravity.CENTER));
            pageCount = 0;
        } else {
            pager.addView(strip);
            pagesArea.addView(pager, new FrameLayout.LayoutParams(-1, -1));
            pagesArea.addView(arrow("‹", -1), new FrameLayout.LayoutParams(dp(44), dp(120), Gravity.START | Gravity.CENTER_VERTICAL));
            pagesArea.addView(arrow("›", 1), new FrameLayout.LayoutParams(dp(44), dp(120), Gravity.END | Gravity.CENTER_VERTICAL));
        }
        col.addView(pagesArea, new LinearLayout.LayoutParams(-1, 0, 1));

        // ---- 页码点 ----
        dots = new LinearLayout(a);
        dots.setGravity(Gravity.CENTER);
        for (int p = 0; p < pageCount; p++) {
            View d = new View(a);
            int page = p;
            d.setOnClickListener(v -> pager.smoothScrollTo(page * pageStride, 0));
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(8), dp(8));
            dl.setMargins(dp(5), 0, dp(5), 0);
            dots.addView(d, dl);
        }
        col.addView(dots, new LinearLayout.LayoutParams(-1, dotsH));
        pager.setOnScrollChangeListener((v, x, y, ox, oy) -> updateDots(W));

        // ---- Dock：手机 Dock + 眼镜上最近用的 + 📱 ----
        LinearLayout dockRow = new LinearLayout(a);
        dockRow.setGravity(Gravity.CENTER);
        LinearLayout dock = new LinearLayout(a);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable db = new GradientDrawable();
        db.setCornerRadius(dp(26));
        db.setColor(0x33FFFFFF);
        db.setStroke(Math.max(1, dp(1)), 0x22FFFFFF);
        dock.setBackground(db);
        List<String> dockNames = new ArrayList<>();
        JSONArray dk = home.optJSONArray("dock");
        if (dk != null) for (int i = 0; i < dk.length(); i++) dockNames.add(dk.optString(i));
        List<LauncherActivity.AppEntry> used = new ArrayList<>();
        for (String n : dockNames) {
            LauncherActivity.AppEntry e = a.findApp(n);
            dock.addView(dockIcon(e, n, dp(52)));
            if (e != null) used.add(e);
        }
        List<LauncherActivity.AppEntry> recent = new ArrayList<>();
        for (LauncherActivity.AppEntry e : a.recentApps()) if (!used.contains(e) && recent.size() < 6) recent.add(e);
        if (!recent.isEmpty()) {
            dock.addView(divider());
            for (LauncherActivity.AppEntry e : recent) dock.addView(dockIcon(e, e.label, dp(52)));
        }
        dock.addView(divider());
        TextView phone = new TextView(a);
        phone.setText("📱");
        phone.setTextSize(26);
        phone.setGravity(Gravity.CENTER);
        phone.setOnClickListener(v -> { GlassService s = GlassService.instance; if (s != null) s.openMirrored(null, null); });
        dock.addView(phone, new LinearLayout.LayoutParams(dp(60), dp(60)));
        dockRow.addView(dock, new LinearLayout.LayoutParams(-2, -2));
        col.addView(dockRow, new LinearLayout.LayoutParams(-1, dockH));

        if (pages.length() == 0 && !work) {
            TextView hint = new TextView(a);
            hint.setText("还没读到手机桌面：在手机上回到桌面停一下，就会照着摆过来");
            hint.setTextColor(DIM);
            hint.setTextSize(18);
            root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        }
        pager.post(() -> { pager.scrollTo(keepX, 0); updateDots(W); });
    }

    private void updateDots(int W) {
        if (dots == null || pager == null || pageStride == 0) return;
        int first = Math.round(pager.getScrollX() / (float) pageStride);
        int visible = Math.max(1, (W - dp(112)) / pageStride);
        for (int i = 0; i < dots.getChildCount(); i++) {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(i >= first && i < first + visible ? 0xFFFFFFFF : 0x55FFFFFF);
            dots.getChildAt(i).setBackground(g);
        }
    }

    private View arrow(String glyph, int dir) {
        TextView t = new TextView(a);
        t.setText(glyph);
        t.setTextSize(40);
        t.setTextColor(0x88FFFFFF);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(v -> pager.smoothScrollBy(dir * pageStride * 2, 0));
        return t;
    }

    private View chip(String text, Runnable r) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(TXT);
        t.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(0x26FFFFFF);
        t.setBackground(g);
        t.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(10);
        t.setLayoutParams(lp);
        return t;
    }

    private View divider() {
        View v = new View(a);
        v.setBackgroundColor(0x33FFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.max(1, dp(1)), dp(40));
        lp.setMargins(dp(10), 0, dp(10), 0);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView cellLabel(String text) {
        TextView tv = new TextView(a);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(TXT);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setShadowLayer(4, 0, 1, 0xAA000000);
        return tv;
    }

    /**
     * 「常用工作台」：GlassDesk 自己加的第一页（手机桌面上没有），放你在眼镜上最常用的几个 App。
     * 和后面照手机摆的页一样大、一样翻；用一块浅色底板和标题区分开。
     */
    private boolean lastWork;

    /** 顶栏的模式开关：显示现在是哪个模式，点一下切到另一个 */
    private View modeChip(boolean work) {
        TextView t = (TextView) chip(work ? "💼 工作模式 · 点这里回通用" : "🏠 通用模式 · 点这里切工作", a::toggleWorkMode);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(work ? 0x664A8BEF : 0x26FFFFFF);
        if (work) g.setStroke(Math.max(1, dp(1)), 0xAA8AB4F8);
        t.setBackground(g);
        return t;
    }

    private View benchPanel(String titleText, List<String> apps, Map<String, List<String>> folders, int cols, int rows, int cellW, int cellH, int icon) {
        FrameLayout panel = new FrameLayout(a);
        int usedRows = 1 + (apps.size() + cols - 1) / cols;
        View card = new View(a);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(26));
        bg.setColor(0x1FFFFFFF);
        bg.setStroke(Math.max(1, dp(1)), 0x1AFFFFFF);
        card.setBackground(bg);
        panel.addView(card, new FrameLayout.LayoutParams(cols * cellW, Math.min(rows, usedRows) * cellH + dp(8)));
        TextView title = new TextView(a);
        title.setText(titleText);
        title.setTextSize(20);
        title.setTextColor(TXT);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(22), 0, 0, 0);
        panel.addView(title, new FrameLayout.LayoutParams(cols * cellW, cellH));
        for (int i = 0; i < apps.size() && 1 + i / cols < rows; i++) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(cellW, cellH);
            lp.leftMargin = (i % cols) * cellW;
            lp.topMargin = (1 + i / cols) * cellH;
            String it = apps.get(i);
            View v;
            if (it.startsWith("folder:")) v = folderCell(it.substring(7), folders.get(it.substring(7)), icon);
            else { LauncherActivity.AppEntry e = a.findPkg(it); v = appCell(e, e == null ? it : e.label, icon); }
            panel.addView(v, lp);
        }
        return panel;
    }

    private View appCell(String name, int icon) { return appCell(a.findApp(name), name, icon); }

    private View appCell(LauncherActivity.AppEntry e, String name, int icon) {
        LinearLayout cell = new LinearLayout(a);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(4), dp(10), dp(4), 0);
        ImageView iv = new ImageView(a);
        Drawable d = e != null && e.icon != null ? e.icon : a.getDrawable(android.R.drawable.sym_def_app_icon);
        iv.setImageDrawable(d);
        if (e == null) iv.setAlpha(0.35f);
        cell.addView(iv, new LinearLayout.LayoutParams(icon, icon));
        TextView tv = cellLabel(name);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        cell.addView(tv, lp);
        if (e != null) cell.setOnClickListener(v -> a.launchApp(e));
        return cell;
    }

    private View folderCell(String name, List<String> apps, int icon) {
        LinearLayout cell = new LinearLayout(a);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(4), dp(10), dp(4), 0);
        android.widget.GridLayout g = new android.widget.GridLayout(a);
        g.setColumnCount(3);
        int pad = Math.max(2, icon / 12), mini = (icon - 2 * pad) / 3 - dp(2);
        g.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(icon * 0.26f);
        bg.setColor(0x40FFFFFF);
        g.setBackground(bg);
        if (apps != null) {
            int n = 0;
            for (String l : apps) {
                LauncherActivity.AppEntry e = a.findApp(l);
                if (e == null || e.icon == null) continue;
                ImageView iv = new ImageView(a);
                iv.setImageDrawable(e.icon);
                android.widget.GridLayout.LayoutParams lp = new android.widget.GridLayout.LayoutParams();
                lp.width = mini;
                lp.height = mini;
                lp.setMargins(dp(1), dp(1), dp(1), dp(1));
                g.addView(iv, lp);
                if (++n >= 9) break;
            }
        }
        cell.addView(g, new LinearLayout.LayoutParams(icon, icon));
        TextView tv = cellLabel(name);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        cell.addView(tv, lp);
        cell.setOnClickListener(v -> openFolder(name, apps));
        return cell;
    }

    private View widgetCard(String name) {
        FrameLayout card = new FrameLayout(a);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(22));
        bg.setColor(0x1FFFFFFF);
        bg.setStroke(Math.max(1, dp(1)), 0x1AFFFFFF);
        card.setBackground(bg);
        TextView t = new TextView(a);
        t.setText(name);
        t.setTextSize(15);
        t.setTextColor(DIM);
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        card.addView(t, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));
        LauncherActivity.AppEntry e = a.findApp(name);
        if (e != null) {
            ImageView iv = new ImageView(a);
            iv.setImageDrawable(e.icon);
            iv.setAlpha(0.8f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM | Gravity.END);
            lp.setMargins(0, 0, dp(14), dp(14));
            card.addView(iv, lp);
            card.setOnClickListener(v -> a.launchApp(e));
        }
        return card;
    }

    private View dockIcon(LauncherActivity.AppEntry e, String name, int size) {
        ImageView iv = new ImageView(a);
        iv.setImageDrawable(e != null && e.icon != null ? e.icon : a.getDrawable(android.R.drawable.sym_def_app_icon));
        if (e == null) iv.setAlpha(0.35f);
        iv.setPadding(dp(4), dp(4), dp(4), dp(4));
        iv.setContentDescription(name);
        if (e != null) iv.setOnClickListener(v -> a.launchApp(e));
        iv.setLayoutParams(new LinearLayout.LayoutParams(size + dp(8), size + dp(8)));
        return iv;
    }

    /** 文件夹面板：和 ColorOS 一样压暗背景、中间一块圆角面板；点面板外面关掉 */
    private void openFolder(String name, List<String> labels) {
        closeFolder();
        folderLayer = new FrameLayout(a);
        folderLayer.setBackgroundColor(0x99000000);
        folderLayer.setOnClickListener(v -> closeFolder());
        LinearLayout panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(32), dp(24), dp(32), dp(28));
        panel.setClickable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(30));
        bg.setColor(0xF0262C36);
        panel.setBackground(bg);
        TextView title = new TextView(a);
        title.setText(name);
        title.setTextSize(24);
        title.setTextColor(TXT);
        title.setPadding(dp(4), 0, 0, dp(18));
        panel.addView(title);
        List<LauncherActivity.AppEntry> apps = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        if (labels != null) for (String l : labels) {
            LauncherActivity.AppEntry e = a.findApp(l);
            if (e != null) { if (!apps.contains(e)) apps.add(e); } else missing.add(l);
        }
        if (apps.isEmpty()) {
            TextView t = new TextView(a);
            t.setText(labels == null || labels.isEmpty() ? "这个文件夹还没同步：在手机上打开它一次就有了" : "里面的 App 没找到：" + missing);
            t.setTextColor(DIM);
            t.setTextSize(15);
            panel.addView(t);
        } else {
            android.widget.GridLayout g = new android.widget.GridLayout(a);
            g.setColumnCount(Math.min(6, Math.max(3, apps.size())));
            for (LauncherActivity.AppEntry e : apps) {
                LinearLayout cell = new LinearLayout(a);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(dp(8), dp(8), dp(8), dp(8));
                ImageView iv = new ImageView(a);
                iv.setImageDrawable(e.icon);
                cell.addView(iv, new LinearLayout.LayoutParams(dp(60), dp(60)));
                TextView tv = cellLabel(e.label);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), -2);
                lp.topMargin = dp(6);
                cell.addView(tv, lp);
                cell.setOnClickListener(v -> { closeFolder(); a.launchApp(e); });
                g.addView(cell);
            }
            panel.addView(g);
        }
        folderLayer.addView(panel, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.addView(folderLayer, new FrameLayout.LayoutParams(-1, -1));
    }

    /**
     * 横着排的页，但触控板的双指滚动注入的是竖直的滑动：把竖直位移也当成横向的（往上划 = 往后翻），
     * 横着拖照样能翻。点图标不受影响（移动超过手指抖动范围才拦下来当翻页）。
     */
    static final class Pager extends HorizontalScrollView {
        private float downX, downY;
        private final int slop;
        int stride;
        private boolean flung;

        /** 松手或甩完都停在整页边界上，不留半页 */
        @Override public void fling(int velocityX) {
            if (stride <= 0) { super.fling(velocityX); return; }
            flung = true;
            int page = getScrollX() / stride + (velocityX > 0 ? 1 : 0);
            smoothScrollTo(Math.max(0, page) * stride, 0);
        }

        private void snap() {
            if (stride <= 0) return;
            smoothScrollTo(Math.round(getScrollX() / (float) stride) * stride, 0);
        }

        Pager(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
        }

        private MotionEvent map(MotionEvent e) {
            MotionEvent m = MotionEvent.obtain(e);
            float dx = e.getX() - downX, dy = e.getY() - downY;
            float d = Math.abs(dy) > Math.abs(dx) ? dy : dx;
            m.setLocation(downX + d, downY);
            return m;
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { downX = e.getX(); downY = e.getY(); }
            if (e.getActionMasked() == MotionEvent.ACTION_MOVE
                    && (Math.abs(e.getX() - downX) > slop || Math.abs(e.getY() - downY) > slop)) return true;
            MotionEvent m = map(e);
            boolean r = super.onInterceptTouchEvent(m);
            m.recycle();
            return r;
        }

        /** 鼠标滚轮（触控板双指滑）：上下滚也翻页，停下 0.2 秒后吸附到整页 */
        @Override public boolean onGenericMotionEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL), hz = e.getAxisValue(MotionEvent.AXIS_HSCROLL);
                float unit = ViewConfiguration.get(getContext()).getScaledHorizontalScrollFactor();
                scrollBy(Math.round((hz - v) * unit), 0);
                removeCallbacks(snapLater);
                postDelayed(snapLater, 200);
                return true;
            }
            return super.onGenericMotionEvent(e);
        }

        private final Runnable snapLater = this::snap;

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { downX = e.getX(); downY = e.getY(); flung = false; }
            MotionEvent m = map(e);
            boolean r = super.onTouchEvent(m);
            m.recycle();
            if ((e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) && !flung) post(this::snap);
            return r;
        }
    }
}
