"""把手机 ColorOS 桌面的文件夹分类导出成 folders.json，推给 GlassDesk。

ColorOS 桌面不对外开放 favorites 数据，只能用 uiautomator 一页页、一个个文件夹点开读。
用法: python crawl_folders.py [adb serial]   （手机要解锁、停在桌面，GlassDesk 黑屏先关）
"""
import json
import re
import subprocess
import sys
import time

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "192.0.2.14:5555"
LAUNCHER = "com.android.launcher"
OUT_LOCAL = "folders.json"
OUT_REMOTE = "/sdcard/Android/data/io.local.glassdesk/files/folders.json"


def adb(*args, check=True):
    r = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True)
    if check and r.returncode != 0:
        raise RuntimeError(r.stderr.decode("utf-8", "replace"))
    return r.stdout.decode("utf-8", "replace")


def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/gd_ui.xml")
    return adb("shell", "cat", "/sdcard/gd_ui.xml")


def nodes(xml):
    out = []
    for m in re.finditer(r"<node [^>]*>", xml):
        n = m.group(0)
        g = lambda k: (re.search(k + r'="([^"]*)"', n) or [None, ""])[1]
        b = [int(v) for v in re.findall(r"\d+", g("bounds"))]
        out.append(dict(pkg=g("package"), cls=g("class").split(".")[-1], text=g("text"),
                        desc=g("content-desc"), rid=g("resource-id").split("/")[-1], b=b))
    return out


def tap(b):
    adb("shell", "input", "-d", "0", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2))


def page_items(ns):
    """返回 (文件夹 [(名字, bounds)], 散放的 App 标签, Dock 标签)"""
    folders, apps, dock = [], [], []
    for n in ns:
        if n["pkg"] != LAUNCHER:
            continue
        if n["desc"].startswith("文件夹："):
            folders.append((n["desc"][len("文件夹："):], n["b"]))
        elif n["cls"] == "TextView" and n["rid"] != "folder_icon_name":
            label = n["text"] or n["desc"]
            if not label or label in ("问小布按钮",):
                continue
            (dock if n["b"][1] > 2000 else apps).append(label)
    return folders, apps, dock


def read_open_folder():
    """文件夹打开后读里面的 App；文件夹多页时左滑继续读"""
    labels, last_sig = [], None
    for _ in range(6):
        ns = nodes(dump())
        cur = [n["text"] or n["desc"] for n in ns
               if n["pkg"] == LAUNCHER and n["cls"] == "TextView" and n["rid"] != "folder_icon_name"
               and (n["text"] or n["desc"]) and n["b"][1] < 2000]
        sig = tuple(cur)
        if sig == last_sig:
            break
        last_sig = sig
        for c in cur:
            if c not in labels:
                labels.append(c)
        adb("shell", "input", "-d", "0", "swipe", "900", "1200", "200", "1200", "250")
        time.sleep(0.8)
    return labels


def main():
    adb("shell", "input", "-d", "0", "keyevent", "KEYCODE_HOME")
    time.sleep(1)
    adb("shell", "input", "-d", "0", "keyevent", "KEYCODE_HOME")
    time.sleep(1.2)
    result = {"folders": [], "desktop": [], "dock": []}
    seen_pages = set()
    for page in range(10):
        ns = nodes(dump())
        folders, apps, dock = page_items(ns)
        sig = (tuple(f for f, _ in folders), tuple(apps))
        if sig in seen_pages:
            break
        seen_pages.add(sig)
        print(f"page {page}: {len(folders)} folders, {len(apps)} apps")
        for a in apps:
            if a not in result["desktop"]:
                result["desktop"].append(a)
        for d in dock:
            if d not in result["dock"]:
                result["dock"].append(d)
        for name, b in folders:
            tap(b)
            time.sleep(1.3)
            members = read_open_folder()
            print(f"  [{name}] {len(members)}: {members}")
            result["folders"].append({"name": name, "apps": members})
            adb("shell", "input", "-d", "0", "keyevent", "KEYCODE_BACK")
            time.sleep(1.0)
        adb("shell", "input", "-d", "0", "swipe", "950", "1200", "100", "1200", "300")
        time.sleep(1.2)
    adb("shell", "input", "-d", "0", "keyevent", "KEYCODE_HOME")
    with open(OUT_LOCAL, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    adb("push", OUT_LOCAL, OUT_REMOTE)
    print("folders:", len(result["folders"]), "desktop:", len(result["desktop"]), "dock:", len(result["dock"]))


if __name__ == "__main__":
    main()
