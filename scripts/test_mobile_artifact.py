import plistlib
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from check_mobile_artifact import check


class MobileArtifactTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.archive = Path(temporary.name) / "artifact.zip"

    def create(self, entries):
        with ZipFile(self.archive, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)

    def test_blocks_private_files_and_access_provisioning_payloads(self):
        cases = [
            ("assets/upload.jks", b"signing data"),
            ("lib/arm64-v8a/libcore.so", b"vless://" + b"0" * 36 + b"@fixture.example.test:443"),
            ("assets/fixture.txt", b"hysteria2://" + b"0" * 36 + b"@fixture.example.test:443"),
            ("assets/fixture.txt", b"OT1:" + b"https://fixture.example.test#" + b"A" * 43),
        ]
        for name, data in cases:
            with self.subTest(name=name):
                self.create({name: data})
                with self.assertRaises(ValueError):
                    check(self.archive)

    def test_allows_link_parsing_code(self):
        self.create({"classes.dex": b"Unsupported scheme vless://\x00"})
        check(self.archive)

    def test_ios_verifies_both_versions_and_empty_account_defaults(self):
        app = "XrayKeeperTunnel.app/Info.plist"
        extension = "XrayKeeperTunnel.app/PlugIns/PacketTunnel.appex/Info.plist"
        info = {"CFBundleShortVersionString": "0.1.0", "CFBundleVersion": "4"}
        self.create({app: plistlib.dumps(info), extension: plistlib.dumps(info)})
        check(self.archive, "0.1.0", "4")
        for override in ({"CFBundleVersion": "3"}, {"OVPNAccountOrigin": "https://fixture.example.test"}):
            with self.subTest(field=next(iter(override))):
                self.create({app: plistlib.dumps(info), extension: plistlib.dumps(info | override)})
                with self.assertRaises(ValueError):
                    check(self.archive, "0.1.0", "4")


if __name__ == "__main__":
    unittest.main()
