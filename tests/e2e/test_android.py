import stat
import tempfile
import unittest
from pathlib import Path
from unittest import mock
import xml.etree.ElementTree as ET

import android

# adb stand-in: `root` restarts adbd as root but reports a dropped connection.
FAKE_ADB = """#!/bin/sh
state="$(dirname "$0")"
shift 2
case "$1" in
root)
  echo root >> "$state/calls"
  [ -f "$state/rootable" ] && touch "$state/rooted"
  echo "error: closed" >&2
  exit 1 ;;
wait-for-device) exit 0 ;;
shell)
  if [ -f "$state/rooted" ]; then echo 0; else echo 2000; fi ;;
esac
"""


class RootTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.state = Path(temporary.name)
        adb = self.state / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(adb.stat().st_mode | stat.S_IXUSR)
        self.emulator = android.Emulator.__new__(android.Emulator)
        self.emulator.serial = "emulator-5554"
        self.emulator.adb = adb
        patcher = mock.patch.object(android.time, "sleep")
        patcher.start()
        self.addCleanup(patcher.stop)

    def calls(self):
        path = self.state / "calls"
        return path.read_text().split() if path.exists() else []

    def test_accepts_root_after_dropped_connection(self):
        (self.state / "rootable").touch()
        self.emulator.root()
        self.assertEqual(self.calls(), ["root"])

    def test_reports_adb_error_when_root_never_succeeds(self):
        with self.assertRaisesRegex(AssertionError, "must support adb root: error: closed"):
            self.emulator.root(attempts=3)
        self.assertEqual(self.calls(), ["root"] * 3)


class FakePage:
    """A page of labelled 48 px rows behind a small viewport."""
    def __init__(self, rows, width=320, height=640):
        self.rows, self.width, self.height, self.offset = rows, width, height, 0

    def screen(self):
        nodes = []
        for index, label in enumerate(self.rows):
            top = index * 48 - self.offset
            if -48 < top < self.height:
                bounds = f"[0,{max(top, 0)}][{self.width},{min(top + 48, self.height)}]"
                nodes.append(ET.Element("node", text=label, bounds=bounds))
        return nodes

    def shell(self, *args, **_):
        if args[:2] == ("wm", "size"):
            return f"Physical size: {self.width}x{self.height}\n"
        x1, y1, x2, y2 = args[2:6]
        if args[:2] != ("input", "swipe") or not all(0 <= x < self.width for x in (x1, x2)) \
                or not all(0 <= y < self.height for y in (y1, y2)):
            raise AssertionError(f"Touch outside the screen: {args}")
        limit = max(0, len(self.rows) * 48 - self.height)
        self.offset = min(limit, max(0, self.offset + y1 - y2))
        return ""


class ScrollTests(unittest.TestCase):
    def emulator(self, page):
        emulator = android.Emulator.__new__(android.Emulator)
        emulator.screen, emulator.shell = page.screen, page.shell
        return emulator

    def test_reveals_rows_below_and_above_on_small_and_large_screens(self):
        for size in ((320, 640), (1080, 2400)):
            page = FakePage([f"row {i}" for i in range(90)], *size)
            emulator = self.emulator(page)
            for label in ("row 89", "row 0", "row 45"):
                self.assertEqual(emulator.reveal(label)["text"], label)
            emulator.top()
            self.assertEqual(page.offset, 0)

    def test_reports_a_missing_row(self):
        with self.assertRaisesRegex(AssertionError, "scrolling to 'absent'"):
            self.emulator(FakePage(["row 0"])).reveal("absent", timeout=0.05)


class FakeShareSheet:
    """A share sheet that takes focus late and loses the first Back sent to it."""
    APP = "mCurrentFocus=Window{1 u0 io.github.agentram.xraykeeper.tunnel.dev/io.github.agentram.xraykeeper.tunnel.MainActivity}"
    SHEET = "mCurrentFocus=Window{2 u0 com.android.intentresolver/com.android.intentresolver.ChooserActivity}"

    def __init__(self, lost_backs=1, opening_polls=2):
        self.lost_backs, self.opening_polls, self.open, self.backs = lost_backs, opening_polls, True, 0

    def focus(self):
        if self.opening_polls:
            self.opening_polls -= 1
            return "mCurrentFocus=null"
        return self.SHEET if self.open else self.APP

    def shell(self, *args, **_):
        if args == ("dumpsys", "window"):
            return f"WINDOW MANAGER\n  {self.focus()}\n"
        if args == ("input", "keyevent", "KEYCODE_BACK"):
            self.backs += 1
            if self.lost_backs:
                self.lost_backs -= 1
            else:
                self.open = False
            return ""
        raise AssertionError(f"Unexpected command: {args}")

    def screen(self):
        label = "No apps can perform this action." if self.open else "Close"
        return [ET.Element("node", text=label, bounds="[0,0][320,48]")]


class ShareSheetTests(unittest.TestCase):
    def emulator(self, sheet):
        emulator = android.Emulator.__new__(android.Emulator)
        emulator.screen, emulator.shell = sheet.screen, sheet.shell
        patcher = mock.patch.object(android.time, "sleep")
        patcher.start()
        self.addCleanup(patcher.stop)
        return emulator

    def test_presses_back_again_when_the_first_is_lost(self):
        sheet = FakeShareSheet(lost_backs=1)
        self.assertEqual(self.emulator(sheet).leave_share_sheet("Close")["text"], "Close")
        self.assertEqual(sheet.backs, 2)

    def test_one_back_when_the_sheet_closes(self):
        sheet = FakeShareSheet(lost_backs=0)
        self.emulator(sheet).leave_share_sheet("Close")
        self.assertEqual(sheet.backs, 1)

    def test_never_presses_back_into_the_app(self):
        sheet = FakeShareSheet(lost_backs=0, opening_polls=0)
        sheet.open = False
        with self.assertRaisesRegex(AssertionError, "share sheet has focus"):
            self.emulator(sheet).leave_share_sheet("Close", timeout=0.05)
        self.assertEqual(sheet.backs, 0)


class NotRespondingTests(unittest.TestCase):
    def emulator(self, owner):
        emulator = android.Emulator.__new__(android.Emulator)
        state = {"dialog": True, "taps": []}

        def screen():
            if state["dialog"]:
                return [ET.Element("node", text=f"{owner} isn't responding", bounds="[0,0][320,48]"),
                        ET.Element("node", text="Close app", bounds="[0,48][320,96]"),
                        ET.Element("node", text="Wait", bounds="[0,96][320,144]")]
            return [ET.Element("node", text="Add subscription", bounds="[0,0][320,48]")]

        def shell(*args, **_):
            state["taps"].append(args)
            state["dialog"] = False
            return ""
        emulator.screen, emulator.shell = screen, shell
        return emulator, state

    def test_waits_for_a_slow_system_ui(self):
        emulator, state = self.emulator("System UI")
        self.assertEqual(emulator.find("Add subscription", timeout=5)["text"], "Add subscription")
        self.assertEqual(state["taps"], [("input", "tap", 160, 120)])

    def test_fails_when_xraykeeper_tunnel_does_not_respond(self):
        emulator, state = self.emulator("XrayKeeper Tunnel")
        with self.assertRaisesRegex(AssertionError, "XrayKeeper Tunnel is not responding"):
            emulator.find("Add subscription", timeout=5)
        self.assertEqual(state["taps"], [])


class PanelTests(unittest.TestCase):
    """The tile inside a clickable panel, beside a notification of the VPN."""
    PANEL = """<hierarchy><node clickable="true" text="" content-desc="">
        <node clickable="true" text="" content-desc="XrayKeeper" bounds="[0,0][100,50]">
          <node text="XrayKeeper"/><node text="{}"/></node>
        <node clickable="true"><node text="XrayKeeper Tunnel"/><node text="VPN is on"/></node>
      </node></hierarchy>"""

    def emulator(self, page):
        emulator = android.Emulator.__new__(android.Emulator)
        emulator.shell = lambda *args, **kwargs: ""
        emulator.screen = lambda: list(ET.fromstring(page).iter("node"))
        clock = iter(range(0, 1000, 10))
        for patcher in (mock.patch.object(android.time, "sleep"),
                        mock.patch.object(android.time, "monotonic", side_effect=lambda: next(clock))):
            patcher.start()
            self.addCleanup(patcher.stop)
        return emulator

    def test_reads_the_tile_and_not_the_notification(self):
        self.assertEqual(self.emulator(self.PANEL.format("VPN is off")).open_tile("VPN is off")["bounds"], "[0,0][100,50]")
        with self.assertRaisesRegex(AssertionError, "the tile has .*VPN is off"):
            self.emulator(self.PANEL.format("VPN is off")).open_tile("VPN is on")


class FailureTests(unittest.TestCase):
    def save(self, text):
        emulator = android.Emulator.__new__(android.Emulator)
        emulator.shell = lambda *args, **kwargs: ""
        emulator.screen = lambda: list(ET.fromstring(f'<hierarchy><node text=""><node text="{text}"/></node></hierarchy>').iter("node"))
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.dict(android.os.environ, {"XRAYKEEPER_E2E_SCREENSHOTS": directory}), \
                mock.patch.object(emulator, "capture") as capture, mock.patch("builtins.print"):
            emulator.save_failure()
            return (Path(directory) / "android-failure.xml").read_text(), capture.called

    def test_keeps_the_picture_and_the_controls(self):
        dump, picture = self.save("VPN is off")
        self.assertIn("VPN is off", dump)
        self.assertTrue(picture)

    def test_removes_private_values_and_takes_no_picture_of_them(self):
        dump, picture = self.save("OT1:secret")
        self.assertNotIn("secret", dump)
        self.assertFalse(picture)


if __name__ == "__main__":
    unittest.main()
