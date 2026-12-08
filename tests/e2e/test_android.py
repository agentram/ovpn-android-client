import stat
import tempfile
import unittest
from pathlib import Path
from unittest import mock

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


if __name__ == "__main__":
    unittest.main()
