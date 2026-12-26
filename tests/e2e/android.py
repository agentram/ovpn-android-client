"""Drive the real Android app on a disposable, rootable API 36 emulator."""
import json
from pathlib import Path
import os
import re
import shlex
import subprocess
import time
from urllib.parse import quote
import uuid
import xml.etree.ElementTree as ET

from run import ROOT, PRIVATE, background, check, command, port, until

NAMESPACE = "io.github.agentram.xraykeeper.tunnel"
PACKAGE = NAMESPACE + ".dev"
ACTIVITY = f"{PACKAGE}/{NAMESPACE}.MainActivity"
TILE = f"{PACKAGE}/{NAMESPACE}.TunnelTile"
# The system share sheet, by the window that has focus.
SHARE_SHEET = re.compile(r"ChooserActivity|ResolverActivity")
# A slow emulator can put "System UI isn't responding" over the app.
NOT_RESPONDING = re.compile(r"^(.+) isn.t responding$")


class Emulator:
    def __init__(self):
        self.serial = os.environ.get("XRAYKEEPER_E2E_ANDROID_SERIAL", "")
        check(re.fullmatch(r"emulator-\d+", self.serial), "Set XRAYKEEPER_E2E_ANDROID_SERIAL to the disposable emulator")
        self.adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
        self.run("wait-for-device", timeout=120)
        until(lambda: self.shell("getprop", "sys.boot_completed").strip() == "1", "Android boot", 150)
        check(self.shell("getprop", "ro.kernel.qemu").strip() == "1", "Physical devices cannot run this suite")
        check(self.shell("getprop", "ro.build.version.sdk").strip() == "36", "Use a rootable Android 36 image")

    def run(self, *args, timeout=40, capture=True):
        try:
            result = subprocess.run((self.adb, "-s", self.serial, *args),
                                    capture_output=capture, text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise AssertionError(f"ADB {args[0]} timed out") from None
        # Only the test client writes such a line; other output can hold private values.
        reason = re.search(r"^failed: [a-z ]+$", result.stdout or "", re.M)
        check(result.returncode == 0,
              f"ADB {args[0]} failed with exit code {result.returncode}{', ' + reason[0] if reason else ''}")
        return result.stdout or ""

    def shell(self, *args, timeout=25):
        return self.run("shell", shlex.join(map(str, args)), timeout=timeout)

    def root(self, attempts=5):
        # adbd restarts as root and drops the connection, so `adb root` can exit
        # with an error although the restart succeeds. Trust only `id -u`.
        error = ""
        for _ in range(attempts):
            try:
                result = subprocess.run((self.adb, "-s", self.serial, "root"),
                                        capture_output=True, text=True, timeout=40)
                error = (result.stderr or result.stdout).strip()
                subprocess.run((self.adb, "-s", self.serial, "wait-for-device"),
                               capture_output=True, timeout=60)
                if self.shell("id", "-u").strip() == "0":
                    return
            except (AssertionError, subprocess.TimeoutExpired) as failure:
                error = str(failure)
            time.sleep(2)
        raise AssertionError(f"The emulator image must support adb root: {error[-200:]}")

    def trust(self, root):
        self.root()
        cert_hash = command("openssl", "x509", "-subject_hash_old", "-in", root,
                            "-noout", text=True, capture_output=True).stdout.strip()
        target = self.shell("mktemp", "-d", "/data/local/tmp/xraykeeper-e2e-certs.XXXXXX").strip()
        check(re.fullmatch(r"/data/local/tmp/xraykeeper-e2e-certs\.[A-Za-z0-9]+", target), "Cannot create emulator trust directory")
        ca_path = "/apex/com.android.conscrypt/cacerts"
        self.shell("sh", "-c", f"cp {ca_path}/* {target}/")
        self.run("push", root, f"{target}/{cert_hash}.0")
        self.shell("sh", "-c", f"chmod 755 {target} && chmod 644 {target}/* && chcon u:object_r:system_file:s0 {target} {target}/*")
        zygotes = self.shell("sh", "-c", "pidof zygote zygote64 || true").split()
        check(zygotes and all(pid.isdecimal() for pid in zygotes), "Cannot find the Android zygote mount namespace")
        for pid in zygotes:
            for path in (ca_path, "/system/etc/security/cacerts"):
                self.shell("nsenter", f"--mount=/proc/{pid}/ns/mnt", "--", "mount", "--bind", target, path)

    def screen(self):
        # Dump and read a file: exec-out's /dev/tty behavior differs by image.
        remote = "/data/local/tmp/xraykeeper-e2e-window.xml"
        try:
            self.shell("uiautomator", "dump", remote, timeout=15)
            data = self.shell("cat", remote)
            return list(ET.fromstring(data).iter("node"))
        except (ET.ParseError, AssertionError, subprocess.TimeoutExpired):
            return []

    def match(self, label, *, enabled=False):
        nodes = self.screen()
        for node in nodes:
            attrs = node.attrib
            if enabled and attrs.get("enabled") != "true":
                continue
            if (label in attrs.get("text", "").splitlines() or
                    label in (attrs.get("content-desc"), attrs.get("resource-id"))):
                return attrs
        self.wait_for_system(nodes)
        return None

    def wait_for_system(self, nodes):
        """Answer Wait when another app is not responding; fail when XrayKeeper Tunnel is."""
        for node in nodes:
            name = NOT_RESPONDING.match(node.get("text", ""))
            if not name:
                continue
            check(name.group(1) != "XrayKeeper Tunnel", "XrayKeeper Tunnel is not responding")
            wait = next((other for other in nodes if other.get("text") == "Wait"), None)
            if wait is not None:
                self.tap_node(wait.attrib)
            return

    def find(self, label, timeout=30, *, enabled=False):
        return until(lambda: self.match(label, enabled=enabled), f"Android shows {label!r}", timeout)

    def tap(self, label, timeout=30):
        self.tap_node(self.find(label, timeout))

    def swipe(self, down):
        """Scroll the page by part of a screen; sizes differ between emulators."""
        width, height = map(int, re.findall(r"(\d+)x(\d+)", self.shell("wm", "size"))[-1])
        start, end = (0.75, 0.35) if down else (0.35, 0.75)
        self.shell("input", "swipe", width // 2, int(height * start), width // 2, int(height * end), 400)

    def reveal(self, label, timeout=60):
        """Scroll down, then back up, until a control is on screen, as a user would."""
        end = time.monotonic() + timeout
        down, previous = True, None
        while True:
            elements = self.screen()
            nodes = [node.attrib for node in elements]
            for attrs in nodes:
                box = [int(n) for n in re.findall(r"\d+", attrs.get("bounds", ""))]
                if (len(box) == 4 and box[2] > box[0] and box[3] > box[1] and
                        (label in attrs.get("text", "").splitlines() or
                         label in (attrs.get("content-desc"), attrs.get("resource-id")))):
                    return attrs
            check(time.monotonic() < end, f"Timed out: scrolling to {label!r}")
            self.wait_for_system(elements)
            layout = [(attrs.get("text"), attrs.get("bounds")) for attrs in nodes]
            if nodes and layout == previous:
                down = not down
            previous = layout
            self.swipe(down)

    def top(self):
        """Return to the top of the page, where the status and the VPN action are."""
        previous = None
        for _ in range(8):
            layout = [(node.get("text"), node.get("bounds")) for node in self.screen()]
            if layout and layout == previous:
                return
            previous = layout
            self.swipe(down=False)

    def focused_window(self):
        for line in self.shell("dumpsys", "window").splitlines():
            if "mCurrentFocus=" in line:
                return line.strip()
        return ""

    def leave_share_sheet(self, label, timeout=30):
        """Close the share sheet with Back and return the app's label once shown.

        A Back sent while the sheet is still opening can be lost, so wait for
        the sheet to take focus, and press Back again only while it keeps it:
        a Back that reaches the app would close the app's own dialog.
        """
        until(lambda: SHARE_SHEET.search(self.focused_window()), "Android share sheet has focus", timeout)

        def closed():
            if SHARE_SHEET.search(self.focused_window()):
                self.shell("input", "keyevent", "KEYCODE_BACK")
                time.sleep(0.5)
                return None
            return self.match(label)
        return until(closed, f"Share sheet closed and Android shows {label!r}", timeout)

    def describe(self):
        """Labels on screen, to explain a failed journey without a screenshot."""
        labels = [node.get("text") or node.get("content-desc") or "" for node in self.screen()]
        return ["<private>" if PRIVATE.search(label) else label for label in labels if label]

    def tap_scrolled(self, label):
        self.tap_node(self.reveal(label))

    def tap_node(self, node):
        box = [int(n) for n in re.findall(r"\d+", node["bounds"])]
        check(len(box) == 4 and box[2] > box[0] and box[3] > box[1], "Android control has no visible bounds")
        self.shell("input", "tap", (box[0] + box[2]) // 2, (box[1] + box[3]) // 2)

    def button_bounds(self, label):
        self.top()
        node = self.find(label)
        if node.get("clickable") == "true":
            return node["bounds"]
        left, top, right, bottom = map(int, re.findall(r"\d+", node["bounds"]))
        controls = {}
        for element in self.screen():
            if element.get("clickable") != "true":
                continue
            bounds = element.get("bounds", "")
            a, b, c, d = map(int, re.findall(r"\d+", bounds))
            if a <= left <= right <= c and b <= top <= bottom <= d:
                controls[bounds] = (c - a) * (d - b)
        check(bool(controls), "The action label has no clickable parent")
        return min(controls, key=controls.get)

    def capture(self, name):
        directory = os.environ.get("XRAYKEEPER_E2E_SCREENSHOTS")
        if directory:
            path = Path(directory)
            path.mkdir(exist_ok=True, parents=True)
            with (path / f"android-{name}.png").open("wb") as screenshot:
                subprocess.run((self.adb, "-s", self.serial, "exec-out", "screencap", "-p"),
                               stdout=screenshot, check=True, timeout=15)

    def launch(self):
        self.shell("am", "start", "-n", ACTIVITY)

    def enter(self, code):
        self.tap("Enter code")
        self.tap("Code or link")
        self.shell("input", "text", code)
        self.tap_node(self.find("Continue", enabled=True))

    def vpn(self):
        for line in self.shell("dumpsys", "connectivity").splitlines():
            if f"VPN:{PACKAGE}" in line and "NetworkAgentInfo" in line:
                network = re.search(r"network\{(\d+)\}", line)
                if network:
                    return network.group(1)
        return None

    def select(self, profile, plain=False):
        """Profiles are chips on Home: one tap selects, and switches a running VPN."""
        self.tap_scrolled("chip:" + profile)
        if plain and self.vpn():
            # A running VPN asks before it switches to an unencrypted profile.
            self.find("This profile is not encrypted: your provider and network can see which sites you open. Switch anyway?")
            self.tap("Change profile")
        # Compose reports a selected radio button as checked.
        until(lambda: self.reveal("chip:" + profile).get("checked") == "true", f"Chip {profile} is selected")
        if self.vpn():
            self.capture("profile-switch")
        self.top()

    def install_egress_probe(self, directory):
        abi = self.shell("getprop", "ro.product.cpu.abi").strip()
        arch = {"x86_64": "amd64", "arm64-v8a": "arm64"}.get(abi)
        check(arch is not None, "Unsupported emulator architecture")
        probe = directory / "egressprobe"
        command("go", "build", "-trimpath", "-o", probe, "./tests/e2e/egressprobe",
                env={**os.environ, "GOOS": "linux", "GOARCH": arch, "CGO_ENABLED": "0"}, timeout=120)
        self.run("push", probe, "/data/local/tmp/xraykeeper-egress")
        self.run("push", directory / "root.pem", "/data/local/tmp/xraykeeper-egress-ca.pem")
        self.shell("chmod", "755", "/data/local/tmp/xraykeeper-egress")
        # The probe also runs as another app, and `push` keeps the private mode of the file.
        self.shell("chmod", "644", "/data/local/tmp/xraykeeper-egress-ca.pem")

    def egress(self, address, user="shell"):
        """What the website sees. Android routes by user ID, so an app is tested by running the client as its user."""
        return self.shell("su", user, "/data/local/tmp/xraykeeper-egress", address).strip()

    def reaches(self, address, user):
        try:
            return self.egress(address, user)
        except AssertionError:
            return ""

    def browser(self):
        """The package and the user ID of the app that opens websites."""
        found = self.shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.VIEW",
                           "-c", "android.intent.category.BROWSABLE", "-d", "https://www.gstatic.com/").split()
        package = found[-1].split("/")[0] if found else ""
        user = re.search(rf"^package:{re.escape(package)} uid:(\d+)$", self.shell("pm", "list", "packages", "-U"), re.M)
        check(package and user, "The emulator has no browser to take out of the VPN")
        return package, user.group(1)

    def home(self):
        """Leave the app and wait until it is really behind: a tap sent earlier could still reach it in front."""
        self.shell("input", "keyevent", "KEYCODE_HOME")

        def left():
            window = self.focused_window()
            return window and "=null" not in window and PACKAGE not in window
        until(left, "Android shows its home screen")

    def open_tile(self, text):
        """Open Quick Settings and return the tile when it shows [text]. A notification with the same text does not count."""
        def shown():
            tiles = []
            for node in self.screen():
                words = {word for part in node.iter("node") for word in (part.get("text"), part.get("content-desc")) if word}
                if node.get("clickable") == "true" and any(re.match(r"XrayKeeper(?! Tunnel)", word) for word in words):
                    tiles.append((sorted(words), node.attrib))
            # The panel around the tile can be clickable too, so take the smallest match.
            seen[:], attrs = min(tiles, key=lambda tile: len(tile[0]), default=([], None))
            return attrs if any(text in word for word in seen) else None

        seen = []
        self.shell("cmd", "statusbar", "expand-settings")
        time.sleep(1)
        try:
            return until(shown, f"The tile shows {text!r}", 30)
        except AssertionError as failure:
            raise AssertionError(f"{failure}; the tile has {seen}") from None

    def close_panel(self):
        self.shell("cmd", "statusbar", "collapse")
        time.sleep(1)

    def tile_shows(self, text):
        self.open_tile(text)
        self.capture("tile")
        self.close_panel()

    def tap_tile(self, text):
        """Tap the tile in the open panel, as a person does. Android connects to a tile only while the panel is
        open, so `cmd statusbar click-tile` with a closed panel can be lost."""
        self.tap_node(self.open_tile(text))

    def save_failure(self):
        """Keep the picture and the controls of a failed journey next to the other screenshots, without private values."""
        directory = os.environ.get("XRAYKEEPER_E2E_SCREENSHOTS")
        if not directory:
            return
        try:
            print(f"Window at failure: {self.focused_window()}", flush=True)
            nodes = next((found for found in (self.screen() for _ in range(3)) if found), [])
            private = False
            for node in nodes:
                for key, value in node.attrib.items():
                    if PRIVATE.search(value):
                        node.set(key, "<private>")
                        private = True
            Path(directory).mkdir(exist_ok=True, parents=True)
            if nodes:
                ET.ElementTree(nodes[0]).write(Path(directory) / "android-failure.xml", encoding="utf-8")
            # A picture cannot be cleaned, so there is none when a private value is, or can be, on screen.
            if nodes and not private:
                self.capture("failure")
            else:
                print("No picture of the failure: private values are on screen or it cannot be read", flush=True)
        except Exception as error:  # The journey's own error is the one to report.
            print(f"The failure could not be saved: {type(error).__name__}", flush=True)

    def check_browser(self):
        self.shell("am", "start", "-a", "android.intent.action.VIEW",
                   "-d", "https://www.gstatic.com/xraykeeper-egress-test?browser=1")
        self.find("Website opened through XrayKeeper Tunnel")
        self.find("Source address: ::1")
        self.launch()
        print("PASS Android browser opened the test website from the tunnel egress", flush=True)


def build_android():
    android_dir = ROOT / "apps/android"
    command(android_dir / "build-core.sh", timeout=360)
    subprocess.run(("./gradlew", "--no-daemon", ":app:testDebugUnitTest", ":app:assembleDebug"),
                   cwd=android_dir, check=True, timeout=360)
    apk = android_dir / "app/build/outputs/apk/debug/app-debug.apk"
    command(android_dir / "check-alignment.sh", apk, timeout=45)
    return apk


def android(lab):
    apk_env = os.environ.get("XRAYKEEPER_E2E_ANDROID_APK")
    apk = Path(apk_env).resolve() if apk_env else build_android()
    check(apk.is_file(), "The Android test APK has not been built")
    emulator = Emulator()
    directory = lab.directory / "android"
    directory.mkdir(mode=0o700)
    (directory / "bundles").mkdir(mode=0o700)
    (directory / "invites").mkdir(mode=0o700)
    with background(lab.fixture, "android", directory) as fixture:
        ready = directory / "ready"
        def available():
            check(fixture.poll() is None, "Android Xray fixture exited")
            return ready.exists() and ready.stat().st_size > 0
        until(available, "local Xray TLS and REALITY listeners")
        emulator.trust(directory / "root.pem")
        emulator.install_egress_probe(directory)
        emulator.shell("settings", "put", "global", "private_dns_mode", "off")
        emulator.shell("svc", "power", "stayon", "true")
        emulator.shell("input", "keyevent", "KEYCODE_WAKEUP")
        emulator.shell("wm", "dismiss-keyguard")
        listen_port = port()
        origin = f"https://127.0.0.1:{listen_port}"
        emulator.run("reverse", f"tcp:{listen_port}", f"tcp:{listen_port}")
        try:
            with lab.delivery(directory, listen_port, tls=True):
                bundle_id = ready.read_text()
                invite = ("subscription", "invite", "--bundle-dir", directory / "bundles", "--invite-dir",
                          directory / "invites", "--id", bundle_id, "--base-url", origin)
                code = lab.cli(*invite).strip()
                qr = directory / "setup.png"
                lab.cli(*invite, "--out", qr)
                if emulator.shell("pm", "list", "packages", PACKAGE).strip() == "package:" + PACKAGE:
                    emulator.run("uninstall", PACKAGE)
                emulator.run("install", "-g", apk)
                emulator.shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
                emulator.launch()
                tile_without_access(emulator)
                access_link(emulator, origin)
                onboarding(emulator, code)
                tunnels(emulator, directory)
                replay_and_qr(emulator, code, qr)
                saved_fixture = json.loads((directory / "bundles" / f"{bundle_id}.json").read_text())
                lab.cli("subscription", "revoke", "--bundle-dir", directory / "bundles", "--id", bundle_id)
                emulator.tap("Settings")
                emulator.tap("Manage access")
                emulator.tap_scrolled("Update list")
                emulator.reveal("The list is unavailable. Your saved profiles are still here.")
                # Reload persisted access and verify it where the user connects,
                # independently of scrolling on the access management screen.
                emulator.shell("am", "force-stop", PACKAGE)
                emulator.launch()
                emulator.find("Primary")
                emulator.tap_scrolled("Change profile")
                emulator.reveal("Backup")
                print("PASS revoked subscription keeps the last usable profile snapshot", flush=True)
                help_text = subprocess.run((lab.worker, "subscription", "list", "--help"),
                                           capture_output=True, text=True).stdout
                if "Show managed subscriptions" in help_text:
                    managed_subscription(lab, emulator, directory, origin, saved_fixture)
        except Exception:
            print(f"Screen at failure: {emulator.describe()}", flush=True)
            emulator.save_failure()
            raise
        finally:
            emulator.shell("am", "force-stop", PACKAGE)
            emulator.run("reverse", "--remove", f"tcp:{listen_port}")


def vpn_has_ipv6(emulator):
    return "fd6d:9b2a:4f00::1" in emulator.shell("ip", "-6", "addr", "show")


def ip_mode(emulator, label, ipv6):
    """Changing the IP mode while connected reconnects with the new routes."""
    emulator.tap("Settings")
    emulator.tap_scrolled(label)
    emulator.capture("settings")
    emulator.tap("Back")
    until(lambda: vpn_has_ipv6(emulator) == ipv6, f"VPN interface applies {label} without a manual reconnect")
    emulator.find("VPN is on", 40)
    check(emulator.vpn() is not None, f"Changing to {label} turned the VPN off")
    print(f"PASS {label} applies while connected", flush=True)


def access_link(emulator, origin):
    """The button of the access page: the app names the server and adds nothing by itself."""
    def follow(url, *flags):
        emulator.shell("am", "start", *flags, "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE",
                       "-d", "xraykeeper://add?url=" + quote(url, safe=""), "-p", PACKAGE)

    def shows(text):
        return any(text in node.get("text", "") for node in emulator.screen())

    emulator.find("Add subscription")
    # The link also starts the app: the message must outlive the loading of saved access.
    emulator.shell("am", "force-stop", PACKAGE)
    follow("http://127.0.0.1/sub/fixture")
    emulator.find("Check the access link and try again.")
    emulator.shell("am", "force-stop", PACKAGE)
    follow(origin + "/sub/fixture")
    emulator.find("Add this access?")
    follow("https://other.example.test/sub/fixture")
    time.sleep(2)
    check(not shows("other.example.test"), "A second link replaced the one on screen")
    emulator.find(origin.removeprefix("https://"))
    emulator.capture("access-link")
    # Android keeps the intent that starts a task. The link is secret and must not be in it.
    recents = emulator.shell("dumpsys", "activity", "recents")
    check(PACKAGE in recents, "The app is not in recents, so the check of the link proves nothing")
    check("xraykeeper:" not in recents and "LinkActivity" not in recents, "Recents keep the access link")
    emulator.tap("Cancel")
    emulator.find("Add subscription")
    # FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY: what Android adds when the app is opened from recents.
    emulator.shell("am", "force-stop", PACKAGE)
    follow(origin + "/sub/fixture", "-f", "0x00100000")
    emulator.find("Add subscription")
    check(not shows("Add this access?"), "Reopening from recents offered the old link again")
    follow(origin + "/sub/fixture")
    emulator.tap("Continue")
    # The server does not know this address, so the request was made only now.
    emulator.find("The list is unavailable. Your saved profiles are still here.")
    print("PASS access link names its server and waits for a confirmation", flush=True)


def apps_without_vpn(emulator, direct, via_tunnel):
    """A chosen app reaches the internet directly after a reconnect, and all others stay in the VPN."""
    package, user = emulator.browser()
    labels = set()

    def switch(on):
        emulator.tap("Settings")
        emulator.tap_scrolled("Choose apps")
        emulator.tap("Search apps")
        emulator.shell("input", "text", package)
        row = emulator.find("app:" + package)
        check(row.get("checked") == ("false" if on else "true"), "The list shows a wrong state of the app")
        for node in emulator.screen():
            if node.get("resource-id") == "app:" + package:
                labels.update(part.get("text") for part in node.iter("node") if part.get("text"))
        emulator.tap_node(row)
        until(lambda: emulator.find("app:" + package).get("checked") == ("true" if on else "false"), "The app is switched")
        emulator.find("The VPN still uses the old list of apps. Reconnect to apply your change.")

    def leave(count):
        emulator.tap("Back")
        emulator.reveal(count)
        emulator.tap("Back")
        emulator.find("VPN is on", 60)

    # Android closes the network for an app that is not in use, with or without a VPN, and nobody uses this one now.
    state = emulator.shell("sh", "-c", f"cmd connectivity get-background-networking-enabled-for-uid {user} || true").strip()
    print("Network of the unused app:", state[-80:], flush=True)
    emulator.shell("cmd", "deviceidle", "whitelist", "+" + package)
    check(emulator.egress(via_tunnel, user) == "::1", "The app did not use the VPN before the change")
    switch(True)
    emulator.capture("apps-without-vpn")
    check(emulator.egress(via_tunnel, user) == "::1", "The change was applied without a reconnect")
    emulator.tap("Reconnect")
    until(lambda: emulator.reaches(direct, user) == "127.0.0.1", "The chosen app goes directly", 60)
    leave("Apps chosen: 1")

    def only_the_chosen_app_is_direct():
        check(emulator.reaches(direct, user) == "127.0.0.1", "The chosen app does not go directly")
        check(emulator.reaches(via_tunnel, user) == "", "The chosen app still uses the VPN")
        check(emulator.egress(via_tunnel) == "::1", "Another app left the VPN")

    only_the_chosen_app_is_direct()
    emulator.shell("am", "force-stop", PACKAGE)
    until(lambda: emulator.vpn() is None, "Stopping the app ends the VPN")
    emulator.launch()
    # The permission is there, so one tap connects without the explanation.
    emulator.tap("Connect")
    emulator.find("VPN is on", 60)
    only_the_chosen_app_is_direct()
    print("PASS the choice of apps survives a stop of the app", flush=True)

    def check_report(report):
        check(json.loads(report).get("tunnel", {}).get("excludedApps") == 1, "The report lacks the number of chosen apps")
        check(labels, "The list shows no name of the app")
        check(not any(name in report for name in {package, *labels}), "The report names a chosen app")

    emulator.tap_scrolled("Something not working?")
    emulator.tap("Share report")
    folder = "cache/connection-reports"
    files = until(lambda: report_files(emulator, folder), "Exported JSON report")
    check_report(emulator.shell("run-as", PACKAGE, "cat", f"{folder}/{files[0]}"))
    emulator.tap_node(emulator.leave_share_sheet("Close"))
    emulator.shell("run-as", PACKAGE, "rm", "-r", folder)
    check_report(collect_report(emulator))
    emulator.top()

    switch(False)
    check(emulator.reaches(via_tunnel, user) == "", "The change was applied without a reconnect")
    emulator.tap("Reconnect")
    until(lambda: emulator.reaches(via_tunnel, user) == "::1", "The app is back in the VPN", 60)
    leave("No apps chosen.")
    print("PASS a chosen app goes directly after a reconnect, the others stay in the VPN", flush=True)


def tile_without_access(emulator):
    emulator.find("Add subscription")
    emulator.shell("cmd", "statusbar", "add-tile", TILE)
    emulator.home()
    emulator.tap_tile("Open the app")
    emulator.find("Add subscription")
    print("PASS the tile opens the app when no access is saved", flush=True)


def tile(emulator):
    """The tile turns the VPN on and off. On a locked phone only turning it off needs the PIN."""
    pin = "1357"

    def lock():
        emulator.shell("input", "keyevent", "KEYCODE_SLEEP")
        time.sleep(2)
        emulator.shell("input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(1)

    emulator.home()
    emulator.tap_tile("VPN is off")
    until(emulator.vpn, "The tile turns the VPN on", 40)
    emulator.tile_shows("VPN is on")
    emulator.tap_tile("VPN is on")
    until(lambda: emulator.vpn() is None, "The tile turns the VPN off")
    emulator.tile_shows("VPN is off")
    emulator.shell("locksettings", "set-pin", pin)
    try:
        lock()
        emulator.tap_tile("VPN is off")
        until(emulator.vpn, "The tile turns the VPN on from the lock screen", 40)
        emulator.tap_tile("VPN is on")
        time.sleep(3)
        check(emulator.vpn() is not None, "A locked phone turned the VPN off without the PIN")
        emulator.shell("input", "text", pin)
        emulator.shell("input", "keyevent", "KEYCODE_ENTER")
        until(lambda: emulator.vpn() is None, "The VPN turns off after the PIN")
    finally:
        emulator.shell("locksettings", "clear", "--old", pin)
        emulator.shell("input", "keyevent", "KEYCODE_WAKEUP")
        emulator.shell("wm", "dismiss-keyguard")
        emulator.close_panel()
    emulator.launch()
    emulator.find("VPN is off")
    print("PASS the tile turns the VPN on and off and keeps it on without the PIN", flush=True)


def best_connection(emulator, directory):
    """The check runs beside the VPN or without it, and only a tap changes the connection."""
    def search():
        emulator.tap_scrolled("Find the best connection")
        emulator.find("Tap a connection to use it.", 90)
        emulator.reveal("Does not work")
        check(emulator.match("Connection 4") is None, "The unencrypted connection was listed while others work")
        emulator.top()

    before = emulator.vpn()
    check(before is not None, "The first check needs a VPN that is on")
    search()
    check(emulator.vpn() == before, "The check replaced the VPN")
    emulator.tap("Back")
    emulator.find("VPN is on")
    emulator.tap_scrolled("Find the best connection")
    emulator.shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(1)
    emulator.launch()
    emulator.find("Check again")
    emulator.tap("Back")
    emulator.tap("Disconnect")
    emulator.find("VPN is off")
    until(lambda: emulator.vpn() is None, "VPN network is removed after Disconnect")
    hits = (directory / "probe-hit").stat().st_size
    search()
    emulator.capture("best-connection")
    check(emulator.vpn() is None, "The check turned the VPN on")
    check((directory / "probe-hit").stat().st_size > hits, "The check did not reach the test page through a server")
    emulator.tap_scrolled("best:1")
    emulator.find("VPN is on", 60)
    print("PASS the best connection is found with the VPN on and off and used after a tap", flush=True)


def onboarding(emulator, code):
    emulator.find("Add subscription")
    emulator.capture("activation")
    emulator.enter("OT1:invalid")
    emulator.find("This code is incomplete or invalid. Check it and try again.")
    emulator.tap("Cancel")
    emulator.enter(code)
    emulator.find("Primary")
    emulator.capture("home")
    emulator.home()
    emulator.tap_tile("VPN is off")
    # The tile cannot show the prompt of Android, so the app explains it first.
    emulator.find("Allow VPN on this phone")
    check(emulator.vpn() is None, "The tile connected without the VPN permission")
    emulator.tap("Cancel")
    emulator.tap("Connect")
    emulator.find("Allow VPN on this phone")
    emulator.tap("Continue")
    emulator.tap("android:id/button2")
    emulator.find("Allow the VPN connection in the Android prompt.")
    check(emulator.vpn() is None, "Denying VPN permission created a tunnel")
    print("PASS first access and denied system VPN permission", flush=True)


def tunnels(emulator, directory):
    hits = directory / "probe-hit"
    direct = "10.0.2.2:" + (directory / "direct-https").read_text()
    via_tunnel = "192.0.2.88:443"
    baseline = emulator.egress(direct)
    check(baseline == "127.0.0.1", "The test website did not see the direct IPv4 path")
    emulator.tap("Connect")
    emulator.tap("android:id/button1")
    emulator.find("VPN is on", 60)
    action_bounds = emulator.button_bounds("Disconnect")
    first = until(emulator.vpn, "the real Android VPN network")
    check(hits.stat().st_size > 0, "Connected without reaching the private HTTPS responder through TUN")
    check(emulator.egress(via_tunnel) == "::1", "External HTTPS client did not use REALITY egress")
    emulator.capture("connected")
    if os.environ.get("XRAYKEEPER_E2E_ANDROID_BROWSER") == "1":
        emulator.check_browser()
    ip_mode(emulator, "IPv4 compatibility", ipv6=False)
    ip_mode(emulator, "IPv4 and IPv6", ipv6=True)
    check(emulator.egress(via_tunnel) == "::1", "External HTTPS client did not use REALITY egress after IP mode changes")
    apps_without_vpn(emulator, direct, via_tunnel)
    first = emulator.vpn()

    before = hits.stat().st_size
    emulator.select("Backup")
    emulator.find("Backup")
    emulator.find("VPN is on", 60)
    check(hits.stat().st_size > before, "TLS profile did not reach the private HTTPS responder")
    check(emulator.vpn() == first, "Switching REALITY to TLS replaced the Android VPN network")
    check(emulator.egress(via_tunnel) == "::1", "External HTTPS client did not use TLS egress")

    for profile in ("Fallback", "Encrypted fallback"):
        before = hits.stat().st_size
        emulator.select(profile, plain=profile == "Fallback")
        emulator.find("VPN is on", 60)
        check(hits.stat().st_size > before, f"{profile} did not reach the private HTTPS responder")
        check(emulator.vpn() == first, f"Switching to {profile} replaced the Android VPN network")
        check(emulator.egress(via_tunnel) == "::1", f"External HTTPS client did not use {profile} egress")

    diagnostic_report(emulator)

    emulator.select("Refused")
    emulator.find("Refused")
    switched = time.monotonic()
    emulator.find("Connected to the server, but sites do not open through it. Try another profile.", 40)
    check(time.monotonic() - switched < 35, "A failed profile did not settle within the connect budget")
    until(lambda: emulator.vpn() is None, "A failed profile switch turns the VPN off")
    check(emulator.egress(direct) == baseline, "The regular internet did not return after a failed profile")
    check(emulator.button_bounds("Connect") == action_bounds, "The VPN action moved after the connect failed")
    emulator.reveal("Try Encrypted fallback")
    emulator.capture("connection-error")
    emulator.tap_scrolled("Something not working?")
    emulator.tap("Share report")
    folder = "cache/connection-reports"
    # A closed share sheet can still be listed by dumpsys, so wait for the file itself.
    files = until(lambda: report_files(emulator, folder), "Exported JSON report")
    check(len(files) == 1 and re.fullmatch(r"xraykeeper-tunnel-[A-Za-z0-9-]+\.json", files[0]),
          "Expected one exported JSON report")
    report = emulator.shell("run-as", PACKAGE, "cat", f"{folder}/{files[0]}")
    decoded = json.loads(report)
    check(decoded.get("schemaVersion") == 2 and decoded.get("app", {}).get("engineVersion") and
          decoded.get("device", {}).get("androidApi") == 36 and decoded.get("connection", {}).get("events"),
          "Report lacks connection context")
    check(decoded.get("tunnel", {}).get("issue") == "probe_failed", "Report lacks the failed check")
    check(not PRIVATE.search(report) and not re.search(r'https?://|mobile\.fixture\.test', report),
          "Report leaked credentials or profile addresses")
    emulator.tap_node(emulator.leave_share_sheet("Close"))
    emulator.tap_scrolled("Try Encrypted fallback")
    emulator.top()
    emulator.find("VPN is on", 40)
    check(emulator.vpn() is not None, "Try another profile did not connect")
    best_connection(emulator, directory)
    emulator.tap("Disconnect")
    emulator.find("VPN is off")
    check(emulator.button_bounds("Connect") == action_bounds, "Disconnecting moved or resized the VPN action")
    until(lambda: emulator.vpn() is None, "VPN network is removed after Disconnect")
    check(emulator.egress(direct) == baseline, "Disconnect did not restore direct egress")
    print("PASS independent HTTPS client egress changes through REALITY/TLS and restores on disconnect", flush=True)
    print("PASS private HTTPS through REALITY and TLS, stable TUN, invalid identity and safe report", flush=True)
    tile(emulator)


def report_files(emulator, folder):
    try:
        return emulator.shell("run-as", PACKAGE, "ls", folder).splitlines()
    except AssertionError:
        return []


def collect_report(emulator, visit=lambda: None):
    """Collect and share the one-minute report; [visit] runs during the recording. Returns the text of the file."""
    emulator.tap_scrolled("Something not working?")
    emulator.tap("Collect diagnostic report")
    emulator.find("Finish now", 60)
    visit()
    emulator.tap("Finish now")
    emulator.tap("Share diagnostic report", 60)
    until(lambda: "ChooserActivity" in emulator.shell("dumpsys", "activity", "activities"),
          "Android share sheet")
    folder = "cache/connection-reports"
    files = until(lambda: report_files(emulator, folder), "Exported diagnostic report")
    check(len(files) == 1 and re.fullmatch(r"xraykeeper-tunnel-[A-Za-z0-9-]+\.json", files[0]),
          "Expected one exported diagnostic report")
    report = emulator.shell("run-as", PACKAGE, "cat", f"{folder}/{files[0]}")
    emulator.tap_node(emulator.leave_share_sheet("Close"))
    emulator.shell("run-as", PACKAGE, "rm", "-r", folder)
    return report


def diagnostic_report(emulator):
    """Collect the one-button report while a page is opened, as a user would."""
    def visit():
        emulator.shell("am", "start", "-a", "android.intent.action.VIEW",
                       "-d", "https://www.gstatic.com/xraykeeper-egress-test?browser=1")
        emulator.find("Website opened through XrayKeeper Tunnel")
        emulator.launch()

    report = collect_report(emulator, visit)
    decoded = json.loads(report)
    hosts = {(h.get("host"), h.get("port")) for h in decoded.get("sites", {}).get("hosts", [])}
    sessions = decoded.get("engine", {}).get("sessions", [])
    check(decoded.get("schemaVersion") == 2 and decoded.get("summary") and decoded.get("collection", {}).get("end") == "Manual",
          "Diagnostic report lacks its summary or collection details")
    check(("www.gstatic.com", 443) in hosts, "Diagnostic report lacks the site opened during recording")
    check(any(c.get("outcome") == "Passed" and c.get("path") == "Vpn" for c in decoded.get("checks", [])),
          "Diagnostic report lacks a passed check through the VPN")
    check(sessions and sessions[-1].get("bytesDown", 0) > 0 and decoded["profiles"]["selected"],
          "Diagnostic report lacks engine traffic or the selected profile")
    check(decoded.get("tunnel", {}).get("excludedApps") == 0, "Diagnostic report counts apps that nobody chose")
    check(not PRIVATE.search(report) and not re.search(r'https?://|mobile\.fixture\.test', report),
          "Diagnostic report leaked credentials or profile addresses")
    directory = os.environ.get("XRAYKEEPER_E2E_REPORTS")
    if directory:
        Path(directory).mkdir(exist_ok=True, parents=True)
        (Path(directory) / "android-diagnostic-report.json").write_text(json.dumps(decoded, indent=2) + "\n")
    print("PASS one-button diagnostic report records opened sites without access data", flush=True)


def replay_and_qr(emulator, code, qr):
    emulator.shell("pm", "clear", PACKAGE)
    emulator.launch()
    emulator.find("Add subscription")
    emulator.enter(code)
    emulator.find("This code has expired or was already used. Ask for a new one.")
    emulator.tap("Cancel")
    photo = f"/sdcard/Pictures/xraykeeper-e2e-setup-{uuid.uuid4().hex}.png"
    emulator.run("push", qr, photo)
    emulator.shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file://" + photo)
    emulator.tap("Scan QR code")
    emulator.tap("Choose image")
    def image():
        return next((node.attrib for node in emulator.screen() if
                     node.get("content-desc", "").startswith("Photo taken")), None)
    emulator.tap_node(until(image, "fixture QR image is indexed by the photo picker"))
    emulator.find("Code recognized")
    emulator.find("Primary")
    emulator.shell("rm", photo)
    emulator.shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file://" + photo)
    emulator.tap("Settings")
    emulator.tap_scrolled("Русский")
    emulator.reveal("Язык")
    emulator.tap_scrolled("简体中文")
    emulator.reveal("语言")
    emulator.tap_scrolled("English")
    emulator.reveal("Language")
    emulator.tap("Back")
    emulator.find("Primary")
    check(not any(node.get("text") == "Code recognized" for node in emulator.screen()),
          "QR confirmation stayed visible after leaving the home screen")
    old_scale = emulator.shell("settings", "get", "system", "font_scale").strip()
    try:
        emulator.shell("settings", "put", "system", "font_scale", "2.0")
        emulator.find("Connect")
        emulator.capture("large-text")
    finally:
        if old_scale == "null":
            emulator.shell("settings", "delete", "system", "font_scale")
        else:
            emulator.shell("settings", "put", "system", "font_scale", old_scale)
    print("PASS one-time code replay rejected, saved QR activated, Russian and Chinese UI", flush=True)


def managed_subscription(lab, emulator, directory, origin, bundle):
    bundle["id"] = uuid.uuid4().hex
    bundle["managed_key"] = "a" * 64
    path = directory / "bundles" / f"{bundle['id']}.json"

    def publish():
        temporary = path.with_suffix(".pending")
        temporary.write_text(json.dumps(bundle))
        temporary.replace(path)

    publish()
    code = lab.cli("subscription", "invite", "--bundle-dir", directory / "bundles",
                   "--invite-dir", directory / "invites", "--id", bundle["id"], "--base-url", origin).strip()
    emulator.shell("pm", "clear", PACKAGE)
    emulator.launch()
    emulator.find("Add subscription")
    emulator.enter(code)
    emulator.find("Primary")
    extra = bundle["entries"][0].copy()
    base_link = extra["link"].split("#", 1)[0]
    # A different configuration ensures the mobile parser treats this as a new route.
    extra["link"] = base_link.replace("@10.0.2.2:", "@10.0.2.3:", 1) + "#New%20server"
    check(not extra["link"].startswith(base_link + "#"), "fixture must introduce a distinct route")
    bundle["entries"].append(extra)
    publish()

    emulator.tap("Settings")
    emulator.tap("Manage access")
    emulator.tap_scrolled("Update list")
    emulator.reveal("List updated")
    # The fourth card can be below the fold in Manage access. Verify where a
    # customer actually chooses a connection, with no import controls above it.
    emulator.shell("input", "keyevent", "KEYCODE_BACK")
    emulator.shell("input", "keyevent", "KEYCODE_BACK")
    emulator.tap_scrolled("Change profile")
    emulator.tap_scrolled("New server")
    emulator.reveal("New server")
    bundle["disabled"] = True
    bundle["entries"] = []
    publish()
    emulator.tap("Settings")
    emulator.tap("Manage access")
    emulator.tap_scrolled("Update list")
    emulator.reveal("This subscription was disabled. Ask your VPN provider for access.")
    emulator.shell("input", "keyevent", "KEYCODE_BACK")
    emulator.shell("input", "keyevent", "KEYCODE_BACK")
    emulator.find("Add subscription")
    check(not any(node.get("text") == "New server" for node in emulator.screen()), "disabled routes remained usable")
    print("PASS managed subscription adds a server on the same receipt and clears verified disabled access", flush=True)
