package io.local.glassdesk;

import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在手机上同步 ColorOS 桌面的文件夹分类（ColorOS 不开放桌面数据，只能从界面上读）。
 *  只做被动：你平时翻桌面/打开文件夹时，顺手记下看到的文件夹名和里面的 App，不点任何东西。
 *  （以前还有个「主动同步」会自己翻页、逐个点开主屏文件夹，在主力机上风险太大，2026-11-13 删掉了。）
 * 结果存在 prefs "folders"：{folders:[{name,apps:[标签]}], desktop:[标签], updated:毫秒}
 */
final class FolderSync {
    static final String TAG = "GlassDesk.Folders";
    static final String LAUNCHER = "com.android.launcher";
    static final String ID_FOLDER_NAME = LAUNCHER + ":id/folder_name";
    static final String ID_FOLDER_CONTENT = LAUNCHER + ":id/folder_content";
    static final String ID_WORKSPACE = LAUNCHER + ":id/workspace";
    static final String FOLDER_PREFIX = "文件夹：";
    static final String ID_HOTSEAT = LAUNCHER + ":id/hotseat";

    private final GlassService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private long lastPassive = 0;

    FolderSync(GlassService svc) { this.svc = svc; }

    // ---------------- 存取 ----------------

    static final class Data {
        final Map<String, List<String>> folders = new LinkedHashMap<>();
        final Set<String> desktop = new LinkedHashSet<>();
        long updated;
    }

    static Data load(SharedPreferences p) {
        Data d = new Data();
        try {
            JSONObject o = new JSONObject(p.getString("folders", "{}"));
            JSONArray fs = o.optJSONArray("folders");
            if (fs != null) for (int i = 0; i < fs.length(); i++) {
                JSONObject f = fs.getJSONObject(i);
                List<String> apps = new ArrayList<>();
                JSONArray a = f.getJSONArray("apps");
                for (int k = 0; k < a.length(); k++) apps.add(a.getString(k));
                d.folders.put(f.getString("name"), apps);
            }
            JSONArray ds = o.optJSONArray("desktop");
            if (ds != null) for (int i = 0; i < ds.length(); i++) d.desktop.add(ds.getString(i));
            d.updated = o.optLong("updated");
        } catch (Exception ignored) { }
        return d;
    }

    private void save(Data d) {
        try {
            JSONObject o = new JSONObject();
            JSONArray fs = new JSONArray();
            for (Map.Entry<String, List<String>> e : d.folders.entrySet()) {
                JSONObject f = new JSONObject();
                f.put("name", e.getKey());
                f.put("apps", new JSONArray(e.getValue()));
                fs.put(f);
            }
            o.put("folders", fs);
            o.put("desktop", new JSONArray(new ArrayList<>(d.desktop)));
            o.put("updated", System.currentTimeMillis());
            svc.prefs().edit().putString("folders", o.toString()).apply();
        } catch (Exception e) {
            Log.e(TAG, "save failed", e);
        }
    }

    // ---------------- 读界面 ----------------

    private AccessibilityNodeInfo launcherRoot() {
        SparseArray<List<AccessibilityWindowInfo>> all = svc.getWindowsOnAllDisplays();
        List<AccessibilityWindowInfo> wins = all.get(Display.DEFAULT_DISPLAY);
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null && LAUNCHER.contentEquals(r.getPackageName())) return r;
        }
        return null;
    }

    private static String label(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) t = n.getContentDescription();
        return t == null ? null : t.toString().trim();
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out);
    }

    /** 当前打开的文件夹：返回 [名字, App...]，没打开返回 null */
    private List<String> readOpenFolder(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> names = root.findAccessibilityNodeInfosByViewId(ID_FOLDER_NAME);
        if (names == null || names.isEmpty()) return null;
        String name = label(names.get(0));
        if (name == null || name.isEmpty()) return null;
        List<String> out = new ArrayList<>();
        out.add(name);
        List<AccessibilityNodeInfo> contents = root.findAccessibilityNodeInfosByViewId(ID_FOLDER_CONTENT);
        AccessibilityNodeInfo content = contents == null || contents.isEmpty() ? root : contents.get(0);
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(content, all);
        for (AccessibilityNodeInfo n : all) {
            if (n.getClassName() == null || !n.getClassName().toString().endsWith("TextView")) continue;
            if (ID_FOLDER_NAME.equals(n.getViewIdResourceName())) continue;
            String l = label(n);
            if (l != null && !l.isEmpty() && !out.contains(l)) out.add(l);
        }
        return out;
    }

    /** 桌面当前页：文件夹图标名 + 散放的 App（不含 Dock） */
    private void readPage(AccessibilityNodeInfo root, List<String> folderNames, List<String> apps,
                          List<AccessibilityNodeInfo> folderNodes) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        Rect b = new Rect();
        for (AccessibilityNodeInfo n : all) {
            CharSequence desc = n.getContentDescription();
            if (desc != null && desc.toString().startsWith(FOLDER_PREFIX)) {
                folderNames.add(desc.toString().substring(FOLDER_PREFIX.length()));
                if (folderNodes != null) folderNodes.add(n);
                continue;
            }
            if (n.getClassName() == null || !n.getClassName().toString().endsWith("TextView")) continue;
            String rid = n.getViewIdResourceName();
            if (rid != null && rid.endsWith("folder_icon_name")) continue;
            n.getBoundsInScreen(b);
            if (b.top > 1950) continue;               // Dock 和底部
            String l = label(n);
            if (l != null && !l.isEmpty() && !l.contains("按钮")) apps.add(l);
        }
    }

    // ---------------- 整个桌面的布局（眼镜桌面照着摆） ----------------
    //  ColorOS 把所有页都挂在无障碍树里：屏幕外的页横坐标依次往右排，每页宽 = 屏宽 + 1（2026-11-14 实测，
    //  第 2 页第 1 列 left=1129 = 48 + 1081）。所以回到桌面读一次就有全部页，不用你一页页翻。
    //  屏幕外的格子右边被裁到屏幕边（right=1080），宽度只能从屏幕内的格子量；高度不被裁。
    //  负一屏（left<0）不要。存在 prefs "home"：{cols,rows,pages:[[{t,n,c,r,w,h}]],dock:[名字],updated}

    private long lastLayoutRead = 0;
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 调试：手机正停在桌面时立刻读一次布局（只读） */
    void syncLayoutNow() {
        AccessibilityNodeInfo root = launcherRoot();
        if (root == null) { Log.i(TAG, "home layout: 桌面不在前台"); return; }
        lastLayoutRead = 0;
        maybeReadLayout(root);
    }

    private void maybeReadLayout(AccessibilityNodeInfo root) {
        long now = System.currentTimeMillis();
        if (now - lastLayoutRead < 5000) return;
        lastLayoutRead = now;
        int screenW = svc.getResources().getDisplayMetrics().widthPixels;
        android.view.Display d0 = svc.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d0 != null) { android.graphics.Point p = new android.graphics.Point(); d0.getRealSize(p); screenW = Math.min(p.x, p.y); }
        int w = screenW;
        worker.execute(() -> {                       // 整棵树一千多个节点，别在主线程（触控板也在主线程）上读
            try {
                JSONObject layout = readLayout(root, w);
                if (layout == null) return;
                String old = svc.prefs().getString("home", "");
                // 行列数变了：再读到一次一样的才换（真改了桌面网格会一直是新的；动画中间读错的不会连着两次一样）。
                // 旧的本身就不像手机桌面（之前读坏存下的）就直接换。
                String grid = layout.optInt("cols") + "x" + layout.optInt("rows"), oldGrid = "";
                boolean oldSane = false;
                try {
                    JSONObject o = new JSONObject(old);
                    oldGrid = o.optInt("cols") + "x" + o.optInt("rows");
                    oldSane = o.optInt("cols") >= 3 && o.optInt("cols") <= 7;
                } catch (Exception ignored) { }
                if (oldSane && !grid.equals(oldGrid) && !grid.equals(pendingGrid)) {
                    pendingGrid = grid;
                    Log.i(TAG, "home layout 网格 " + oldGrid + " → " + grid + "，等下次读到一样的再换");
                    return;
                }
                pendingGrid = null;
                JSONObject cmp = new JSONObject(layout.toString());
                cmp.remove("updated");
                String oldCmp = "";
                try { JSONObject o = new JSONObject(old); o.remove("updated"); oldCmp = o.toString(); } catch (Exception ignored) { }
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(new java.io.File(svc.getExternalFilesDir(null), "home.json"))) {
                    o.write(layout.toString(1).getBytes(java.nio.charset.StandardCharsets.UTF_8));   // 调试用：adb 能拉
                } catch (Exception ignored) { }
                if (!cmp.toString().equals(oldCmp)) {
                    svc.prefs().edit().putString("home", layout.toString()).apply();
                    Log.i(TAG, "home layout " + layout.optJSONArray("pages").length() + " pages, dock " + layout.optJSONArray("dock"));
                    h.post(() -> { LauncherActivity la = LauncherActivity.instance; if (la != null) la.onHomeLayoutChanged(); });
                }
            } catch (Exception e) {
                Log.w(TAG, "layout read failed " + e);
            }
        });
    }

    private static final class Cell {
        String type, name;
        final Rect b = new Rect();
    }

    /** 出现最多的那档尺寸（8px 一档，一样多取大的），返回这一档里的中位值 */
    private static int mostCommon(List<Integer> vals) {
        java.util.TreeMap<Integer, Integer> hist = new java.util.TreeMap<>();
        for (int v : vals) hist.merge(v / 8, 1, Integer::sum);
        int best = -1, bestN = 0;
        for (Map.Entry<Integer, Integer> e : hist.entrySet()) if (e.getValue() >= bestN) { best = e.getKey(); bestN = e.getValue(); }
        if (best < 0) return 0;
        List<Integer> in = new ArrayList<>();
        for (int v : vals) if (v / 8 == best) in.add(v);
        java.util.Collections.sort(in);
        return in.get(in.size() / 2);
    }

    private volatile String lastRejected;
    private String pendingGrid;

    private JSONObject readLayout(AccessibilityNodeInfo root, int screenW) throws Exception {
        List<AccessibilityNodeInfo> wsl = root.findAccessibilityNodeInfosByViewId(ID_WORKSPACE);
        if (wsl == null || wsl.isEmpty()) return null;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(wsl.get(0), all);
        List<Cell> cells = new ArrayList<>();
        for (AccessibilityNodeInfo n : all) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.left < 0 || b.right < 0 || b.top < 0) continue;          // 负一屏（实测 [0,196][-1130,466] 这种）
            CharSequence cls = n.getClassName(), desc = n.getContentDescription(), text = n.getText();
            String rid = n.getViewIdResourceName();
            Cell c = new Cell();
            if (desc != null && desc.toString().startsWith(FOLDER_PREFIX)) {
                c.type = "folder";
                c.name = desc.toString().substring(FOLDER_PREFIX.length());
            } else if (cls != null && cls.toString().endsWith("AppWidgetHostView") && desc != null) {
                c.type = "widget";
                c.name = desc.toString();
            } else if (cls != null && cls.toString().endsWith("TextView") && n.isClickable() && rid == null
                    && text != null && text.length() > 0) {
                c.type = "app";
                c.name = text.toString().trim();
            } else {
                continue;
            }
            c.b.set(b);
            cells.add(c);
        }
        if (cells.isEmpty()) return null;
        // 格子大小、原点：从完整在屏幕内的 App/文件夹量。取「最常见」的宽高，不取最小值：
        //  翻页翻到一半、桌面动画没停时，屏幕边上的格子被裁成半个，取最小值会把格子量小一半
        //  （2026-11-15 22:55 读成 9 列 × 8 行，眼镜桌面的图标全缩成一半）。贴着屏幕边的格子不拿来量。
        List<Integer> ws = new ArrayList<>(), hts = new ArrayList<>();
        int ox = Integer.MAX_VALUE, oy = Integer.MAX_VALUE;
        for (Cell c : cells) {
            oy = Math.min(oy, c.b.top);
            if (c.b.right <= c.b.left || c.b.left <= 0 || c.b.right >= screenW) continue;
            ox = Math.min(ox, c.b.left);
            if ("widget".equals(c.type)) continue;
            ws.add(c.b.width());
            hts.add(c.b.height());
        }
        int cellW = mostCommon(ws), cellH = mostCommon(hts);
        if (cellW < 50 || cellH < 50 || ox == Integer.MAX_VALUE) return null;
        int stride = screenW + 1;
        int cols = Math.max(1, Math.round((screenW - 2f * ox) / cellW));
        int rows = 1;
        java.util.TreeMap<Integer, JSONArray> pages = new java.util.TreeMap<>();
        for (Cell c : cells) {
            int page = c.b.left / stride;
            int x = c.b.left - page * stride;
            int col = Math.round((x - ox) / (float) cellW), row = Math.round((c.b.top - oy) / (float) cellH);
            int spanX = c.b.right > c.b.left ? Math.max(1, Math.round(c.b.width() / (float) cellW)) : ("widget".equals(c.type) ? cols - col : 1);
            int spanY = Math.max(1, Math.round(c.b.height() / (float) cellH));
            if (col < 0 || row < 0 || col >= cols) continue;
            rows = Math.max(rows, row + spanY);
            JSONObject o = new JSONObject();
            o.put("t", c.type).put("n", c.name).put("c", col).put("r", row).put("w", Math.min(spanX, cols - col)).put("h", spanY);
            JSONArray arr = pages.get(page);
            if (arr == null) { arr = new JSONArray(); pages.put(page, arr); }
            boolean dup = false;                                            // 文件夹的 TextView 和 FrameLayout 会各读到一次
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.getJSONObject(i);
                if (e.optInt("c") == col && e.optInt("r") == row) { dup = true; break; }
            }
            if (!dup) arr.put(o);
        }
        if (cols < 3 || cols > 7 || rows > 10) {          // 手机桌面是 4~6 列：不像的话多半是读在动画中间，不用
            String r = cols + "×" + rows + "（格子 " + cellW + "×" + cellH + "，原点 " + ox + "," + oy + "）";
            Log.w(TAG, "home layout 不像手机桌面，不用：" + r);
            if (!r.equals(lastRejected)) { lastRejected = r; String m = "手机桌面布局读到 " + r + "，不像，没用"; h.post(() -> svc.logEvent(m)); }
            return null;
        }
        JSONArray pageArr = new JSONArray();
        for (JSONArray a : pages.values()) pageArr.put(a);
        JSONArray dock = new JSONArray();
        List<AccessibilityNodeInfo> hs = root.findAccessibilityNodeInfosByViewId(ID_HOTSEAT);
        if (hs != null && !hs.isEmpty()) {
            List<AccessibilityNodeInfo> dn = new ArrayList<>();
            collect(hs.get(0), dn);
            List<Cell> dc = new ArrayList<>();
            for (AccessibilityNodeInfo n : dn) {
                if (!n.isClickable()) continue;
                CharSequence l = n.getContentDescription() != null ? n.getContentDescription() : n.getText();
                if (l == null || l.length() == 0) continue;
                Cell c = new Cell();
                c.name = l.toString().startsWith(FOLDER_PREFIX) ? l.toString().substring(FOLDER_PREFIX.length()) : l.toString().trim();
                n.getBoundsInScreen(c.b);
                dc.add(c);
            }
            dc.sort((a, b) -> Integer.compare(a.b.left, b.b.left));
            for (Cell c : dc) dock.put(c.name);
        }
        JSONObject out = new JSONObject();
        out.put("cols", cols).put("rows", rows).put("pages", pageArr).put("dock", dock).put("updated", System.currentTimeMillis());
        return out;
    }

    // ---------------- 被动 ----------------

    void onLauncherEvent() {
        long now = System.currentTimeMillis();
        if (now - lastPassive < 700) return;
        lastPassive = now;
        h.postDelayed(this::passiveRead, 600);
    }

    private void passiveRead() {
        AccessibilityNodeInfo root = launcherRoot();
        if (root == null) return;
        maybeReadLayout(root);
        Data d = load(svc.prefs());
        List<String> folder = readOpenFolder(root);
        boolean changed = false;
        if (folder != null) {
            String name = folder.remove(0);
            List<String> old = d.folders.get(name);
            if (!folder.equals(old)) {
                d.folders.put(name, folder);
                d.desktop.removeAll(folder);
                changed = true;
                Log.i(TAG, "passive folder " + name + " " + folder);
            }
        } else {
            List<String> names = new ArrayList<>(), apps = new ArrayList<>();
            readPage(root, names, apps, null);
            for (String n : names) if (!d.folders.containsKey(n)) { d.folders.put(n, new ArrayList<>()); changed = true; }
            for (String a : apps) {
                if (d.desktop.add(a)) changed = true;
                for (List<String> f : d.folders.values()) if (f.remove(a)) changed = true;   // 从文件夹挪到了桌面
            }
        }
        if (changed) save(d);
    }
}
