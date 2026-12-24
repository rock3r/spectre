#!/usr/bin/env python3
"""Drive the AccessKit fixture through one app session of a packaged `spectre` CLI.

The caller owns the environment: a private daemon endpoint (SPECTRE_DAEMON_SOCKET_DIR), and on Linux
an X11 display and a private session bus. It also stops the daemon. This script fails on the first
step that does not behave as documented in docs/guide/app-sessions.md.
"""

from __future__ import annotations

import argparse
import json
import platform
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

TITLE = "Spectre AccessKit Fixture"
TREE_WAIT_SECONDS = 20
OPERATION_FAILED = 5


class Cli:
    def __init__(self, executable: str) -> None:
        self.executable = executable

    def run(self, *arguments: str, expect: int = 0) -> str:
        completed = subprocess.run(
            [self.executable, *arguments],
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=120,
        )
        if completed.returncode != expect:
            raise AssertionError(
                f"spectre {' '.join(arguments)} exited {completed.returncode}, expected {expect}: "
                f"{completed.stdout.strip()} {completed.stderr.strip()}"
            )
        return completed.stdout if expect == 0 else completed.stderr

    def json(self, *arguments: str) -> dict:
        # First, because everything after `--` belongs to the launched app.
        split = arguments.index("--") if "--" in arguments else len(arguments)
        return json.loads(self.run(*arguments[:split], "--json", *arguments[split:]))


def check(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def enable_linux_accessibility() -> None:
    """AccessKit drops its elements when accessibility is off, so `act` needs it on throughout."""
    subprocess.run(
        [
            "gdbus", "call", "--session", "--dest", "org.a11y.Bus",
            "--object-path", "/org/a11y/bus",
            "--method", "org.freedesktop.DBus.Properties.Set",
            "org.a11y.Status", "IsEnabled", "<true>",
        ],
        check=True,
        capture_output=True,
        timeout=30,
    )


def find(cli: Cli, session: str, node_id: str) -> dict:
    """The provider publishes its tree shortly after the window appears."""
    deadline = time.monotonic() + TREE_WAIT_SECONDS
    while True:
        nodes = cli.json("find", session, "--id", node_id)["nodes"]
        if nodes or time.monotonic() >= deadline:
            check(len(nodes) == 1, f"expected one {node_id}, found {len(nodes)}")
            return nodes[0]
        time.sleep(0.2)


def png_size(path: Path) -> tuple[int, int]:
    data = path.read_bytes()
    check(data[:8] == b"\x89PNG\r\n\x1a\n", f"{path} is not a PNG")
    return struct.unpack(">II", data[16:24])


def drive(cli: Cli, fixture: str, directory: Path) -> None:
    launched = cli.json("launch", "--app", "--require-tree", "--", fixture)
    session = launched["sessionId"]
    try:
        titles = [window["title"] for window in cli.json("windows", session)["windows"]]
        check(titles == [TITLE], f"unexpected windows {titles}")

        checkbox = find(cli, session, "newsletter")
        check("checked" in checkbox["states"], f"unexpected states {checkbox['states']}")
        toggled = cli.json("act", session, checkbox["ref"], "toggle")
        check(
            (toggled["submission"], toggled["effect"]) == ("complete", "observed"),
            f"unexpected toggle result {toggled}",
        )
        states = find(cli, session, "newsletter")["states"]
        check("checked" not in states, f"the toggle did not change the app: {states}")

        disabled = find(cli, session, "disabled-button")
        refused = cli.json("act", session, disabled["ref"], "press")
        check(refused["submission"] == "none", f"a disabled button was pressed: {refused}")

        error = cli.run("click", session, checkbox["key"], expect=OPERATION_FAILED)
        check("unsupported-for-session" in error, f"unexpected click refusal: {error}")

        still = directory / "window.png"
        cli.run("screenshot", session, "--window", "0", "--output", str(still))
        width, height = png_size(still)
        check(width >= 640 and height >= 480, f"the still is only {width}x{height}")

        video = directory / "window.mp4"
        cli.run("record", "start", session, "--window", "0", "--output", str(video))
        time.sleep(2)
        cli.run("record", "stop", session)
        check(b"moov" in video.read_bytes(), "the recording has no movie index")
    finally:
        cli.run("detach", session)
    # Detach also stops an app that Spectre started. The caller's own fixture has the same title and
    # may still run, so this looks for the process.
    deadline = time.monotonic() + 10
    while launched["pid"] in [app["pid"] for app in cli.json("ps", "--apps")["apps"]]:
        check(time.monotonic() < deadline, "the launched app still runs after detach")
        time.sleep(0.2)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", required=True, help="packaged spectre executable")
    parser.add_argument("--fixture", required=True, help="built fixtures/accesskit executable")
    arguments = parser.parse_args()
    if platform.system() == "Linux":
        enable_linux_accessibility()
    with tempfile.TemporaryDirectory(prefix="sp-app-session-") as directory:
        drive(Cli(arguments.cli), arguments.fixture, Path(directory))
    print("app-session smoke PASS: launch, find, act, refusals, still, recording and detach")
    return 0


if __name__ == "__main__":
    sys.exit(main())
