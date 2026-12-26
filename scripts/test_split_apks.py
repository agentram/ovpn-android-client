import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from check_split_apks import check


class SplitApkTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.codes = {}
        self.create("universal", ["arm64-v8a", "x86_64"], 80)
        self.create("arm64-v8a", ["arm64-v8a"], 81)
        self.create("x86_64", ["x86_64"], 82)

    def create(self, name, abis, code):
        path = self.directory / f"app-{name}-release.apk"
        with ZipFile(path, "w") as archive:
            for abi in abis:
                archive.writestr(f"lib/{abi}/libgojni.so", b"library")
        self.codes[path] = code

    def check(self, code=80):
        return check(self.directory, code, self.codes.get)

    def test_accepts_a_release(self):
        self.assertEqual([path.name for path in self.check()],
                         ["app-universal-release.apk", "app-arm64-v8a-release.apk", "app-x86_64-release.apk"])

    def test_next_release_updates_every_apk(self):
        self.assertGreater(90, max(self.codes.values()))
        with self.assertRaises(ValueError):
            self.check(85)

    def test_rejects_equal_codes_wrong_libraries_and_missing_apks(self):
        self.create("x86_64", ["x86_64"], 81)
        with self.assertRaises(ValueError):
            self.check()
        self.create("x86_64", ["arm64-v8a"], 82)
        with self.assertRaises(ValueError):
            self.check()
        (self.directory / "app-x86_64-release.apk").unlink()
        with self.assertRaises(ValueError):
            self.check()


if __name__ == "__main__":
    unittest.main()
