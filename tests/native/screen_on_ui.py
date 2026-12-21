"""Exercise the installed ARM64 release through Android's accessibility hierarchy."""
import re
import subprocess
import sys
import time
from xml.etree import ElementTree

PACKAGE = "com.emergent.psaltyazicevirmen.g218pl"


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=35)


def nodes():
    adb("shell", "uiautomator", "dump", "/data/local/tmp/ps5-settings.xml")
    return list(ElementTree.fromstring(adb("exec-out", "cat", "/data/local/tmp/ps5-settings.xml")).iter("node"))


def locate(items, label):
    return next((node for node in items if any(
        value == label or value.startswith(label + ",") or value.endswith("/" + label)
        for value in (node.get("text", ""), node.get("content-desc", ""), node.get("resource-id", ""))
    )), None)


def tap(node):
    x, y, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x + right) // 2), str((y + bottom) // 2))
    time.sleep(1)


def settings():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "monkey", "-p", PACKAGE, "-c", "android.intent.category.LAUNCHER", "1")
    for _ in range(10):
        time.sleep(2)
        tree = nodes()
        tab = locate(tree, "tab-settings")
        if tab is None:
            tab = locate(tree, "Ayarlar")
        if tab is not None:
            tap(tab)
            time.sleep(2)
            return nodes()
        for node in tree:
            if node.get("resource-id", "").endswith("permission_deny_button"):
                tap(node)
    print([n.get("text") for n in tree if n.get("text")][:25])
    raise RuntimeError("Settings tab missing")


def switch(tree, checked):
    control = locate(tree, "screen-on-toggle")
    assert control is not None, [(n.get("text"), n.get("resource-id")) for n in tree][:45]
    assert locate(tree, "Ekranı Açık Tut") is not None
    assert control.get("checked") == checked and control.get("enabled") == "true", control.attrib
    print("Screen switch", control.get("bounds"), "checked", checked, flush=True)
    return control


def run():
    version = sys.argv[1]

    assert "versionName=" + version in adb("shell", "dumpsys", "package", PACKAGE)
    first = settings()
    if version == "4.1.5":
        width, height = map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1])
        for count in range(16):
            if locate(first, "screen-on-toggle") is not None:
                switch(first, "false")
                print("4.1.5 switch visible after swipes:", count)
                return
            adb("shell", "input", "swipe", str(width // 2), str(height * 3 // 4),
                str(width // 2), str(height // 4), "500")
            time.sleep(1)
            first = nodes()
        raise RuntimeError("4.1.5 switch missing after scrolling")
    assert any(n.get("text", "").upper() == "BAĞLANTI VE ARKA PLAN" for n in first), [n.get("text") for n in first]
    tap(switch(first, "false"))
    switch(nodes(), "true")
    tap(switch(settings(), "true"))
    switch(settings(), "false")
    print(version, "visible without scrolling, enabled and disabled preferences survived relaunch")


if __name__ == "__main__":
    try:
        run()
    except Exception:
        print(adb("logcat", "-d", "-t", "60", "AndroidRuntime:E", "ReactNativeJS:E", "*:S")[-2500:])
        raise
