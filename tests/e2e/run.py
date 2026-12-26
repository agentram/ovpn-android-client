"""Run isolated journeys through the built CLI, Desk, or XrayKeeper Tunnel."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import socket
import sqlite3
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, ProxyHandler, Request

ROOT = Path(__file__).resolve().parents[2]
HTTP = build_opener(ProxyHandler({}))
PRIVATE = re.compile(r'(?i)(?:vless|hysteria2|hy2)://|ot1:|fixture-private-marker|11111111-1111-4111-8111-')
PORT_TIMEOUT = 15


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def command(*args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, **kwargs)


@contextmanager
def background(*args):
    with subprocess.Popen(args, cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def until(predicate, label, timeout=PORT_TIMEOUT):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        value = predicate()
        if value:
            return value
        time.sleep(0.25)
    raise AssertionError(f"Timed out: {label}")


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def response(url):
    try:
        with HTTP.open(Request(url), timeout=3) as res:
            return res.status, res.headers, res.read(1024 * 1024)
    except HTTPError as error:
        with error:
            return error.code, error.headers, b""
    except URLError:
        return 0, {}, b""


class Lab:
    def __init__(self, directory):
        self.directory = directory
        self.worker = directory / "xraykeeper"
        self.fixture = directory / "fixture"
        self.workspace = directory / "workspace"
        command("go", "build", "-o", self.worker, "./cmd/xraykeeper", timeout=240)
        command("go", "build", "-o", self.fixture, "./tests/e2e/fixture", timeout=240)

    def cli(self, *args, fail=None, workspace=None, timeout=45):
        result = subprocess.run(
            (self.worker, "--data-dir", workspace or self.workspace, *args),
            cwd=ROOT, capture_output=True, text=True, timeout=timeout,
        )
        if fail is None:
            check(result.returncode == 0, f"CLI failed: {' '.join(args[:2])} (exit {result.returncode})")
        else:
            check(result.returncode != 0 and fail in result.stderr,
                  f"Expected CLI rejection: {' '.join(args[:2])} ({fail})")
        return result.stdout

    @contextmanager
    def delivery(self, directory, listen_port, *, tls=False):
        flags = ("--tls-cert", directory / "leaf.pem", "--tls-key", directory / "leaf.key") if tls else ()
        with background(self.worker, "--data-dir", self.directory / "unused-state",
                        "subscription", "serve", "--listen", f"127.0.0.1:{listen_port}",
                        "--bundle-dir", directory / "bundles", "--invite-dir", directory / "invites", *flags) as process:
            def listening():
                check(process.poll() is None, "Subscription listener exited")
                try:
                    with socket.create_connection(("127.0.0.1", listen_port), timeout=1):
                        return True
                except OSError:
                    return False
            until(listening, "subscription listener")
            yield


def main():
    parser = argparse.ArgumentParser(description="Run the XrayKeeper Tunnel emulator journey")
    parser.add_argument("suite", choices=("android", "android-build"))
    args = parser.parse_args()
    from android import android, build_android

    if args.suite == "android-build":
        build_android()
    else:
        with tempfile.TemporaryDirectory(prefix="xraykeeper-android-e2e-") as directory:
            android(Lab(Path(directory)))


if __name__ == "__main__":
    main()
