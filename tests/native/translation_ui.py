"""Exercise the signed APK using actual Android views and persistent storage."""
import subprocess
import sys
import time
from pathlib import Path
from screen_on_ui import PACKAGE, adb, locate, nodes, settings, tap


def find(tree, *labels):
    for label in labels:
        match = locate(tree, label)
        if match is not None:
            return match
    raise AssertionError((labels, [n.get("text") for n in tree if n.get("text")][:40]))


def shot(name):
    Path(name + ".png").write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"]))


def translate():
    tree = settings()
    assert locate(tree, "translation-mode-subtitle") is None
    assert locate(tree, "translation-mode-phone") is None
    assert locate(tree, "translation-mode-fullscreen") is None
    tap(find(tree, "tab-translate", "Çeviri"))
    for _ in range(8):
        tree = nodes()
        if locate(tree, "v4.3.0 (35)") is not None:
            break
        time.sleep(1)
    find(tree, "v4.3.0 (35)")
    for label in ("Hazır GTA", "Öğrenilen", "RAM", "API isteği", "Online", "Yeni kayıt"):
        find(tree, label)
    find(tree, "translation-mode-subtitle", "Altyazı")
    find(tree, "translation-mode-fullscreen", "Tam Ekran")
    find(tree, "translation-mode-phone", "Telefon")
    assert not any("undefined/api" in n.get("text", "") or "Geçmiş yüklenemedi" in n.get("text", "") for n in tree)
    return tree


def mode(tree, prefix):
    assert any(n.get("text", "").startswith(prefix) for n in tree), [n.get("text") for n in tree][:45]


def run():
    code = int(sys.argv[1])
    info = adb("shell", "dumpsys", "package", PACKAGE)
    assert "versionName=4.3.0" in info and f"versionCode={code} " in info
    if code == 24:
        # Use tablet dimensions so the two columns and mode controls are visible.
        adb("shell", "wm", "size", "1920x1200")
        adb("shell", "wm", "density", "240")
        time.sleep(3)
        tree = settings()
        for _ in range(5):
            if locate(tree, "translation-mode-fullscreen") is not None or locate(tree, "Tam Ekran Çeviri") is not None:
                break
            adb("shell", "input", "swipe", "600", "895", "600", "470", "500")
            time.sleep(1)
            tree = nodes()
        tap(find(tree, "translation-mode-fullscreen", "Tam Ekran Çeviri"))
        find(nodes(), "Tam kare düzenli olarak taranır.")
        print("24: selected full screen before in-place upgrade")
        return
    assert code == 35
    tree = translate()
    mode(tree, "Tam ekran taranır.")
    find(tree, "Watch your back!")
    find(tree, "Arkayı kolla!")
    shot("translate-35")
    tap(find(tree, "translation-mode-phone", "Telefon"))
    mode(nodes(), "Telefon mesajları doğrudan taranır.")
    tree = translate()
    mode(tree, "Telefon mesajları doğrudan taranır.")
    shot("translate-phone-35")
    tap(find(tree, "translation-mode-subtitle", "Altyazı"))
    mode(nodes(), "Seçili altyazı alanı taranır.")
    tree = translate()
    mode(tree, "Seçili altyazı alanı taranır.")
    find(tree, "Arkayı kolla!")
    tap(find(tree, "translation-mode-fullscreen", "Tam Ekran"))
    mode(nodes(), "Tam ekran taranır.")
    tap(find(nodes(), "clear-history-button", "Geçmişi temizle"))
    tree = translate()
    mode(tree, "Tam ekran taranır.")
    find(tree, "history-empty", "Henüz çeviri yok. Oyun içi metin bekleniyor.")
    assert locate(tree, "Arkayı kolla!") is None
    shot("translate-empty-35")
    tree = settings()
    for _ in range(6):
        button = locate(tree,"engine-package-option")
        if button is not None:
            tap(button)
            break
        adb("shell", "input", "swipe", "600", "900", "600", "650", "450")
        tree = nodes()
    else:
        raise AssertionError("Package option missing")
    for attempt in range(2):
        tree = nodes() if attempt == 0 else settings()
        for _ in range(7):
            control = locate(tree,"package-google")
            if control is not None:
                break
            adb("shell", "input", "swipe", "600", "900", "600", "650", "450")
            tree = nodes()
        assert control is not None and control.get("checked") == ("true" if attempt == 0 else "false")
        if attempt == 0:
            shot("translate-package-35")
            tap(control)
    print("35: package selected, Google switch persisted across relaunch")
    tree = settings()
    for _ in range(10):
        button = locate(tree, "Çeviri arşivini aç")
        if button is not None:
            tap(button)
            break
        adb("shell", "input", "swipe", "800", "950", "800", "500", "450")
        tree = nodes()
    else:
        raise AssertionError("Archive button not found")
    for _ in range(12):
        tree = nodes()
        if sum(n.get("text","").replace(".","").replace(",","") == "458915" for n in tree) >= 2:
            break
        time.sleep(1)
    else:
        raise AssertionError("GTA archive count not loaded")
    for label in ("Hazır GTA arşivi", "Sonradan eklenen", "Toplam GTA kaydı", "personal-archive-count"):
        find(tree,label)
    shot("translate-archive-35")
    print("35: installed UI verified build label, all three modes, migrated selection, persistence, history load and delete")


try:
    run()
except Exception:
    shot("translate-failure")
    raise
