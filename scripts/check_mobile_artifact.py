"""Validate mobile archives before attaching them to a CI run."""
import argparse
from pathlib import Path, PurePosixPath
import plistlib
import re
from zipfile import ZipFile

PRIVATE_SUFFIXES = {".key", ".pem", ".p8", ".p12", ".pfx", ".jks", ".keystore", ".db",
                    ".sqlite", ".sqlite3", ".mobileprovision", ".provisionprofile"}
PRIVATE_DATA = (
    re.compile(rb"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----[\r\n]+[A-Za-z0-9+/=]{16}"),
    re.compile(rb"(?:vless|hysteria2|hy2)://[0-9a-fA-F-]{36}@[^\s/\x00]{3,}"),
    re.compile(rb"OT1:https://[^/#?\s\x00]+/?#[A-Za-z0-9_-]{43}\b"),
)

def check(path, version=None, build=None):
    plists = {}
    with ZipFile(path) as archive:
        for item in archive.infolist():
            if item.is_dir():
                continue
            member = PurePosixPath(item.filename)
            if member.suffix.lower() in PRIVATE_SUFFIXES or member.name == ".env" or member.name.startswith(".env."):
                raise ValueError("archive contains a private file type")
            if item.file_size > 128 * 1024 * 1024:
                raise ValueError("archive member exceeds the verification size limit")
            payload = archive.read(item)
            if any(signature.search(payload) for signature in PRIVATE_DATA):
                raise ValueError("archive contains a credential or access profile")
            if version and member.name == "Info.plist" and member.parent.suffix in {".app", ".appex"}:
                plists[member.parent.suffix] = plistlib.loads(payload)
    if version:
        if set(plists) != {".app", ".appex"}:
            raise ValueError("iOS archive must contain an app and a Packet Tunnel extension")
        for info in plists.values():
            if info.get("CFBundleShortVersionString") != version or info.get("CFBundleVersion") != build:
                raise ValueError("iOS bundle version does not match the release inputs")
            if any(info.get("OVPNAccount" + field) for field in ("Issuer", "Client", "Origin")):
                raise ValueError("default iOS artifacts must not include account settings")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ios-version")
    parser.add_argument("--ios-build")
    parser.add_argument("archives", type=Path, nargs="+")
    args = parser.parse_args()
    if bool(args.ios_version) != bool(args.ios_build):
        parser.error("Supply both iOS version and build number")
    for path in args.archives:
        try:
            check(path, args.ios_version, args.ios_build)
        except (OSError, ValueError) as error:
            raise SystemExit(f"Mobile artifact validation failed: {error}") from None
    print(f"Validated {len(args.archives)} mobile archive(s)")

if __name__ == "__main__":
    main()
