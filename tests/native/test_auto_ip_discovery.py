"""Local verification suite for v4.0.2 automatic IP discovery & reconnection.

Runs with Python 3 standard library only (no JVM/Android SDK required on the developer machine)
to verify:
1. Protocol compatibility between Android `TvDiscoveryCore.kt` / `DeviceDiscoveryProof.kt` and the
   Tizen 4.0 `ps5-discovery-v1` wire specification.
2. Package ID, versionCode upgrade monotonicity, manifest permissions, and CI workflow config.
3. Pure-JVM boundary (no `android.*` or `org.json.*` imports in `core/*.kt`) and structural syntax
   integrity of all modified/created Kotlin & TypeScript files.
4. Preservation of protected features (OCR, translation engines, subtitle tracking, phone mode, UI).
"""

from __future__ import annotations

import hashlib
import hmac
import json
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE_DIR = ROOT / "frontend/modules/ps5-translator/android/src/main/java/expo/modules/ps5translator"
CORE_DIR = NATIVE_DIR / "core"
MANIFEST = ROOT / "frontend/modules/ps5-translator/android/src/main/AndroidManifest.xml"
APP_JSON = ROOT / "frontend/app.json"
WORKFLOW = ROOT / ".github/workflows/android-ocr-build.yml"


def with_http_observer(baseline: str) -> str:
    # The same Unicode count feeds the unchanged reservation and the observer.
    # Enforce the entire provider body, including the write-before-count order.
    count = "queries.sumOf { it.codePointCount(0, it.length) }"
    budget = "TranslationArchive.get(app).reserveCloudUsage("
    return baseline.replace(budget + count, "val characters = " + count + "\n      " + budget + "characters").replace(
        "it.write(payload) }", "it.write(payload) }\n      attempt?.sentBody(characters)")


def hmac_proof(key_hex: str, role: str, exchange: str) -> str:
    return hmac.new(
        bytes.fromhex(key_hex),
        f"ps5-discovery-v1|{role}|{exchange}".encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()


def strip_kotlin_literals_and_comments(src: str) -> str:
    out: list[str] = []
    i = 0
    n = len(src)
    while i < n:
        ch = src[i]
        if ch == "/" and i + 1 < n and src[i + 1] == "/":
            nl = src.find("\n", i)
            i = n if nl < 0 else nl
        elif ch == "/" and i + 1 < n and src[i + 1] == "*":
            end = src.find("*/", i + 2)
            i = n if end < 0 else end + 2
        elif src.startswith('"""', i):
            end = src.find('"""', i + 3)
            i = n if end < 0 else end + 3
        elif ch == '"':
            i += 1
            while i < n and src[i] != '"':
                i += 2 if src[i] == "\\" else 1
            i += 1
        elif ch == "'":
            i += 1
            while i < n and src[i] != "'":
                i += 2 if src[i] == "\\" else 1
            i += 1
        else:
            out.append(ch)
            i += 1
    return "".join(out)


class AutoIpDiscoveryVerification(unittest.TestCase):
    def test_golden_hmac_vector_matches_tizen_and_kotlin(self) -> None:
        key_hex = "00112233445566778899aabbccddeeff"
        fields = [
            "fedcba9876543210fedcba9876543210",
            "0123456789abcdef0123456789abcdef",
            "0" * 32,
            "f" * 32,
            "192.168.1.15",
            "8787",
        ]
        exchange = "|".join(fields)
        expected = "83c0fa157bc807491f187971377e5a078080d6d04bf6380d2d2d98449ffdb41a"
        self.assertEqual(hmac_proof(key_hex, "server", exchange), expected)

        checks_kt = (ROOT / "tests/native/V32DiscoveryChecks.kt").read_text(encoding="utf-8")
        self.assertIn(expected, checks_kt)

        proof_kt = (CORE_DIR / "DeviceDiscoveryProof.kt").read_text(encoding="utf-8")
        self.assertIn("ps5-discovery-v1|$role|$session", proof_kt)
        self.assertIn("HmacSHA256", proof_kt)

    def test_discovery_protocol_matches_tizen_4_contract(self) -> None:
        core_kt = (CORE_DIR / "TvDiscoveryCore.kt").read_text(encoding="utf-8")
        for token in (
            'const val DEFAULT_PORT = 8790',
            'const val PATH = "/ps5-discovery"',
            '"discover"',
            '"authenticate"',
            '\\"type\\":\\"pending\\"',
            '\\"type\\":\\"challenge\\"',
            '\\"serverId\\":',
            '\\"nonce\\":',
            '\\"host\\":',
            '\\"port\\":',
            '\\"proof\\":',
            '\\"type\\":\\"accepted\\"',
            'LanAddress.normalizeIpv4',
            'listOf(Protocol(""))',
            'replacePriorSessionsForTv',
            'maxByOrNull',
            'saveVerifiedAddress',
            'readVerifiedAddress',
        ):
            self.assertIn(token, core_kt, f"Missing discovery token: {token}")

    def test_core_files_have_zero_android_or_org_json_imports(self) -> None:
        for kt_file in sorted(CORE_DIR.glob("*.kt")):
            text = kt_file.read_text(encoding="utf-8")
            self.assertNotIn("import android.", text, f"Android import in pure-JVM file {kt_file.name}")
            self.assertNotIn("import org.json.", text, f"org.json import in pure-JVM file {kt_file.name}")

    def test_kotlin_braces_and_parens_balanced(self) -> None:
        files = [
            CORE_DIR / "LanAddress.kt",
            CORE_DIR / "TvDiscoveryCore.kt",
            CORE_DIR / "TvLanDiscovery.kt",
            CORE_DIR / "SubtitleServerCore.kt",
            NATIVE_DIR / "TvDiscovery.kt",
            NATIVE_DIR / "TvLanScanner.kt",
            NATIVE_DIR / "NetworkUtils.kt",
            NATIVE_DIR / "ServerPrefs.kt",
            NATIVE_DIR / "ServerController.kt",
            NATIVE_DIR / "SubtitleServerService.kt",
            NATIVE_DIR / "Ps5TranslatorModule.kt",
            ROOT / "tests/native/V32DiscoveryChecks.kt",
        ]
        for path in files:
            cleaned = strip_kotlin_literals_and_comments(path.read_text(encoding="utf-8"))
            self.assertEqual(cleaned.count("{"), cleaned.count("}"), f"Unbalanced braces in {path.name}")
            self.assertEqual(cleaned.count("("), cleaned.count(")"), f"Unbalanced parens in {path.name}")

    def test_network_callbacks_handle_ip_change_and_restart_recovery(self) -> None:
        service_kt = (NATIVE_DIR / "SubtitleServerService.kt").read_text(encoding="utf-8")
        self.assertIn("override fun onLinkPropertiesChanged", service_kt)
        self.assertIn("ACTION_CHECK_HEALTH", service_kt)
        self.assertIn("disconnectClientsNotOn", service_kt)
        self.assertIn("ensureDiscoveryHealthy", service_kt)
        self.assertIn("TRANSPORT_WIFI", service_kt)
        self.assertIn("TRANSPORT_ETHERNET", service_kt)
        self.assertIn("Build.VERSION_CODES.O", service_kt)

        net_kt = (NATIVE_DIR / "NetworkUtils.kt").read_text(encoding="utf-8")
        self.assertIn("TRANSPORT_VPN", net_kt)
        self.assertIn("cm.getLinkProperties(network)", net_kt)

        provider_tsx = (ROOT / "frontend/src/tv/TvServerProvider.tsx").read_text(encoding="utf-8")
        self.assertIn("userStopped", provider_tsx)
        self.assertIn("startingRef", provider_tsx)
        self.assertIn('addListener("onServerState"', provider_tsx)

    def test_manifest_permissions_and_tizen_compatibility(self) -> None:
        manifest = MANIFEST.read_text(encoding="utf-8")
        for perm in (
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.CHANGE_WIFI_MULTICAST_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
            "android.permission.WAKE_LOCK",
            "android.permission.RECEIVE_BOOT_COMPLETED",
        ):
            self.assertIn(perm, manifest)
        # Must NOT add unnecessary dangerous permissions.
        for forbidden in (
            "ACCESS_FINE_LOCATION",
            "ACCESS_COARSE_LOCATION",
            "NEARBY_WIFI_DEVICES",
            "CAMERA",
            "RECORD_AUDIO",
        ):
            self.assertNotIn(forbidden, manifest)

    def test_package_identity_and_upgrade_compatibility(self) -> None:
        app = json.loads(APP_JSON.read_text(encoding="utf-8"))["expo"]
        self.assertEqual(app["android"]["package"], "com.emergent.psaltyazicevirmen.g218pl")
        self.assertGreaterEqual(app["android"]["versionCode"], 11)

        wf = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("fix/v4.0.2-auto-ip-discovery", wf)
        self.assertIn("arm64-v8a", wf)
        self.assertIn("run_core_checks.sh", wf)

    def test_protected_features_untouched_relative_to_4_1_0(self) -> None:
        has_base = subprocess.run(
            ["git", "rev-parse", "--verify", "17fb680"],
            cwd=ROOT,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ).returncode == 0
        if not has_base:
            self.skipTest("17fb680 ref is not fetched in shallow CI checkout")
        out = [
            line
            for line in subprocess.check_output(
                ["git", "diff", "--name-only", "17fb680", "de22afb4"],
                cwd=ROOT,
                text=True,
            ).splitlines()
            if line.strip()
        ]
        # Core untouched engines & UI components that must remain compatible across 4.0.2 -> 4.1.0.
        protected_patterns = (
            "ScreenTextRecognizer.kt",
            "TranslationProvider.kt",
            "GoogleCloudTranslation.kt",
            "TranslationArchive.kt",
            "SubtitleTracker.kt",
            "SmartOverlay.kt",
            "OverlayTracker.kt",
            "RemotePlayNative.kt",
        )
        for changed in out:
            basename = Path(changed).name
            for protected in protected_patterns:
                self.assertNotEqual(basename, protected, f"Protected feature file modified: {changed}")


    def test_v415_preserves_discovery_pairing_and_billing(self) -> None:
        paths = subprocess.check_output(
            ["git", "diff", "--name-only", "de22afb4", "06570421"], cwd=ROOT, text=True
        ).splitlines()
        for path in paths:
            self.assertNotIn(Path(path).name, {
                "ConsoleDdp.java", "ConsoleDiscovery.kt", "NetworkUtils.kt", "RemotePlayNative.kt",
                "consoleRecords.ts", "connect.tsx", "TvDiscoveryCore.kt", "TvPairingSession.kt",
                "TvServerProvider.tsx", "TvServerPanel.tsx", "ServerController.kt", "TvDiscovery.kt",
                "SubtitleServerCore.kt", "SubtitleServerService.kt", "GoogleCloudTranslation.kt",
                "TranslationProvider.kt", "OverlayTracker.kt", "SubtitleTracker.kt",
            })
            self.assertNotIn("billing", path.lower())


    def test_v420_preserves_discovery_pairing_and_billing(self) -> None:
        paths = subprocess.check_output(
            ["git", "diff", "--name-only", "06570421", "14ab5b0"], cwd=ROOT, text=True
        ).splitlines()
        for path in paths:
            self.assertNotIn(Path(path).name, {
                "ConsoleDdp.java", "ConsoleDiscovery.kt", "NetworkUtils.kt", "RemotePlayNative.kt",
                "consoleRecords.ts", "connect.tsx", "TvDiscoveryCore.kt", "TvPairingSession.kt",
                "TvServerProvider.tsx", "TvServerPanel.tsx", "ServerController.kt", "TvDiscovery.kt",
                "SubtitleServerCore.kt", "SubtitleServerService.kt",
                "ScreenOnPolicy.kt", "TranslationArchive.kt", "SubtitleTracker.kt",
            })
            self.assertNotIn("billing", path.lower())


        # Changes above the HTTP layer must not change provider selection or cloud spending.
        for file, marker, tail in (("GoogleCloudTranslation.kt", "  private fun send(", None),
                                   ("TranslationProvider.kt", "internal enum class EngineId", "internal data class TranslationRequest")):
            path = next((ROOT / "frontend/modules/ps5-translator/android/src").rglob(file))
            baseline = subprocess.check_output(["git", "show", "06570421:" + str(path.relative_to(ROOT))], cwd=ROOT, text=True)
            def section(text):
                part = text[text.index(marker):]
                return part[:part.index(tail)] if tail else part
            expected = section(baseline)
            if file == "GoogleCloudTranslation.kt":
                expected = with_http_observer(expected)
            self.assertEqual(expected, section(path.read_text()))


    def test_v423_only_extends_tv_management_and_phone_overlays(self) -> None:
        # Keep the complete pre-management freeze above. From 4.2.2 onward
        # verify the newly authorised TV edits separately from PS5/engine code.
        paths = subprocess.check_output(
            ["git", "diff", "--name-only", "14ab5b0"], cwd=ROOT, text=True
        ).splitlines()
        for path in paths:
            if Path(path).name == "GoogleCloudTranslation.kt":
                base = subprocess.check_output(["git", "show", "14ab5b0:" + path], cwd=ROOT, text=True)
                expected = with_http_observer(base)
                self.assertEqual(expected, (ROOT/path).read_text())
                continue
            self.assertNotIn(Path(path).name, {
                "ConsoleDdp.java", "ConsoleDiscovery.kt", "NetworkUtils.kt", "RemotePlayNative.kt",
                "consoleRecords.ts", "TvPairingSession.kt", "TvServerProvider.tsx", "SubtitleServerService.kt",
                "ScreenOnPolicy.kt", "TranslationArchive.kt", "SubtitleTracker.kt",
                "TranslationProvider.kt", "GoogleCloudTranslation.kt",
            })
            self.assertNotIn("billing", path.lower())
        def before(path):
            return subprocess.check_output(["git", "show", "14ab5b0:" + str(path.relative_to(ROOT))], cwd=ROOT, text=True).rstrip()
        connect = ROOT / "frontend/app/(tabs)/connect.tsx"
        # PS5 UI and registration stop before the TV address section.
        self.assertEqual(before(connect).split("  const tvAddress =")[0],
                         connect.read_text().split("  useEffect(() => {\n    if (!settings.manualTv)")[0])
        native = ROOT / "frontend/modules/ps5-translator/android/src"
        discovery = next(native.rglob("TvDiscoveryCore.kt"))
        self.assertEqual(before(discovery).split('            "discover" -> {')[1],
                         discovery.read_text().rstrip().split('            "discover" -> {')[1])
        server = next(native.rglob("SubtitleServerCore.kt"))
        def admission(body):
            return body.split("    override fun onOpen(")[1].split("    override fun onClose(")[0].replace("; phoneLeaseClients.remove(it)", "")
        self.assertEqual(admission(before(server)), admission(server.read_text()))
        controller = next(native.rglob("ServerController.kt"))
        self.assertEqual(before(controller).split("  internal fun startDiscovery")[1],
                         controller.read_text().rstrip().split("  internal fun startDiscovery")[1])
        tv = next(native.rglob("TvDiscovery.kt"))
        self.assertEqual(before(tv).split("  private fun encryptionKey")[1],
                         tv.read_text().rstrip().split("  private fun encryptionKey")[1])
        panel = ROOT / "frontend/src/components/TvServerPanel.tsx"
        self.assertEqual(before(panel).split("          {discovery.waiting.map")[1],
                         panel.read_text().rstrip().split("          {discovery.waiting.map")[1])


if __name__ == "__main__":
    unittest.main(verbosity=2)
