#!/usr/bin/env python3
"""Combine tracked client source with an immutable XrayKeeper core commit for builds."""
import argparse
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile

APP = Path(__file__).resolve().parents[1]
PUBLIC_CORE = "https://github.com/agentram/xraykeeper.git"


def git(root, *args, env=None):
    return subprocess.check_output(["git", "-C", str(root), *args], env=env)


def build(source):
    core = (APP / "XRAYKEEPER_CORE_COMMIT").read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{40}", core):
        raise SystemExit("XRAYKEEPER_CORE_COMMIT must be a full lowercase Git SHA")
    app = git(APP, "rev-parse", "HEAD").decode().strip()
    version = git(APP, "show", f"{app}:VERSION").decode().strip()
    if not re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", version):
        raise SystemExit("VERSION must be a plain semantic version")
    manifest = (APP / "overlay-paths.txt").read_text().splitlines()
    paths = [PurePosixPath(path) for path in manifest if path]
    if not paths or any(path.is_absolute() or ".." in path.parts or path.parts[0] == ".git" for path in paths):
        raise SystemExit("Invalid overlay path")
    if git(APP, "status", "--porcelain", "--untracked-files=no").strip():
        raise SystemExit("Commit client changes before preparing a build")
    builds = APP / ".build"
    builds.mkdir(exist_ok=True)
    destination = builds / "core"
    marker = destination / ".git" / "xraykeeper-build.json"
    identity = {"appCommit": app, "coreCommit": core}
    if destination.exists():
        if not marker.is_file():
            raise SystemExit("Refusing to replace an unmanaged .build/core directory")
        old = json.loads(marker.read_text())
        if old == identity and not git(destination, "status", "--porcelain").strip():
            return destination

    temporary = Path(tempfile.mkdtemp(prefix="prepare-", dir=builds))
    try:
        git(temporary, "init", "--quiet")
        git(temporary, "fetch", "--quiet", "--no-tags", "--depth=1", source, core)
        git(temporary, "checkout", "--quiet", "--detach", "FETCH_HEAD")
        if git(temporary, "rev-parse", "HEAD").decode().strip() != core:
            raise SystemExit("Fetched core differs from the pinned commit")
        tracked = git(APP, "archive", "HEAD", "--", *(str(path) for path in paths))
        with tarfile.open(fileobj=io.BytesIO(tracked)) as archive:
            archive.extractall(temporary, filter="data")
        (temporary / "APP_VERSION").write_text(version + "\n")
        (temporary / "CORE_COMMIT").write_text(core + "\n")
        module_inputs = ["APP_VERSION", "CORE_COMMIT"]
        tools = APP / "MOBILE_TOOL_VERSION"
        if tools.is_file():
            version = tools.read_text().strip()
            if not re.fullmatch(r"v[0-9A-Za-z.\-]+", version):
                raise SystemExit("Invalid gomobile tool version")
            subprocess.run(["go", "get", "-tool",
                            "golang.org/x/mobile/cmd/gobind@" + version,
                            "golang.org/x/mobile/cmd/gomobile@" + version],
                           cwd=temporary, env={**os.environ, "GOWORK": "off"}, check=True)
            module_inputs += ["go.mod", "go.sum"]
        git(temporary, "add", "--", *(str(path) for path in paths), *module_inputs)
        epoch = git(APP, "show", "-s", "--format=%ct", app).decode().strip()
        timestamp = f"{epoch} +0000"
        git(temporary, "-c", "user.name=XrayKeeper Build", "-c", "user.email=build@example.invalid",
            "-c", "commit.gpgsign=false", "commit", "--quiet", "--no-verify", "-m",
            f"Combine client {app} with core {core}", env={**os.environ,
                "GIT_AUTHOR_DATE": timestamp, "GIT_COMMITTER_DATE": timestamp})
        (temporary / ".git" / "xraykeeper-build.json").write_text(json.dumps(identity) + "\n")
        if git(temporary, "status", "--porcelain").strip():
            raise SystemExit("Prepared source is not clean")
        if destination.exists():
            shutil.rmtree(destination)
        temporary.rename(destination)
        return destination
    finally:
        if temporary.exists():
            shutil.rmtree(temporary)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local-core", type=Path, help="use a local mirror for offline validation")
    args = parser.parse_args()
    print(build(str(args.local_core.resolve()) if args.local_core else PUBLIC_CORE))


if __name__ == "__main__":
    main()
