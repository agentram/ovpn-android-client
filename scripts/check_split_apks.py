"""Check the universal APK and the smaller APKs of one release: processor types and version codes."""
import argparse
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

# The order gives the version code: release code + index. The universal APK has the lowest one,
# so a phone accepts the smaller APK of the same release over it.
VARIANTS = (("universal", {"arm64-v8a", "x86_64"}), ("arm64-v8a", {"arm64-v8a"}), ("x86_64", {"x86_64"}))


def native_abis(apk):
    with ZipFile(apk) as archive:
        return {name.split("/")[1] for name in archive.namelist() if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name)}


def version_code(apk):
    aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0/aapt2"
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
    return int(re.search(r"^package: .*versionCode='(\d+)'", badging, re.M)[1])


def check(directory, code, read_code=version_code):
    """Return the APKs in the order of VARIANTS."""
    if code % 10:
        raise ValueError("the version code of a release with smaller APKs must be a multiple of 10")
    result = []
    for index, (name, abis) in enumerate(VARIANTS):
        found = sorted(Path(directory).glob(f"app-{name}-*.apk"))
        if len(found) != 1:
            raise ValueError(f"expected one {name} APK, found {len(found)}")
        if native_abis(found[0]) != abis:
            raise ValueError(f"the {name} APK has libraries for the wrong processor types")
        if read_code(found[0]) != code + index:
            raise ValueError(f"the {name} APK must have version code {code + index}")
        result.append(found[0])
    if any(apk.stat().st_size >= result[0].stat().st_size for apk in result[1:]):
        raise ValueError("an APK for one processor type is not smaller than the universal one")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("code", type=int)
    args = parser.parse_args()
    try:
        for apk in check(args.directory, args.code):
            print(apk)
    except (OSError, ValueError) as error:
        raise SystemExit(f"Split APK check failed: {error}") from None


if __name__ == "__main__":
    main()
