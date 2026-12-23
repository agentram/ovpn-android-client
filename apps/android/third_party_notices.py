#!/usr/bin/env python3
"""Write the license notices of everything compiled into the app.

Usage: third_party_notices.py --out FILE [--npm DIR] PACKAGE...

Run it in the Go module that is built, with the GOOS, GOARCH and tags of the
build. The module list comes from the build itself, so it cannot go stale. A
module without a license text fails the build.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys

NAMES = re.compile(r"^(licen[cs]e|copying|notice|patents)([.-].*)?$", re.I)
GPL = Path(__file__).with_name("GPL-3.0.txt")
SOURCE = "Source code of every Go module: https://proxy.golang.org/<module>/@v/<version>.zip"


def texts(folder):
    files = sorted(path for path in Path(folder).iterdir() if path.is_file() and NAMES.match(path.name))
    if not any(re.match(r"licen[cs]e|copying", path.name, re.I) for path in files):
        sys.exit(f"No license text in {folder}")
    return "\n\n".join(path.read_text(encoding="utf-8", errors="replace").strip() for path in files)


def go_modules(packages, tags):
    raw = subprocess.run(["go", "list", "-deps", *(["-tags", tags] if tags else []), "-json=Module,Standard", *packages],
                         check=True, capture_output=True, text=True).stdout
    decoder, position, modules = json.JSONDecoder(), 0, {}
    while raw[position:].strip():
        while raw[position].isspace():
            position += 1
        package, position = decoder.raw_decode(raw, position)
        module = package.get("Module")
        if not module or module.get("Main"):
            continue
        source = module.get("Replace") or module
        if not module.get("Version") or module["Version"] == "v0.0.0":
            continue  # Core itself, which Desk uses from the same tree.
        # A local replacement is a patched copy; name the version it was made from.
        modules[f"{module['Path']} {module['Version']}"] = source["Dir"]
    if not modules:
        sys.exit("The build has no third-party modules; check the package list")
    root = subprocess.run(["go", "env", "GOROOT"], check=True, capture_output=True, text=True).stdout.strip()
    version = subprocess.run(["go", "env", "GOVERSION"], check=True, capture_output=True, text=True).stdout.strip()
    for folder in (Path(root), Path(root).parent):
        if (folder / "LICENSE").is_file():
            modules[f"Go standard library {version}"] = str(folder)
            break
    else:
        sys.exit("No license text for the Go standard library")
    return modules


def npm_packages(frontend):
    lock = json.loads((Path(frontend) / "package-lock.json").read_text())
    found = {}
    for path, item in lock["packages"].items():
        if not path or item.get("dev") or item.get("optional"):
            continue
        folder, name = Path(frontend) / path, f"{path.split('node_modules/')[-1]} {item['version']} (npm)"
        if any(re.match(r"licen[cs]e|copying", file.name, re.I) for file in folder.iterdir()):
            found[name] = str(folder)
        else:
            # The package names its license without the text; the Go module of the same project has it.
            found[f"{name}, {item['license']}"] = None
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", required=True)
    parser.add_argument("--npm", action="append", default=[], help="folder with package-lock.json and node_modules")
    parser.add_argument("--tags", default="")
    parser.add_argument("--also", action="append", default=[], metavar="TEXT",
                        help="a component from another package manager, with its license")
    parser.add_argument("packages", nargs="+")
    args = parser.parse_args()
    parts = go_modules(args.packages, args.tags)
    for folder in args.npm:
        parts.update(npm_packages(folder))
    grouped = {}
    for name in sorted(parts, key=str.lower):
        if parts[name]:
            grouped.setdefault(texts(parts[name]), []).append(name)
    if any("GNU" in text for text in grouped):
        # The modules carry only the notice; the GPL itself must come with the program.
        grouped[GPL.read_text().strip()] = ["GNU General Public License, version 3"]
    lines = ["Third-party software in this app", "", SOURCE, ""]
    lines += [f"- {name}" for name in sorted(parts, key=str.lower)]
    lines += [f"- {item}" for item in args.also]
    for text, names in grouped.items():
        lines += ["", "=" * 78, *names, "=" * 78, "", text]
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"{out.name}: {len(parts)} components, {len(grouped)} license texts")


if __name__ == "__main__":
    main()
