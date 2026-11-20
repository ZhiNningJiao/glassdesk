package io.local.glassdesk;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 眼镜上的分类启动器：左边是你手机桌面的文件夹（同步来的），右边是这个文件夹里的 App。
 * 点 App → 在眼镜上铺满打开。三指轻点触控板回到这里。
 */
public class LauncherActivity extends Activity {
    private static final int BG = 0xFF101318, SIDE = 0xFF171B22, SEL = 0xFF2A3240, TXT = 0xFFE6E9EF, DIM = 0xFF8A93A3;

    static final class AppEntry {
        String label;
        ComponentName cn;
        ResolveInfo ri;
        Drawable icon;
    }

    private final Map<String, AppEntry> byLabel = new HashMap<>();
    private final List<AppEntry> allApps = new ArrayList<>();
    private final LinkedHashMap<String, List<AppEntry>> categories = new LinkedHashMap<>();
    private String current;
    static final String NOTIF = "通知";
    static final String HOME = "主页";
    private android.widget.FrameLayout mainArea;
    private ScrollView dash;

    private LinearLayout side;
    private LinearLayout listRoot;          // 分类视图（通知、全部应用、文件夹）
    private HomeView home;                  // ColorOS 样式的主页
    private GridView grid;
    private TextView footer, modeBtn;

    private void updateModeBtn() {
        GlassService s = GlassService.instance;
        modeBtn.setText(s == null ? "光标模式：—" : (s.gyroMode() ? "光标：陀螺仪 · 点这里切到触控板" : "光标：触控板 · 点这里切到陀螺仪"));
    }
    private final List<AppEntry> shown = new ArrayList<>();
    private final Handler h = new Handler(Looper.getMainLooper());

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    static volatile LauncherActivity instance;

    @Override protected void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(BG);
        root.setPadding(0, dp(44), 0, 0);       // 让开 ColorOS 盖在上面的窗口标题栏（眼镜上约 56px）

        LinearLayout sideCol = new LinearLayout(this);
        sideCol.setOrientation(LinearLayout.VERTICAL);
        sideCol.setBackgroundColor(SIDE);
        ScrollView sideScroll = new ScrollView(this);
        side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(10), dp(16), dp(10), dp(10));
        sideScroll.addView(side);
        sideCol.addView(sideScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        footer = new TextView(this);
        footer.setTextColor(DIM);
        footer.setTextSize(12);
        footer.setPadding(dp(16), dp(10), dp(16), dp(14));
        sideCol.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        modeBtn = new TextView(this);
        modeBtn.setTextColor(TXT);
        modeBtn.setTextSize(14);
        modeBtn.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable mb = new GradientDrawable();
        mb.setCornerRadius(dp(10));
        mb.setColor(SEL);
        modeBtn.setBackground(mb);
        modeBtn.setOnClickListener(v -> {
            GlassService s = GlassService.instance;
            if (s != null) s.setGyroMode(!s.gyroMode());
            updateModeBtn();
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.setMargins(dp(10), 0, dp(10), dp(12));
        sideCol.addView(modeBtn, mlp);
        root.addView(sideCol, new LinearLayout.LayoutParams(dp(200), -1));

        grid = new GridView(this);
        grid.setColumnWidth(dp(104));
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setStretchMode(GridView.STRETCH_SPACING_UNIFORM);
        grid.setVerticalSpacing(dp(14));
        grid.setPadding(dp(24), dp(24), dp(24), dp(24));
        grid.setClipToPadding(false);
        grid.setSelector(new GradientDrawable());
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> {
            if (NOTIF.equals(current)) {
                GlassService s = GlassService.instance;
                if (s != null && s.notifs != null && pos < Notifs.items.size()) s.notifs.open(Notifs.items.get(pos));
                buildCategories();
            } else {
                launch(shown.get(pos));
            }
        });
        mainArea = new android.widget.FrameLayout(this);
        mainArea.addView(grid, new android.widget.FrameLayout.LayoutParams(-1, -1));
        dash = new ScrollView(this);
        mainArea.addView(dash, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.addView(mainArea, new LinearLayout.LayoutParams(0, -1, 1));

        listRoot = root;
        home = new HomeView(this);
        FrameLayout frame = new FrameLayout(this);
        frame.addView(root, new FrameLayout.LayoutParams(-1, -1));
        frame.addView(home.root, new FrameLayout.LayoutParams(-1, -1));
        setContentView(frame);
        loadApps();
    }

    @Override protected void onResume() {
        super.onResume();
        String want = getSharedPreferences("glassdesk", MODE_PRIVATE).getString("launcher_cat", null);
        if (want != null) {
            current = want;
            getSharedPreferences("glassdesk", MODE_PRIVATE).edit().remove("launcher_cat").apply();
        }
        buildCategories();
        resumed = true;
        updateModeBtn();
        GlassService gs = GlassService.instance;
        if (gs != null) gs.refreshMeeting(changed -> { if (changed && resumed && !isFinishing()) buildCategories(); });
        h.removeCallbacks(tick);
        h.postDelayed(tick, 30000);
    }

    /** 桌面已经在最前面时，再「打开」只会走这里（比如顶部下滑要切到通知栏） */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String want = getSharedPreferences("glassdesk", MODE_PRIVATE).getString("launcher_cat", null);
        if (want != null) {
            current = want;
            getSharedPreferences("glassdesk", MODE_PRIVATE).edit().remove("launcher_cat").apply();
        }
        buildCategories();
    }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        h.removeCallbacks(tick);
    }

    private boolean resumed;

    /** 手机桌面布局重新读到了（FolderSync，主线程）：正显示着就马上重排，不用等下次打开 */
    void onHomeLayoutChanged() {
        if (resumed && !isFinishing() && !home.folderOpen()) buildCategories();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (HOME.equals(current)) { buildDashboard(); home.refreshStatus(statusLine()); }
            h.postDelayed(this, 30000);
        }
    };

    /** 这是眼镜的桌面：返回/边缘右滑不能把它关掉，最多回到主页 */
    @Override public void onBackPressed() {
        if (home.folderOpen()) { home.closeFolder(); return; }
        if (!HOME.equals(current)) { current = HOME; buildCategories(); }
    }

    // ---------------- 给主页（HomeView）用的 ----------------

    /** 按桌面上的名字找 App：先精确（去空格、不分大小写），再找互相包含的（「力扣 LeetCode」↔「力扣」） */
    AppEntry findApp(String label) {
        String k = norm(label);
        if (k.isEmpty()) return null;
        AppEntry e = byLabel.get(k);
        if (e != null) return e;
        AppEntry best = null;
        int bestDiff = Integer.MAX_VALUE;
        if (k.length() >= 2) for (AppEntry x : allApps) {
            String n = norm(x.label);
            if (n.length() < 2 || !(n.contains(k) || k.contains(n))) continue;
            int diff = Math.abs(n.length() - k.length());
            if (diff < bestDiff) { bestDiff = diff; best = x; }
        }
        return best;
    }

    AppEntry findPkg(String pkg) {
        for (AppEntry x : allApps) if (x.cn.getPackageName().equals(pkg)) return x;
        return null;
    }

    /**
     * 眼镜桌面第一页「常用工作台」里放什么（按顺序）：包名 = App；「folder:名字」= 手机桌面上的那个文件夹。
     * prefs "workbench" 逗号分隔可改。
     */
    static final String DEFAULT_WORKBENCH =
            "com.ss.android.lark,com.Slack,app.linear,com.ichi2.anki,"
                    + "tv.danmaku.bili,com.google.android.youtube,com.creator.video.potplayer,com.predidit.kazumi";

    List<String> workbench() {
        List<String> out = new ArrayList<>();
        String s = getSharedPreferences("glassdesk", MODE_PRIVATE).getString("workbench", DEFAULT_WORKBENCH);
        for (String p : s.split(",")) {
            p = p.trim();
            if (out.contains(p)) continue;
            if (p.startsWith("folder:") ? p.length() > 7 : findPkg(p) != null) out.add(p);
        }
        return out;
    }

    boolean isWorkMode() { GlassService s = GlassService.instance; return s != null && s.workMode(); }

    boolean meetingActive() { GlassService s = GlassService.instance; return s != null && s.meetingActive; }

    void openMeeting() { GlassService s = GlassService.instance; if (s != null) s.openMeeting(); }

    void toggleWorkMode() { GlassService s = GlassService.instance; if (s != null) s.toggleWorkMode(); }

    /** 工作桌面上的 App（包名，按顺序）；prefs "work_apps" 逗号分隔可改。没装的跳过 */
    static final String DEFAULT_WORK_APPS = "com.ss.android.lark,com.Slack,app.linear,com.github.android,com.android.chrome,"
            + "com.anthropic.claude,com.openai.chatgpt,com.figma.mirror,com.google.android.gm,notion.id,md.obsidian,"
            + "com.microsoft.todos,com.coloros.calendar,com.volcengine.corplink";

    List<String> workApps() {
        List<String> out = new ArrayList<>();
        String s = getSharedPreferences("glassdesk", MODE_PRIVATE).getString("work_apps", DEFAULT_WORK_APPS);
        for (String p : s.split(",")) {
            p = p.trim();
            if (!out.contains(p) && findPkg(p) != null) out.add(p);
        }
        return out;
    }

    void launchApp(AppEntry e) { launch(e); }

    void openCategory(String cat) { current = cat; buildCategories(); }

    void toggleCursorMode() {
        GlassService s = GlassService.instance;
        if (s != null) s.setGyroMode(!s.gyroMode());
        updateModeBtn();
        buildCategories();
    }

    private String cursorModeText() {
        GlassService s = GlassService.instance;
        return s == null ? "光标" : s.gyroMode() ? "🎯 陀螺仪" : "👆 触控板";
    }

    private String statusLine() {
        return new SimpleDateFormat("M月d日 EEE", Locale.CHINA).format(new Date()) + "    " + batteryText() + "    " + netText();
    }

    // ---------------- 数据 ----------------

    private static String norm(String s) { return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT); }

    /**
     * App 名字和图标都在后台线程读，读完再刷新界面。
     * 以前在主线程读：ColorOS 的主题图标单个就慢，一百多个加起来卡住 10 秒，
     * 和触控板同一个主线程，你一碰手机就 5 秒无响应（ANR），系统把 GlassDesk 杀掉，无障碍服务也不会再自己起来。
     */
    private boolean appsLoading;

    private void loadApps() {
        if (appsLoading) return;
        appsLoading = true;
        PackageManager pm = getPackageManager();
        String self = getPackageName();
        new Thread(() -> {
            List<AppEntry> list = new ArrayList<>();
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
                if (self.equals(ri.activityInfo.packageName)) continue;
                AppEntry e = new AppEntry();
                e.ri = ri;
                e.label = String.valueOf(ri.loadLabel(pm));
                e.cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
                list.add(e);
            }
            list.sort((a, c) -> a.label.compareToIgnoreCase(c.label));
            h.post(() -> {                                   // 先出名字（图标位置空着）
                allApps.clear();
                allApps.addAll(list);
                byLabel.clear();
                for (AppEntry e : list) byLabel.put(norm(e.label), e);
                if (!isDestroyed()) buildCategories();
            });
            for (AppEntry e : list) {
                try { e.icon = e.ri.loadIcon(pm); } catch (Exception ignored) { }
            }
            h.post(() -> {                                   // 图标齐了再刷新一次
                appsLoading = false;
                if (!isDestroyed()) buildCategories();
            });
        }, "glassdesk-apps").start();
    }

    private List<AppEntry> resolve(List<String> labels, Set<AppEntry> used) {
        List<AppEntry> out = new ArrayList<>();
        for (String l : labels) {
            AppEntry e = byLabel.get(norm(l));
            if (e != null && !out.contains(e)) { out.add(e); used.add(e); }
        }
        return out;
    }

    private void buildCategories() {
        FolderSync.Data d = FolderSync.load(getSharedPreferences("glassdesk", MODE_PRIVATE));
        categories.clear();
        Set<AppEntry> used = new HashSet<>();
        List<AppEntry> desk = resolve(new ArrayList<>(d.desktop), used);
        LinkedHashMap<String, List<AppEntry>> folders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> f : d.folders.entrySet()) {
            List<AppEntry> apps = resolve(f.getValue(), used);
            if (!apps.isEmpty()) folders.put(f.getKey(), apps);
        }
        List<AppEntry> other = new ArrayList<>();
        for (AppEntry e : allApps) if (!used.contains(e)) other.add(e);

        categories.put(HOME, new ArrayList<>());           // 占位：主页单独渲染
        categories.put(NOTIF, new ArrayList<>());          // 占位：通知栏单独渲染
        categories.put("全部", allApps);
        if (!desk.isEmpty()) categories.put("桌面", desk);
        categories.putAll(folders);
        if (!other.isEmpty() && !folders.isEmpty()) categories.put("未分类", other);
        if (current == null || !categories.containsKey(current)) current = HOME;
        lastFolders = folders;

        side.removeAllViews();
        for (Map.Entry<String, List<AppEntry>> c : categories.entrySet()) {
            TextView t = new TextView(this);
            int count = NOTIF.equals(c.getKey()) ? Notifs.unread() : c.getValue().size();
            t.setText(HOME.equals(c.getKey()) ? "🏠 主页"
                    : NOTIF.equals(c.getKey()) ? "🔔 通知" + (count > 0 ? "  " + count : "") : c.getKey() + "  " + count);
            t.setTextSize(17);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setTextColor(c.getKey().equals(current) ? 0xFFFFFFFF : DIM);
            t.setPadding(dp(14), dp(12), dp(14), dp(12));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(c.getKey().equals(current) ? SEL : 0);
            t.setBackground(bg);
            String key = c.getKey();
            t.setOnClickListener(v -> { current = key; buildCategories(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(4);
            side.addView(t, lp);
        }
        String when = d.updated == 0 ? "还没读到" : new SimpleDateFormat("M/d HH:mm", Locale.CHINA).format(new Date(d.updated));
        footer.setText("文件夹：" + when + " 更新\n在手机上打开文件夹就会同步");

        boolean home = HOME.equals(current);
        org.json.JSONObject layout = null;
        try { layout = new org.json.JSONObject(getSharedPreferences("glassdesk", MODE_PRIVATE).getString("home", "{}")); } catch (Exception ignored) { }
        boolean colorOsHome = home && layout != null && (isWorkMode()
                || layout.optJSONArray("pages") != null && layout.optJSONArray("pages").length() > 0);
        this.home.root.setVisibility(colorOsHome ? View.VISIBLE : View.GONE);
        listRoot.setVisibility(colorOsHome ? View.GONE : View.VISIBLE);
        if (colorOsHome) this.home.build(layout, d.folders, statusLine(), Notifs.unread(), cursorModeText(), isWorkMode());
        else this.home.closeFolder();
        dash.setVisibility(home ? View.VISIBLE : View.GONE);
        grid.setVisibility(home ? View.GONE : View.VISIBLE);
        if (home && !colorOsHome) buildDashboard();
        shown.clear();
        boolean notif = NOTIF.equals(current);
        grid.setNumColumns(notif ? 1 : GridView.AUTO_FIT);
        grid.setStretchMode(notif ? GridView.STRETCH_COLUMN_WIDTH : GridView.STRETCH_SPACING_UNIFORM);
        grid.setColumnWidth(notif ? dp(600) : dp(104));
        grid.setVerticalSpacing(dp(notif ? 6 : 14));
        if (!notif) {
            List<AppEntry> list = categories.get(current);
            if (list != null) shown.addAll(list);
        }
        adapter.notifyDataSetChanged();
    }

    // ---------------- 打开 App ----------------

    private void launch(AppEntry e) {
        GlassService gs = GlassService.instance;
        if (gs != null && gs.isMirrorApp(e.cn.getPackageName())) {   // 微信这类：留在手机上跑，映射到眼镜
            gs.openMirrored(e.cn.getPackageName(), null);
            return;
        }
        int here = getDisplay() == null ? 0 : getDisplay().getDisplayId();
        if (gs != null && gs.glassesId() == here) { gs.launchOnGlasses(e.cn); return; }   // 增强模式下走 shell，见 launchOnGlasses
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(e.cn)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        ActivityOptions o = ActivityOptions.makeBasic();
        int did = getDisplay() == null ? 0 : getDisplay().getDisplayId();
        o.setLaunchDisplayId(did);
        Point p = new Point();
        if (getDisplay() != null) getDisplay().getRealSize(p);
        // 不用 setLaunchBounds：ColorOS 拔眼镜把窗口挪回手机时不清这个尺寸，App 会卡在 1920x1080 横屏（微信踩过）。靠无障碍点「最大化」铺满。
        startActivity(i, o.toBundle());
    }

    // ---------------- 主页：时间/电量/网络 + 最近 + 通知 + 文件夹 ----------------

    private LinkedHashMap<String, List<AppEntry>> lastFolders = new LinkedHashMap<>();

    private TextView label(String text, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private TextView section(String title) {
        TextView t = label(title, 15, DIM);
        t.setPadding(0, dp(22), 0, dp(10));
        return t;
    }

    private String batteryText() {
        Intent b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return "";
        int lv = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        int sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        int st = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
        boolean chg = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
        int pct = lv < 0 ? -1 : Math.round(lv * 100f / sc);
        return (pct < 20 ? "🪫 " : "🔋 ") + pct + "%" + (chg ? " 充电中" : "");
    }

    private String netText() {
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        android.net.NetworkCapabilities nc;
        try { nc = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork()); } catch (Exception e) { return ""; }
        if (nc == null) return "无网络";
        String s = nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                : nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ? "移动数据" : "已联网";
        if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) s += " · VPN";
        return "📶 " + s;
    }

    List<AppEntry> recentApps() {
        List<AppEntry> out = new ArrayList<>();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(getSharedPreferences("glassdesk", MODE_PRIVATE).getString("session", "[]"));
            Map<String, AppEntry> byPkg = new HashMap<>();
            for (AppEntry e : allApps) byPkg.put(e.cn.getPackageName(), e);
            for (int i = arr.length() - 1; i >= 0 && out.size() < 10; i--) {
                AppEntry e = byPkg.get(arr.getJSONObject(i).optString("pkg"));
                if (e != null && !out.contains(e)) out.add(e);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private View appTile(AppEntry e, int iconDp) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(6), dp(6), dp(6));
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(e.icon);
        cell.addView(iv, new LinearLayout.LayoutParams(dp(iconDp), dp(iconDp)));
        TextView tv = label(e.label, 12, TXT);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(iconDp + 30), -2);
        lp.topMargin = dp(4);
        cell.addView(tv, lp);
        cell.setOnClickListener(v -> launch(e));
        return cell;
    }

    private View folderTile(String name, List<AppEntry> apps) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(8), dp(8), dp(8), dp(8));
        android.widget.GridLayout g = new android.widget.GridLayout(this);
        g.setColumnCount(2);
        g.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(SIDE);
        g.setBackground(bg);
        for (int i = 0; i < Math.min(4, apps.size()); i++) {
            AppEntry e = apps.get(i);
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(e.icon);
            android.widget.GridLayout.LayoutParams lp = new android.widget.GridLayout.LayoutParams();
            lp.width = dp(30);
            lp.height = dp(30);
            lp.setMargins(dp(3), dp(3), dp(3), dp(3));
            g.addView(iv, lp);
        }
        cell.addView(g, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView tv = label(name + " " + apps.size(), 13, TXT);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(110), -2);
        lp.topMargin = dp(6);
        cell.addView(tv, lp);
        cell.setOnClickListener(v -> { current = name; buildCategories(); });
        return cell;
    }

    private void buildDashboard() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(36), dp(24), dp(36), dp(36));

        // 顶部：大时钟 + 日期 + 电量/网络/眼镜
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.BOTTOM);
        android.widget.TextClock clock = new android.widget.TextClock(this);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("HH:mm");
        clock.setTextSize(64);
        clock.setTextColor(0xFFFFFFFF);
        head.addView(clock);
        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setPadding(dp(24), 0, 0, dp(10));
        meta.addView(label(new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(new Date()), 18, TXT));
        meta.addView(label(batteryText() + "    " + netText() + "    XREAL 已连接", 15, DIM));
        head.addView(meta);
        col.addView(head);

        // 最近在眼镜上用过的
        List<AppEntry> rec = recentApps();
        if (!rec.isEmpty()) {
            col.addView(section("最近使用"));
            LinearLayout row = new LinearLayout(this);
            for (AppEntry e : rec) row.addView(appTile(e, 56));
            android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
            hs.addView(row);
            col.addView(hs);
        }

        // 通知（最多 3 条）
        if (!Notifs.items.isEmpty()) {
            int un = Notifs.unread();
            col.addView(section("通知" + (un > 0 ? "（" + un + " 条未读）" : "")));
            GlassService s = GlassService.instance;
            for (int i = 0; i < Math.min(3, Notifs.items.size()); i++) {
                Notifs.Item it = Notifs.items.get(i);
                View r = notifRow(i, null);
                r.setOnClickListener(v -> { if (s != null && s.notifs != null) s.notifs.open(it); buildCategories(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = dp(6);
                col.addView(r, lp);
            }
            TextView more = label("全部通知 →", 14, 0xFF7FB2FF);
            more.setPadding(0, dp(4), 0, 0);
            more.setOnClickListener(v -> { current = NOTIF; buildCategories(); });
            col.addView(more);
        }

        // 文件夹（跟手机桌面一样的分类）
        if (!lastFolders.isEmpty()) {
            col.addView(section("文件夹"));
            android.widget.GridLayout g = new android.widget.GridLayout(this);
            g.setColumnCount(8);
            for (Map.Entry<String, List<AppEntry>> f : lastFolders.entrySet()) g.addView(folderTile(f.getKey(), f.getValue()));
            col.addView(g);
        } else {
            col.addView(section("还没同步手机桌面文件夹：点左下角「重新同步」"));
        }
        dash.removeAllViews();
        dash.addView(col);
    }

    // ---------------- 通知行 ----------------

    private View notifRow(int pos, View cv) {
        LinearLayout row;
        if (cv == null) {
            row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(12));
            bg.setColor(SIDE);
            row.setBackground(bg);
            ImageView iv = new ImageView(this);
            row.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(14), 0, 0, 0);
            TextView t1 = new TextView(this);
            t1.setTextSize(15);
            t1.setSingleLine(true);
            t1.setEllipsize(TextUtils.TruncateAt.END);
            TextView t2 = new TextView(this);
            t2.setTextColor(DIM);
            t2.setTextSize(13);
            t2.setMaxLines(2);
            t2.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(t1);
            col.addView(t2);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            TextView t3 = new TextView(this);
            t3.setTextColor(DIM);
            t3.setTextSize(12);
            row.addView(t3);
            row.setTag(new Object[]{iv, t1, t2, t3});
        } else {
            row = (LinearLayout) cv;
        }
        Object[] tag = (Object[]) row.getTag();
        Notifs.Item it = Notifs.items.get(pos);
        GlassService s = GlassService.instance;
        ((ImageView) tag[0]).setImageDrawable(s == null || s.notifs == null ? null : s.notifs.appIcon(it.pkg));
        TextView t1 = (TextView) tag[1];
        t1.setText(it.app + (TextUtils.isEmpty(it.title) ? "" : " · " + it.title));
        t1.setTextColor(it.read ? DIM : TXT);
        ((TextView) tag[2]).setText(it.text == null ? "" : it.text);
        ((TextView) tag[3]).setText(new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(it.when)));
        return row;
    }

    // ---------------- 网格 ----------------

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return NOTIF.equals(current) ? Notifs.items.size() : shown.size(); }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int i) { return NOTIF.equals(current) ? 1 : 0; }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int pos, View cv, ViewGroup parent) {
            if (NOTIF.equals(current)) return notifRow(pos, cv);
            LinearLayout cell;
            ImageView iv;
            TextView tv;
            if (cv == null) {
                cell = new LinearLayout(LauncherActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(dp(4), dp(8), dp(4), dp(8));
                iv = new ImageView(LauncherActivity.this);
                cell.addView(iv, new LinearLayout.LayoutParams(dp(60), dp(60)));
                tv = new TextView(LauncherActivity.this);
                tv.setTextColor(TXT);
                tv.setTextSize(13);
                tv.setGravity(Gravity.CENTER);
                tv.setMaxLines(2);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), -2);
                lp.topMargin = dp(6);
                cell.addView(tv, lp);
                cell.setTag(new Object[]{iv, tv});
            } else {
                cell = (LinearLayout) cv;
            }
            Object[] tag = (Object[]) cell.getTag();
            iv = (ImageView) tag[0];
            tv = (TextView) tag[1];
            AppEntry e = shown.get(pos);
            iv.setImageDrawable(e.icon);
            tv.setText(e.label);
            return cell;
        }
    };
}
