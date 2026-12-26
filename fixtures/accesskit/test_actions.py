#!/usr/bin/env python3
"""Run every accessibility action of a native helper against the live AccessKit fixture.

Usage: test_actions.py <helper executable> <fixture executable>

On Linux, accessibility must stay on for the whole run: AccessKit drops its elements when it is
switched off. recording/native/linux/tests/accessibility_xvfb.sh does this on a private bus.

The helper session protocol is the same on every OS. What each action achieves is not, because
AccessKit and the OS expose different operations; EXPECTED records the observed result per OS.
"""

import ctypes
import json
import os
import platform
import queue
import signal
import subprocess
import sys
import threading
import time

READY = "SPECTRE_ACCESSKIT_FIXTURE_READY"
REPLY_TIMEOUT_SECONDS = 15
OBSERVED = ("complete", "observed")
SENT = ("complete", "not-checked")
REFUSED = ("none", "not-checked")
ALREADY_DONE = ("none", "observed")
# Not in every Windows code page, so it also proves that the protocol is UTF-8 in both directions.
TEXT_VALUE = "Zo\u00eb\u2019s \u65e5\u672c"

# (step, node id, action, value): (submission, effect)
STEPS = [
    ("press a button", "popover-trigger", "press", None),
    ("press a disabled button", "disabled-button", "press", None),
    ("focus a text field", "account-name", "focus", None),
    ("set a text value", "account-name", "set-value", TEXT_VALUE),
    ("toggle a checkbox", "newsletter", "toggle", None),
    ("increment a slider", "volume", "increment", None),
    ("decrement a slider", "volume", "decrement", None),
    ("set a slider value", "volume", "set-value", "30"),
    ("expand a disclosure", "advanced", "expand", None),
    ("expand it again", "advanced", "expand", None),
    ("collapse a disclosure", "advanced", "collapse", None),
    ("press a radio button", "plan-pro", "press", None),
    ("scroll a button into view", "offscreen-button", "scroll-into-view", None),
    ("show a menu that is not there", "primary-button", "show-menu", None),
]
EXPECTED = {
    "Windows": {
        "press a button": SENT,
        "press a disabled button": REFUSED,
        "focus a text field": OBSERVED,
        "set a text value": OBSERVED,
        "toggle a checkbox": OBSERVED,
        "increment a slider": OBSERVED,
        "decrement a slider": OBSERVED,
        "set a slider value": OBSERVED,
        "expand a disclosure": OBSERVED,
        "expand it again": ALREADY_DONE,
        "collapse a disclosure": OBSERVED,
        "press a radio button": OBSERVED,
        "scroll a button into view": SENT,
        "show a menu that is not there": REFUSED,
    },
    # AccessKit's macOS adapter offers no expand operation and no menu.
    "Darwin": {
        "press a button": SENT,
        "press a disabled button": REFUSED,
        "focus a text field": OBSERVED,
        "set a text value": OBSERVED,
        "toggle a checkbox": OBSERVED,
        "increment a slider": OBSERVED,
        "decrement a slider": OBSERVED,
        "set a slider value": OBSERVED,
        "expand a disclosure": REFUSED,
        "expand it again": REFUSED,
        "collapse a disclosure": REFUSED,
        "press a radio button": SENT,
        "scroll a button into view": SENT,
        "show a menu that is not there": REFUSED,
    },
    # AccessKit's AT-SPI adapter offers no editable text, expand or scroll operation. The fixture
    # window never becomes active without a window manager, so it does not report the new focus.
    "Linux": {
        "press a button": SENT,
        "press a disabled button": REFUSED,
        "focus a text field": ("complete", "not-observed"),
        "set a text value": REFUSED,
        "toggle a checkbox": OBSERVED,
        "increment a slider": OBSERVED,
        "decrement a slider": OBSERVED,
        "set a slider value": OBSERVED,
        "expand a disclosure": REFUSED,
        "expand it again": REFUSED,
        "collapse a disclosure": REFUSED,
        "press a radio button": SENT,
        "scroll a button into view": REFUSED,
        "show a menu that is not there": REFUSED,
    },
}


class Fixture:
    def __init__(self, executable):
        self.process = subprocess.Popen([executable], stdout=subprocess.PIPE, text=True)
        line = self.process.stdout.readline()
        if READY not in line:
            raise AssertionError(f"fixture did not start: {line!r}")
        self.pid = self.process.pid
        self.suspended = False

    def suspend(self, suspended):
        if platform.system() == "Windows":
            all_access = 0x1F0FFF
            kernel, ntdll = ctypes.windll.kernel32, ctypes.windll.ntdll
            kernel.OpenProcess.restype = ctypes.c_void_p
            handle = ctypes.c_void_p(kernel.OpenProcess(all_access, False, self.pid))
            try:
                call = ntdll.NtSuspendProcess if suspended else ntdll.NtResumeProcess
                if call(handle) != 0:
                    raise AssertionError("could not suspend or resume the fixture")
            finally:
                kernel.CloseHandle(handle)
        else:
            os.kill(self.pid, signal.SIGSTOP if suspended else signal.SIGCONT)
        self.suspended = suspended

    def close(self):
        if self.suspended:
            self.suspend(False)
        self.process.kill()
        self.process.wait()


class Session:
    def __init__(self, helper):
        self.process = subprocess.Popen(
            [helper, "accessibility-session"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            text=True,
            encoding="utf-8",
        )
        self.replies = queue.Queue()
        self.next_id = 0
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.process.stdout:
            self.replies.put(line)

    def ask(self, op, **fields):
        self.next_id += 1
        # The CLI sends text unescaped, so this does too.
        request = json.dumps({"id": self.next_id, "op": op, **fields}, ensure_ascii=False)
        self.process.stdin.write(request + "\n")
        self.process.stdin.flush()
        reply = json.loads(self.replies.get(timeout=REPLY_TIMEOUT_SECONDS))
        if reply["id"] != self.next_id:
            raise AssertionError(f"reply to another request: {reply}")
        return reply

    def snapshot(self):
        limits = {"maximumDepth": 64, "maximumNodeCount": 10000, "timeoutMs": 5000}
        deadline = time.monotonic() + 15
        while True:
            reply = self.ask("snapshot", allowAccessibilityEnable=True, **limits)
            nodes = reply["snapshot"]["nodes"] if reply["ok"] else []
            if any(node["id"] == "primary-button" for node in nodes):
                return reply["snapshotId"], {node["id"]: node for node in nodes}
            if time.monotonic() > deadline:
                raise AssertionError(f"the fixture tree did not appear: {reply}")
            time.sleep(0.2)

    def act(self, node_id, action, value=None, timeout_ms=5000):
        snapshot_id, nodes = self.snapshot()
        return self.send(snapshot_id, nodes[node_id]["key"], action, value, timeout_ms)

    def send(self, snapshot_id, key, action, value=None, timeout_ms=5000):
        fields = {"snapshotId": snapshot_id, "nodeKey": key, "action": action}
        if value is not None:
            fields["value"] = value
        reply = self.ask("act", timeoutMs=timeout_ms, **fields)
        if not reply["ok"]:
            return (reply["error"]["code"], reply["error"]["message"])
        return (reply["outcome"]["submission"], reply["outcome"]["effect"])

    def close(self):
        try:
            self.process.stdin.close()
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()


def main():
    helper, executable = sys.argv[1:]
    if platform.system() not in EXPECTED:
        raise SystemExit(f"no recorded results for {platform.system()}")
    expected = EXPECTED[platform.system()]
    failures = []

    def check(step, actual, wanted):
        print(f"{'ok  ' if actual == wanted else 'FAIL'} {step}: {actual!a}")
        if actual != wanted:
            failures.append(f"{step}: expected {wanted}, got {actual}")

    session = Session(helper)
    fixture = Fixture(executable)
    cover = None
    try:
        pin = session.ask("pin", pid=fixture.pid)
        if not pin["ok"]:
            raise AssertionError(f"could not pin the fixture: {pin}")
        print(f"     nodes before the first action: {len(session.snapshot()[1])} distinct ids")
        for step, node_id, action, value in STEPS:
            check(step, session.act(node_id, action, value), expected[step])

        # The replies above are the helper's own account. Read the tree again to confirm them.
        _, nodes = session.snapshot()
        check("the pressed button opened its dialog", "details-popover" in nodes, True)
        if platform.system() != "Linux":
            check("the text field has the new value", nodes["account-name"]["value"], TEXT_VALUE)

        cover = Fixture(executable)
        time.sleep(1)
        check(
            "toggle behind another window",
            session.act("newsletter", "toggle"),
            expected["toggle a checkbox"],
        )

        snapshot_id, nodes = session.snapshot()
        fixture.suspend(True)
        # A helper blocked inside the OS call cannot reply. Its client then stops waiting, reports
        # the submission as unknown and replaces the helper, so no reply is a valid result here.
        try:
            submission, _ = session.send(
                snapshot_id, nodes["newsletter"]["key"], "toggle", timeout_ms=1500
            )
        except queue.Empty:
            submission = "no reply"
        print(f"     toggle in an app that does not answer: {submission}")
        check("it does not claim a result", submission in ("unknown", "no reply"), True)
    finally:
        if cover is not None:
            cover.close()
        fixture.close()
        session.close()
    if failures:
        raise SystemExit("\n".join(failures))
    print("spectre-accesskit-actions: pass")


if __name__ == "__main__":
    main()
