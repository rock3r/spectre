#!/usr/bin/env python3
"""Shared report model, preflight, skip policy, and process helpers for release smoke.

Used by scripts/release-smoke.py (macOS/Linux). Windows PowerShell emits the same
schemaVersion report shape; keep field names stable across both entrypoints.
"""
from __future__ import annotations

import hashlib
import json
import os
import platform
import re
import shlex
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path, PurePath
from typing import Any, Callable, Mapping, MutableMapping, Sequence

# Bump only when report field names/semantics change incompatibly (rename/remove a field,
# or change meaning of an existing value). Additive optional fields and new scenario IDs
# do not require a bump — keep field names stable. Single source of truth: Windows
# scripts/windows-release-smoke.ps1 reads this constant via Get-SmokeSchemaVersion.
# Update contract tests + docs/RELEASE-SMOKE.md when bumping.
SCHEMA_VERSION = 1

# Stable scenario IDs shared across macOS / Linux / Windows. Every automated run
# must emit a result row for each ID that is in scope for that OS entrypoint.
REQUIRED_SCENARIO_IDS: tuple[str, ...] = (
    "preflight",
    "macos-tcc",
    "check",
    "junit-live",
    "agent-attach-core",
    "agent-contract-corpus",
    "agent-inject",
    "agent-launch-and-attach",
    "cli-packaged",
    "cli-native-helper-layout",
    "cli-user-flow",
    "mcp-sdk-flow",
    "host-native-recording",
    "maven-local-consumer",
    "portal-token-warmup",
    "pointer-move",
    # Experimental desktop input coordination (#459). Delta hard cells on macOS, Windows, and
    # Linux Xorg/Xvfb per the spectre-release skill. The coordinator protocol/lifecycle tests are
    # deterministic and display-independent, so these stay hard on every OS entrypoint (including
    # Windows SSH) rather than n/a like the WGC/attach-screenshot cells.
    "input-coord-contention",
    "input-coord-cancellation",
    "input-coord-quarantine",
    "input-coord-revoke",
    "input-coord-forced-recovery",
    "input-coord-junit-pertest",
    # The headed half of the gate: two real RobotDriver JVMs, which every cell above avoids
    # constructing (that is why they all pass headless and under SSH). Driven by its own e2e on
    # hosts that can run one, and by an operator signature on hosts that cannot -- never by the
    # coordinator-protocol cells.
    "input-coord-headed-robot",
    "a11y-accesskit-macos",
    "a11y-accesskit-windows",
    "a11y-accesskit-linux",
)

A11Y_ACCESSKIT_SCENARIO_IDS: Mapping[str, str] = {
    "Darwin": "a11y-accesskit-macos",
    "Windows": "a11y-accesskit-windows",
    "Linux": "a11y-accesskit-linux",
}


def assert_accessibility_limit_result(
    completed: Any, *, maximum_node_count: int, preceding_stderr_lines: tuple[str, ...] = ()
) -> Mapping[str, Any]:
    """Validate the packaged CLI's typed node-budget result without merging its streams."""
    if completed.returncode != 5:
        raise AssertionError(
            f"node budget must use CLI error exit 5, got {completed.returncode}"
        )
    expected_error = (
        "Spectre daemon error: LimitReached: "
        f"maximumNodeCount {maximum_node_count} reached"
    )
    diagnostic_lines = [line.strip() for line in completed.stderr.splitlines() if line.strip()]
    expected_lines = [*preceding_stderr_lines, expected_error]
    if diagnostic_lines[: len(expected_lines)] != expected_lines:
        raise AssertionError(f"unexpected node-budget stderr: {completed.stderr!r}")
    try:
        snapshot = json.loads(completed.stdout)
    except (TypeError, json.JSONDecodeError) as error:
        raise AssertionError("node-budget stdout must be a JSON partial snapshot") from error
    if not isinstance(snapshot, dict) or snapshot.get("schemaVersion") != 2:
        raise AssertionError("node-budget stdout must be a schemaVersion 2 snapshot")
    nodes = snapshot.get("nodes")
    if not isinstance(nodes, list) or len(nodes) != maximum_node_count:
        raise AssertionError(
            f"node-budget partial snapshot must contain {maximum_node_count} nodes"
        )
    return snapshot


def assert_accessibility_snapshot(snapshot: Mapping[str, Any], system: str) -> None:
    """Fail closed on stable values returned by the native reader for the AccessKit fixture."""
    if snapshot.get("schemaVersion") != 2:
        raise AssertionError("accessibility snapshot must use schemaVersion 2")
    if snapshot.get("source") != "os-accessibility":
        raise AssertionError("accessibility snapshot source must be 'os-accessibility'")
    windows = snapshot.get("windows")
    if not isinstance(windows, list) or not windows:
        raise AssertionError("accessibility snapshot must contain a window")
    targets = [
        window
        for window in windows
        if isinstance(window, dict)
        and window.get("title") == "Spectre AccessKit Fixture"
        and window.get("boundsSpace") in {"screen", "window"}
    ]
    if len(targets) != 1:
        raise AssertionError("snapshot must uniquely identify the titled AccessKit fixture window")
    target_key = targets[0].get("key")
    if not isinstance(target_key, str) or not target_key:
        raise AssertionError("AccessKit fixture window must have a key")

    nodes = snapshot.get("nodes")
    if not isinstance(nodes, list) or not all(isinstance(node, dict) for node in nodes):
        raise AssertionError("accessibility snapshot nodes must be an object list")
    keys = {node.get("key") for node in nodes}
    if None in keys or len(keys) != len(nodes):
        raise AssertionError("accessibility snapshot node keys must be present and unique")
    by_key = {node["key"]: node for node in nodes}
    for node in nodes:
        parent = node.get("parentKey")
        if parent is not None and parent not in keys:
            raise AssertionError(f"node {node.get('key')!r} has missing parentKey {parent!r}")

    required = {
        "fixture-window",
        "primary-button",
        "newsletter",
        "account-name",
        "disabled-button",
    }
    ids = [node.get("id") for node in nodes]
    missing = required.difference(ids)
    if missing:
        raise AssertionError(f"AccessKit fixture snapshot missing platform ids: {sorted(missing)}")
    if system != "Windows" and ids.count("repeated") != 3:
        raise AssertionError("AccessKit fixture snapshot must preserve all three repeated ids")
    if system == "Linux" and "offscreen-button" not in ids:
        raise AssertionError("Linux AccessKit snapshot must preserve the offscreen-button node")
    by_id = {node.get("id"): node for node in nodes if node.get("id") in required}
    fixture = by_id["fixture-window"]
    if not fixture["key"].startswith(f"{target_key}/"):
        raise AssertionError("fixture-window must belong to the selected native window")

    cursor = fixture
    visited: set[str] = set()
    while cursor.get("parentKey") is not None:
        key = cursor["key"]
        if key in visited:
            raise AssertionError("fixture window parent chain contains a cycle")
        visited.add(key)
        cursor = by_key[cursor["parentKey"]]
    if cursor["key"] != target_key and not cursor["key"].startswith(f"{target_key}/"):
        raise AssertionError("fixture-window parent chain must stay in the selected native window")

    fixture_key = fixture["key"]
    for node_id in ("primary-button", "newsletter", "account-name", "disabled-button"):
        if by_id[node_id].get("parentKey") != fixture_key:
            raise AssertionError(f"{node_id} parentKey must link to the AccessKit fixture window")

    expected = {
        "Darwin": {
            "fixture-window": ("AXGroup", None),
            "primary-button": ("AXButton", "Save changes"),
            "newsletter": ("AXCheckBox", "Receive updates"),
            "account-name": ("AXTextField", "Account name"),
            "disabled-button": ("AXButton", "Unavailable action"),
        },
        "Linux": {
            "fixture-window": ("frame", "Spectre AccessKit Fixture"),
            "primary-button": ("button", "Save changes"),
            "newsletter": ("check box", "Receive updates"),
            "account-name": ("entry", "Account name"),
            "disabled-button": ("button", "Unavailable action"),
        },
        "Windows": {
            "fixture-window": ("Group", "Spectre AccessKit Fixture"),
            "primary-button": ("Button", "Save changes"),
            "newsletter": ("CheckBox", "Receive updates"),
            "account-name": ("Edit", "Account name"),
            "disabled-button": ("Button", "Unavailable action"),
        },
    }.get(system)
    if expected is None:
        raise AssertionError(f"unsupported smoke system: {system}")
    for node_id, (role, name) in expected.items():
        node = by_id[node_id]
        if node.get("platformRole") != role or node.get("name") != name:
            raise AssertionError(
                f"{node_id} must preserve platformRole {role!r} and name {name!r}"
            )

    newsletter = by_id["newsletter"]
    if "checked" not in newsletter.get("states", []):
        raise AssertionError("newsletter must preserve its checked state")
    if system == "Darwin" and newsletter.get("value") != "1":
        raise AssertionError("macOS newsletter must preserve checked value '1'")
    if system == "Windows" and newsletter.get("value") != "on":
        raise AssertionError("Windows newsletter must preserve checked value 'on'")
    if system != "Linux" and "disabled" not in by_id["disabled-button"].get("states", []):
        raise AssertionError("disabled-button must preserve its disabled state")
    expected_value = None if system == "Linux" else "Ada Lovelace"
    if by_id["account-name"].get("value") != expected_value:
        raise AssertionError(f"account-name value must be {expected_value!r} on {system}")

    if system != "Windows":
        repeated = [node for node in nodes if node.get("id") == "repeated"]
        if len({node.get("key") for node in repeated}) != 3 or any(
            not node.get("parentKey") for node in repeated
        ):
            raise AssertionError("repeated nodes need distinct keys and parent links")
    if system == "Linux":
        normalized_roles = {
            "fixture-window": "window",
            "primary-button": "button",
            "newsletter": "checkbox",
            "account-name": "entry",
            "disabled-button": "button",
        }
        for node_id, role in normalized_roles.items():
            if by_id[node_id].get("role") != role:
                raise AssertionError(f"{node_id} must preserve normalized role {role!r}")
        offscreen = next(node for node in nodes if node.get("id") == "offscreen-button")
        if offscreen.get("onScreen") is not False:
            raise AssertionError("Linux offscreen-button must remain explicitly off screen")
    if not all(isinstance(node.get("bounds"), dict) for node in by_id.values()):
        raise AssertionError("fixture nodes must contain bounds")
    if not all(isinstance(node.get("onScreen"), bool) for node in by_id.values()):
        raise AssertionError("fixture nodes must contain boolean onScreen")

HEADED_ROBOT_SCENARIO_ID: str = "input-coord-headed-robot"
HEADED_ROBOT_NAME: str = "Headed two-JVM Robot contention"

# The automated proof (#491). Two forked JVMs, each with RobotDriver(InputLeasePolicy.Required),
# type one distinguishable block into the same focused text field of one fixture window; a field
# holding `ababab` is the failure being ruled out, and it is exactly what a lease-level proof
# cannot observe. Both entrypoints run this task and both verify the testcase in the JUnit XML.
HEADED_ROBOT_GRADLE_TASK: str = ":sample-desktop:headedRobotContentionTest"
HEADED_ROBOT_RESULTS_SUBPATH: str = "sample-desktop/build/test-results/headedRobotContentionTest"
HEADED_ROBOT_TESTCASE: str = (
    "two Robot JVMs typing into one field never interleave their keystrokes"
)
_HEADED_ROBOT_SAMPLE_TEST_DIR: str = (
    "sample-desktop/src/test/kotlin/dev/sebastiano/spectre/sample"
)
HEADED_ROBOT_TEST_SOURCE: str = f"{_HEADED_ROBOT_SAMPLE_TEST_DIR}/HeadedRobotContentionTest.kt"
HEADED_ROBOT_PROBE_SOURCE: str = f"{_HEADED_ROBOT_SAMPLE_TEST_DIR}/HeadedRobotContentionProbe.kt"

HEADED_ROBOT_AUTOMATED_DETAIL: str = (
    f"automated headed two-JVM Robot contention passed ({HEADED_ROBOT_GRADLE_TASK}): two forked "
    "RobotDriver(InputLeasePolicy.Required) JVMs released from one barrier typed into a single "
    "focused field without interleaving"
)

# Deliberately blunt: a reader skimming a report must not mistake this row for "covered by the
# automated cells". Both entrypoints emit this exact sentence; the contract tests pin it on each.
HEADED_ROBOT_MISSING_EVIDENCE: str = (
    "headed two-JVM Robot contention was NOT recorded: this host did not run the automated "
    "proof and no operator evidence was supplied; the coordinator-protocol cells do not prove "
    "real-input non-interleaving, so this blocks the tag on any OS whose release notes claim "
    "headed coordination"
)

RESULT_PASS = "pass"
RESULT_FAIL = "fail"
RESULT_NA = "n/a"
VALID_RESULTS = frozenset({RESULT_PASS, RESULT_FAIL, RESULT_NA})


@dataclass
class ScenarioResult:
    id: str
    name: str
    result: str
    seconds: int = 0
    detail: str = ""
    reason: str = ""
    log: str = ""
    hard: bool = True

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "result": self.result,
            "seconds": self.seconds,
            "detail": self.detail,
            "reason": self.reason,
            "log": self.log,
            "hard": self.hard,
        }


@dataclass
class EnvironmentInfo:
    os: str
    os_version: str
    arch: str
    hostname: str
    user: str
    python: str
    display_mode: str
    java: str = ""
    extra: dict[str, str] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "os": self.os,
            "osVersion": self.os_version,
            "arch": self.arch,
            "hostname": self.hostname,
            "user": self.user,
            "python": self.python,
            "displayMode": self.display_mode,
            "java": self.java,
        }
        if self.extra:
            payload["extra"] = dict(self.extra)
        return payload


@dataclass
class PreflightInfo:
    version: str
    base: str
    sha: str
    sha_short: str
    dirty: bool
    dirty_summary: str
    repo_root: str
    environment: EnvironmentInfo

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "base": self.base,
            "sha": self.sha,
            "shaShort": self.sha_short,
            "dirty": self.dirty,
            "dirtySummary": self.dirty_summary,
            "repoRoot": self.repo_root,
            "environment": self.environment.to_dict(),
        }


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def git_output(root: Path, *args: str) -> str:
    completed = subprocess.run(
        ["git", *args],
        cwd=root,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if completed.returncode != 0:
        raise RuntimeError(
            f"git {' '.join(args)} failed ({completed.returncode}): {completed.stderr.strip()}"
        )
    return completed.stdout.strip()


def detect_display_mode(system: str | None = None) -> str:
    """Record how the host supplies a display for UI/live cells."""
    system = system or platform.system()
    if system == "Windows":
        # Interactive desktop vs SSH is operator-documented; harness cannot fully
        # prove WGC session type over the network.
        session = os.environ.get("SESSIONNAME", "")
        if session.upper().startswith("RDP") or os.environ.get("SSH_CONNECTION"):
            return "windows-remote-or-rdp"
        return "windows-interactive"
    if system == "Linux":
        display = os.environ.get("DISPLAY", "").strip()
        if display:
            return f"real-display:{display}"
        if _which("xvfb-run"):
            return "xvfb-auto"
        return "no-display"
    if system == "Darwin":
        return "macos-native"
    return f"unknown:{system}"


LINUX_SEAT_VARIABLES = (
    "DISPLAY",
    "WAYLAND_DISPLAY",
    "XAUTHORITY",
    "DBUS_SESSION_BUS_ADDRESS",
    "XDG_RUNTIME_DIR",
    "XDG_SESSION_TYPE",
    "SPECTRE_CAPTURE_BACKEND",
)


def configure_linux_display_mode(
    mode: str,
    environ: MutableMapping[str, str] | None = None,
    *,
    discover: Callable[[Mapping[str, str]], dict[str, str]] | None = None,
    verify: Callable[[Mapping[str, str]], bool] | None = None,
) -> str:
    """Apply an explicit Linux display choice before preflight and seat detection."""
    target = os.environ if environ is None else environ
    if mode == "xvfb":
        for key in LINUX_SEAT_VARIABLES:
            target.pop(key, None)
        return mode
    if mode == "seat":
        found = (discover or discover_linux_seat_env)(target)
        target.update(found)
        if not (verify or is_linux_graphical_login_seat)(target):
            raise RuntimeError(
                "--display-mode seat requires a genuine graphical login seat "
                "(Wayland or X11), but none was verified"
            )
        return mode
    if mode != "auto":
        raise ValueError(f"unsupported Linux display mode: {mode}")
    return mode


def _which(name: str) -> str | None:
    path = os.environ.get("PATH", "")
    for directory in path.split(os.pathsep):
        candidate = Path(directory) / name
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


def detect_java_version() -> str:
    try:
        completed = subprocess.run(
            ["java", "-version"],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=15,
            check=False,
        )
        first = (completed.stdout or "").strip().splitlines()
        return first[0] if first else ""
    except (OSError, subprocess.TimeoutExpired):
        return ""


def collect_preflight(
    root: Path,
    *,
    version: str,
    base: str | None = None,
) -> PreflightInfo:
    sha = git_output(root, "rev-parse", "HEAD")
    sha_short = git_output(root, "rev-parse", "--short", "HEAD")
    status = git_output(root, "status", "--porcelain")
    dirty = bool(status)
    dirty_summary = ""
    if dirty:
        lines = [line for line in status.splitlines() if line.strip()]
        dirty_summary = f"{len(lines)} path(s) dirty"
        if len(lines) <= 8:
            dirty_summary = "; ".join(lines)
    resolved_base = base or _default_base_tag(root)
    env = EnvironmentInfo(
        os=platform.system(),
        os_version=platform.version(),
        arch=platform.machine(),
        hostname=platform.node(),
        user=os.environ.get("USER") or os.environ.get("USERNAME") or "",
        python=sys.version.split()[0],
        display_mode=detect_display_mode(),
        java=detect_java_version(),
    )
    return PreflightInfo(
        version=version,
        base=resolved_base,
        sha=sha,
        sha_short=sha_short,
        dirty=dirty,
        dirty_summary=dirty_summary,
        repo_root=str(root.resolve()),
        environment=env,
    )


# --- macOS TCC preflight (#502) ------------------------------------------------
# Mirrors MacOsTccGuard (Accessibility osascript) and MacOsScreenCaptureAccess
# (helper --mode preflight / CGPreflightScreenCaptureAccess). Release smoke is
# fail-closed: Denied, Locked, and Unknown all block before ./gradlew check.
# Never read TCC.db. Never invoke helper request / guide-permissions.

TCC_GRANTED = "granted"
TCC_DENIED = "denied"
TCC_LOCKED = "locked"
TCC_UNKNOWN = "unknown"
TCC_NOT_APPLICABLE = "not_applicable"

ACCESSIBILITY_OSASCRIPT = (
    'tell application "System Events" to return name of first process'
)
SCREENCAPTURE_HELPER_NAME = "spectre-screencapture"
SCREENCAPTURE_PREFLIGHT_TIMEOUT_SECONDS = 15
SCREENCAPTURE_HELPER_EXIT_NOT_GRANTED = 6
SCREENCAPTURE_HELPER_OVERRIDE_ENV = "SPECTRE_SCREENCAPTURE_HELPER"
SCREENCAPTURE_HELPER_DIR_PROPERTY = "spectre.recording.screencapturekit.helperDir"
# Same effective -D precedence as the java launcher / HotSpot (JDK 21+):
# _JAVA_OPTIONS appends and wins, JDK_JAVA_OPTIONS prepends onto the command
# line and beats JAVA_TOOL_OPTIONS. GRADLE_OPTS is not read by child JVMs.
SCREENCAPTURE_HELPER_DIR_JVM_ENVS = (
    "_JAVA_OPTIONS",
    "JDK_JAVA_OPTIONS",
    "JAVA_TOOL_OPTIONS",
)
MACOS_TCC_BLOCKED_REASON = (
    "blocked by macos-tcc failure; grant Accessibility and Screen Recording to the "
    "wrapping app and Screen Recording to Spectre Capture Helper, then quit/relaunch "
    "and ./gradlew --stop"
)
IOREG_CONSOLE_LOCK_TIMEOUT_SECONDS = 3
ACCESSIBILITY_OSASCRIPT_TIMEOUT_SECONDS = 3
JAVA_USER_HOME_QUERY_TIMEOUT_SECONDS = 20
WRAPPING_SCREEN_RECORDING_PROBE_SIZE_PX = 32
WRAPPING_SCREEN_RECORDING_RGB_MASK = 0x00FFFFFF
SCREENCAPTURE_HELPER_DISPLAY_NAME = "Spectre Capture Helper"
SCREENCAPTURE_HELPER_APP_NAME = "SpectreCaptureHelper.app"
ASSEMBLE_SCREENCAPTURE_HELPER_TASK = ":recording:assembleScreenCaptureKitHelper"
ASSEMBLE_SCREENCAPTURE_HELPER_UNIVERSAL_TASK = (
    ":recording:assembleScreenCaptureKitHelperUniversal"
)
STAGE_PREBUILT_MAC_HELPER_TASK = ":recording:stagePrebuiltMacHelper"
STAGE_STUB_MAC_HELPER_TASK = ":recording:stageStubMacHelper"
ASSEMBLE_SCREENCAPTURE_HELPER_TIMEOUT_SECONDS = 180
GRADLE_STOP_TIMEOUT_SECONDS = 120
# overall_deadline can clip a just-started --stop to 1s (int truncation / #520
# remaining budget). Gradle daemon stop needs a real floor or preflight fails
# closed and every later cell is blocked N/A.
GRADLE_STOP_MIN_TIMEOUT_SECONDS = 30
GRADLE_PROJECT_UNIVERSAL_HELPER = "universalHelper"
GRADLE_PROJECT_NOTARIZE_HELPER = "notarizeScreenCaptureKitHelper"
GRADLE_PROJECT_PREBUILT_MAC_HELPER = "prebuiltMacHelperPath"
GRADLE_PROJECT_STUB_MAC_HELPER = "stubMacHelperForTesting"
# Wrapper injects GRADLE_OPTS/JAVA_OPTS as java argv (gradlew:202,242); those
# argv and JDK_JAVA_OPTIONS expand @argument files. _JAVA_OPTIONS /
# JAVA_TOOL_OPTIONS @files crash HotSpot, so they fail closed.
GRADLE_PROJECT_PROPERTY_JVM_ENVS = (
    ("_JAVA_OPTIONS", False),
    ("JDK_JAVA_OPTIONS", True),
    ("JAVA_TOOL_OPTIONS", False),
    ("JAVA_OPTS", True),
    ("GRADLE_OPTS", True),
)
MACOS_TCC_ACCESSIBILITY_GUIDANCE = (
    "macOS attributes Robot input to the wrapping app that launched this process "
    "(Terminal, iTerm2, IntelliJ IDEA, Grok Bot, Claude.app, etc.) — not to the JVM "
    "binary itself. Grant System Settings → Privacy & Security → Accessibility to that "
    "wrapping app, then fully quit and relaunch it (macOS only re-evaluates TCC at "
    "process start). Run `./gradlew --stop` so Gradle daemons started before the grant "
    "are not reused."
)
MACOS_TCC_SCREEN_RECORDING_GUIDANCE = (
    f"Native capture TCC accrues to {SCREENCAPTURE_HELPER_DISPLAY_NAME} "
    f"({SCREENCAPTURE_HELPER_APP_NAME}), not the wrapping Terminal/IDE. Grant System "
    f"Settings → Privacy & Security → Screen & System Audio Recording to that helper "
    f"row. If the helper is not on disk yet, run `./gradlew "
    f"{ASSEMBLE_SCREENCAPTURE_HELPER_TASK}` (or set SPECTRE_SCREENCAPTURE_HELPER)."
)
MACOS_TCC_WRAPPING_SCREEN_RECORDING_GUIDANCE = (
    "RobotDriver.screenshot() and junit-live captures require Screen Recording for the "
    "wrapping Terminal/IDE, in addition to Spectre Capture Helper. Grant System "
    "Settings → Privacy & Security → Screen & System Audio Recording to that wrapping "
    "app, then fully quit and relaunch it and run `./gradlew --stop`."
)


def macos_tcc_skip_reason(system: str | None = None) -> str | None:
    """Hard N/A reason when macOS Screen Recording / Accessibility TCC does not apply."""
    host = system or platform.system()
    if host != "Darwin":
        return f"{host} does not use macOS Screen Recording / Accessibility TCC"
    return None


def evaluate_macos_tcc(
    *,
    accessibility: str,
    screen_recording: str,
    wrapping_screen_recording: str = TCC_GRANTED,
) -> None:
    """Fail closed unless helper, wrapping-app, and Accessibility probes pass."""
    problems: list[str] = []
    accessibility_failed = False
    helper_failed = False
    wrapping_failed = False
    for line in _tcc_status_problem(
        "Accessibility",
        accessibility,
        allow_locked=False,
        grant_target="the wrapping app",
    ):
        problems.append(line)
        accessibility_failed = True
    for line in _tcc_status_problem(
        "Screen Recording",
        screen_recording,
        allow_locked=True,
        grant_target=f"{SCREENCAPTURE_HELPER_DISPLAY_NAME} ({SCREENCAPTURE_HELPER_APP_NAME})",
    ):
        problems.append(line)
        helper_failed = True
    for line in _tcc_status_problem(
        "wrapping-app Screen Recording",
        wrapping_screen_recording,
        allow_locked=True,
        grant_target="the wrapping app (RobotDriver.screenshot / junit-live)",
    ):
        problems.append(line)
        wrapping_failed = True
    if accessibility_failed:
        problems.append(MACOS_TCC_ACCESSIBILITY_GUIDANCE)
    if helper_failed:
        problems.append(MACOS_TCC_SCREEN_RECORDING_GUIDANCE)
    if wrapping_failed:
        problems.append(MACOS_TCC_WRAPPING_SCREEN_RECORDING_GUIDANCE)
    if problems:
        raise RuntimeError("\n".join(problems))


def _tcc_status_problem(
    label: str,
    status: str,
    *,
    allow_locked: bool,
    grant_target: str,
) -> list[str]:
    if status in {TCC_GRANTED, TCC_NOT_APPLICABLE}:
        return []
    settings = (
        "System Settings → Privacy & Security → Accessibility"
        if label == "Accessibility"
        else "System Settings → Privacy & Security → Screen & System Audio Recording"
    )
    if allow_locked and status == TCC_LOCKED:
        return [
            "macOS screen capture is unavailable because the console session is locked. "
            "Unlock the screen and retry before treating this as a TCC denial."
        ]
    if status == TCC_DENIED:
        return [f"macOS {label} TCC is denied. Grant {settings} to {grant_target}."]
    extra = ""
    if label == "Screen Recording":
        extra = (
            f" Stage the helper with `./gradlew {ASSEMBLE_SCREENCAPTURE_HELPER_TASK}` "
            f"and probe the runtime install under "
            f"~/Library/Application Support/spectre/helpers/{SCREENCAPTURE_HELPER_NAME}/"
            f"{SCREENCAPTURE_HELPER_APP_NAME}. A missing or non-executable "
            f"{SCREENCAPTURE_HELPER_OVERRIDE_ENV} is fail-closed."
        )
    return [
        f"could not determine macOS {label} TCC permission state (probe was unknown/"
        f"inconclusive: {status}). Release smoke is fail-closed — grant {settings} "
        f"to {grant_target}.{extra}"
    ]


def macos_console_lock_status(ioreg_output: str) -> bool | None:
    """Same parse as MacOsTccGuard.macOsConsoleLockStatus."""
    match = re.search(r'"IOConsoleLocked"\s*=\s*(Yes|No)', ioreg_output)
    if match is None:
        return None
    return match.group(1) == "Yes"


def probe_macos_console_locked(
    runner: Callable[[], str | None] | None = None,
    *,
    overall_deadline: float | None = None,
) -> bool | None:
    """True when ioreg reports IOConsoleLocked=Yes (MacOsTccGuard)."""
    output = (
        runner()
        if runner is not None
        else _run_ioreg_console_lock(overall_deadline=overall_deadline)
    )
    if output is None:
        return None
    return macos_console_lock_status(output)


def _run_ioreg_console_lock(
    *,
    overall_deadline: float | None = None,
) -> str | None:
    remaining = remaining_command_timeout(
        IOREG_CONSOLE_LOCK_TIMEOUT_SECONDS, overall_deadline
    )
    if remaining <= 0:
        return None
    try:
        completed = subprocess.run(
            ["/usr/sbin/ioreg", "-n", "Root", "-d", "1", "-r"],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=remaining,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    return completed.stdout or ""


def interpret_wrapping_screen_recording_pixels(
    pixels: Sequence[int],
    *,
    width: int,
    height: int,
) -> str:
    """Same all-black origin-region rule as MacOsTccGuard.robotScreenRecordingProbe."""
    if width <= 1 or height <= 1:
        return TCC_UNKNOWN
    if len(pixels) < width * height:
        return TCC_UNKNOWN
    for rgb in pixels:
        if (int(rgb) & WRAPPING_SCREEN_RECORDING_RGB_MASK) != 0:
            return TCC_GRANTED
    return TCC_DENIED


def probe_macos_wrapping_screen_recording(
    *,
    runner: Callable[[], str | None] | None = None,
    console_locked_probe: Callable[[], bool | None] | None = None,
    system: str | None = None,
    overall_deadline: float | None = None,
) -> str:
    """Wrapping-app Screen Recording for RobotDriver.screenshot / junit-live."""
    if macos_tcc_skip_reason(system=system) is not None:
        return TCC_NOT_APPLICABLE
    locked = (
        console_locked_probe()
        if console_locked_probe is not None
        else probe_macos_console_locked(overall_deadline=overall_deadline)
    )
    if locked is True:
        return TCC_LOCKED
    if runner is not None:
        raw = runner()
        if raw is None:
            return TCC_UNKNOWN
        return _wrapping_status_from_bmp(raw.encode("latin1") if isinstance(raw, str) else raw)

    bmp = _capture_wrapping_screen_recording_bmp(overall_deadline=overall_deadline)
    if bmp is None:
        return TCC_UNKNOWN
    return _wrapping_status_from_bmp(bmp)


def _wrapping_status_from_bmp(data: bytes) -> str:
    parsed = _bmp_rgb_pixels(data)
    if parsed is None:
        return TCC_UNKNOWN
    pixels, width, height = parsed
    return interpret_wrapping_screen_recording_pixels(pixels, width=width, height=height)


def _bmp_rgb_pixels(data: bytes) -> tuple[list[int], int, int] | None:
    if len(data) < 30 or data[:2] != b"BM":
        return None
    offset = struct.unpack_from("<I", data, 10)[0]
    width, height = struct.unpack_from("<ii", data, 18)
    bits = struct.unpack_from("<H", data, 28)[0]
    height = abs(height)
    if width <= 0 or height <= 0 or bits not in {24, 32} or offset < 0:
        return None
    row_size = ((width * bits + 31) // 32) * 4
    pixels: list[int] = []
    for row in range(height):
        start = offset + row * row_size
        for col in range(width):
            pixel_at = start + col * (bits // 8)
            if pixel_at + 2 >= len(data):
                return None
            blue, green, red = data[pixel_at], data[pixel_at + 1], data[pixel_at + 2]
            pixels.append((red << 16) | (green << 8) | blue)
    return pixels, width, height


def _capture_wrapping_screen_recording_bmp(
    *,
    overall_deadline: float | None = None,
) -> bytes | None:
    remaining = remaining_command_timeout(
        SCREENCAPTURE_PREFLIGHT_TIMEOUT_SECONDS, overall_deadline
    )
    if remaining <= 0:
        return None
    path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(suffix=".bmp", delete=False) as handle:
            path = Path(handle.name)
        completed = subprocess.run(
            [
                "screencapture",
                "-x",
                "-t",
                "bmp",
                "-R",
                f"0,0,{WRAPPING_SCREEN_RECORDING_PROBE_SIZE_PX},"
                f"{WRAPPING_SCREEN_RECORDING_PROBE_SIZE_PX}",
                str(path),
            ],
            timeout=remaining,
            check=False,
        )
        if completed.returncode != 0 or not path.is_file():
            return None
        return path.read_bytes()
    except (OSError, subprocess.TimeoutExpired):
        return None
    finally:
        if path is not None:
            path.unlink(missing_ok=True)


def probe_macos_accessibility(
    runner: Callable[[], tuple[int, str] | None] | None = None,
    *,
    overall_deadline: float | None = None,
) -> str:
    """Same semantics as `MacOsTccGuard.osascriptAccessibilityProbe`."""
    result = (
        runner()
        if runner is not None
        else _run_osascript_accessibility(overall_deadline=overall_deadline)
    )
    if result is None:
        return TCC_UNKNOWN
    exit_code, output = result
    text = (output or "").strip()
    if exit_code == 0 and text:
        return TCC_GRANTED
    if exit_code != 0 and "not allowed assistive access" in text.lower():
        return TCC_DENIED
    return TCC_UNKNOWN


def _run_osascript_accessibility(
    *,
    overall_deadline: float | None = None,
) -> tuple[int, str] | None:
    remaining = remaining_command_timeout(
        ACCESSIBILITY_OSASCRIPT_TIMEOUT_SECONDS, overall_deadline
    )
    if remaining <= 0:
        return None
    try:
        completed = subprocess.run(
            ["osascript", "-e", ACCESSIBILITY_OSASCRIPT],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=remaining,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    return int(completed.returncode), completed.stdout or ""


def macos_screencapture_staged_helper(root: Path) -> Path:
    return (
        root
        / "recording"
        / "build"
        / "generated"
        / "screenCaptureHelper"
        / "native"
        / "macos"
        / SCREENCAPTURE_HELPER_APP_NAME
        / "Contents"
        / "MacOS"
        / SCREENCAPTURE_HELPER_NAME
    )


def macos_screencapture_runtime_helper(
    home: Path | None = None,
    helper_dir: Path | None = None,
    environ: Mapping[str, str] | None = None,
    *,
    overall_deadline: float | None = None,
) -> Path:
    """Same extract path as HelperBinaryExtractor (helperDir property or default)."""
    if helper_dir is not None:
        return (
            helper_dir
            / SCREENCAPTURE_HELPER_APP_NAME
            / "Contents"
            / "MacOS"
            / SCREENCAPTURE_HELPER_NAME
        )
    resolved = home
    if resolved is None:
        resolved = macos_screencapture_jvm_user_home(environ)
    if resolved is None:
        resolved = macos_screencapture_query_java_user_home(
            environ, overall_deadline=overall_deadline
        )
    if resolved is None:
        raise InvalidScreencaptureHelperDir(
            "could not resolve JVM user.home for the default helper extract path; "
            "set -Duser.home to an absolute path or install a usable java"
        )
    return (
        resolved
        / "Library"
        / "Application Support"
        / "spectre"
        / "helpers"
        / SCREENCAPTURE_HELPER_NAME
        / SCREENCAPTURE_HELPER_APP_NAME
        / "Contents"
        / "MacOS"
        / SCREENCAPTURE_HELPER_NAME
    )


class InvalidScreencaptureHelperDir(RuntimeError):
    """helperDir is configured but cannot be mirrored by the smoke preflight."""


@dataclass(frozen=True)
class ScreencaptureHelperDirSetting:
    """One JVM-option helperDir token: defined-and-blank is not the same as absent."""

    defined: bool
    path: Path | None = None


def jvm_path_is_absolute(path: PurePath) -> bool:
    """True for host-absolute paths and Unix-style /... paths on Windows.

    Windows pathlib maps `/tmp/foo` to rooted-relative `\\tmp\\foo`, which
    `Path.is_absolute()` rejects. JVM -D values and the #520 unit fixtures use
    both POSIX and Windows absolute forms.
    """
    return path.is_absolute() or path.as_posix().startswith("/")


def _preserve_windows_path_separators_for_shlex(text: str) -> str:
    """Double unquoted backslashes so POSIX shlex keeps Windows path separators.

    Single-quoted regions are left alone: shlex already treats those backslashes
    as literals, matching the Java launcher (`-Duser.home='/tmp/a\\b'`).
    """
    out: list[str] = []
    in_single = False
    in_double = False
    for char in text:
        if char == "'" and not in_double:
            in_single = not in_single
            out.append(char)
            continue
        if char == '"' and not in_single:
            in_double = not in_double
            out.append(char)
            continue
        if char == "\\" and not in_single:
            out.append("\\\\")
            continue
        out.append(char)
    return "".join(out)


def _strip_hotspot_argfile_comments(text: str) -> str:
    """Drop unquoted # comments, matching JDK 21/25 launcher argument-file rules.

    An unquoted # comments out the rest of the line. If it appears mid-token,
    HotSpot discards that whole argument (the property is absent) rather than
    keeping the prefix before #. Quoted # stays part of the token.
    """
    cleaned: list[str] = []
    for line in text.splitlines():
        in_quote = ""
        chars: list[str] = []
        escaped = False
        for char in line:
            if escaped:
                chars.append(char)
                escaped = False
                continue
            if char == "\\" and in_quote:
                chars.append(char)
                escaped = True
                continue
            if in_quote:
                chars.append(char)
                if char == in_quote:
                    in_quote = ""
                continue
            if char in "'\"":
                in_quote = char
                chars.append(char)
                continue
            if char == "#":
                # Mid-token #: drop the unfinished argument, then the comment.
                if chars and not chars[-1].isspace():
                    while chars and not chars[-1].isspace():
                        chars.pop()
                break
            chars.append(char)
        cleaned.append("".join(chars))
    return "\n".join(cleaned)


def tokenize_jvm_options(text: str, *, expand_argfiles: bool = False) -> list[str]:
    """Split JVM option text; optionally expand JDK_JAVA_OPTIONS @argument files."""
    try:
        tokens = shlex.split(
            _preserve_windows_path_separators_for_shlex(text), posix=True
        )
    except ValueError as error:
        raise InvalidScreencaptureHelperDir(
            f"JVM options cannot be parsed: {error}"
        ) from error
    if not expand_argfiles:
        if any(token.startswith("@") and len(token) > 1 for token in tokens):
            raise InvalidScreencaptureHelperDir(
                "the Java launcher does not expand @argument files in this env var; "
                "the child JVM will fail to start"
            )
        return tokens
    expanded: list[str] = []
    for token in tokens:
        if not (token.startswith("@") and len(token) > 1):
            expanded.append(token)
            continue
        path = Path(token[1:])
        if not jvm_path_is_absolute(path):
            raise InvalidScreencaptureHelperDir(
                f"JVM @argument file must be an absolute path (got {token!r}). "
                "Relative files resolve against different working directories "
                "in smoke vs Gradle."
            )
        try:
            contents = path.read_text(encoding="utf-8")
        except OSError as error:
            raise InvalidScreencaptureHelperDir(
                f"could not read JVM @argument file {path}: {error}"
            ) from error
        expanded.extend(
            tokenize_jvm_options(
                _strip_hotspot_argfile_comments(contents),
                expand_argfiles=False,
            )
        )
    return expanded


def parse_jvm_system_property(
    text: str,
    name: str,
    *,
    expand_argfiles: bool = False,
) -> ScreencaptureHelperDirSetting:
    """Last -Dname token in JVM option text."""
    prefix = f"-D{name}"
    tokens = tokenize_jvm_options(text, expand_argfiles=expand_argfiles)
    last: Path | None = None
    found = False
    for token in tokens:
        if token == prefix:
            raise InvalidScreencaptureHelperDir(
                f"{name} is set without a value; cannot mirror the child JVM"
            )
        if token.startswith(f"{prefix}="):
            found = True
            value = token[len(prefix) + 1 :]
            last = Path(value) if value.strip() else None
    return ScreencaptureHelperDirSetting(defined=found, path=last)


def parse_screencapture_helper_dir_property(text: str) -> ScreencaptureHelperDirSetting:
    """Last -Dspectre.recording.screencapturekit.helperDir token in JVM option text."""
    return parse_jvm_system_property(text, SCREENCAPTURE_HELPER_DIR_PROPERTY)


def macos_screencapture_helper_dir_setting(
    environ: Mapping[str, str] | None = None,
    *,
    root: Path | None = None,
) -> ScreencaptureHelperDirSetting:
    """helperDir as the child JVM sees it.

    defined is False only when the property is absent, which is the only case
    that may consult SPECTRE_SCREENCAPTURE_HELPER. A blank value (including
    whitespace, matching Kotlin isNotBlank()) is defined with path None and
    falls through to the default extract directory. A non-blank value must be
    absolute.
    """
    del root  # gradle.properties is Gradle-JVM only; JavaExec does not forward it.
    env = environ if environ is not None else os.environ
    for name in SCREENCAPTURE_HELPER_DIR_JVM_ENVS:
        raw = env.get(name, "")
        if not raw:
            continue
        parsed = parse_jvm_system_property(
            raw,
            SCREENCAPTURE_HELPER_DIR_PROPERTY,
            expand_argfiles=name == "JDK_JAVA_OPTIONS",
        )
        if not parsed.defined:
            continue
        if parsed.path is None:
            return ScreencaptureHelperDirSetting(defined=True, path=None)
        if not jvm_path_is_absolute(parsed.path):
            raise InvalidScreencaptureHelperDir(
                f"{SCREENCAPTURE_HELPER_DIR_PROPERTY} must be an absolute path "
                f"(got {str(parsed.path)!r} from {name}). Relative values resolve "
                "against different working directories in smoke vs Gradle."
            )
        return parsed
    return ScreencaptureHelperDirSetting(defined=False)


def macos_screencapture_configured_helper_dir(
    environ: Mapping[str, str] | None = None,
    *,
    root: Path | None = None,
) -> Path | None:
    """Absolute helperDir, or None when the property is unset or blank.

    None does not mean "consult the env override": a blank property is also
    None here. Use macos_screencapture_helper_dir_setting to tell those apart.
    """
    return macos_screencapture_helper_dir_setting(environ, root=root).path


def macos_screencapture_jvm_user_home(
    environ: Mapping[str, str] | None = None,
) -> Path | None:
    """Absolute -Duser.home the child JVM will use, if one is defined."""
    env = environ if environ is not None else os.environ
    for name in SCREENCAPTURE_HELPER_DIR_JVM_ENVS:
        raw = env.get(name, "")
        if not raw:
            continue
        parsed = parse_jvm_system_property(
            raw,
            "user.home",
            expand_argfiles=name == "JDK_JAVA_OPTIONS",
        )
        if not parsed.defined:
            continue
        if parsed.path is None or not jvm_path_is_absolute(parsed.path):
            raise InvalidScreencaptureHelperDir(
                f"user.home must be an absolute path (got {parsed.path!r} from {name})"
            )
        return parsed.path
    return None


def parse_java_show_settings_property(text: str, name: str) -> Path | None:
    """Parse `name = value` from `java -XshowSettings:properties` output."""
    for raw in text.splitlines():
        stripped = raw.strip()
        if not stripped.startswith(f"{name} ="):
            continue
        value = stripped.split("=", 1)[1].strip()
        if not value:
            return None
        path = Path(value)
        if not jvm_path_is_absolute(path):
            raise InvalidScreencaptureHelperDir(
                f"{name} from java -XshowSettings:properties must be absolute "
                f"(got {value!r})"
            )
        return path
    return None


def macos_screencapture_query_java_user_home(
    environ: Mapping[str, str] | None = None,
    *,
    overall_deadline: float | None = None,
) -> Path | None:
    """Effective JVM user.home, including the launcher default (not Path.home())."""
    remaining = remaining_command_timeout(
        JAVA_USER_HOME_QUERY_TIMEOUT_SECONDS, overall_deadline
    )
    if remaining <= 0:
        return None
    env = os.environ if environ is None else {**os.environ, **dict(environ)}
    java = shutil.which("java", path=env.get("PATH"))
    java_home = env.get("JAVA_HOME", "").rstrip("/")
    if java is None and java_home:
        candidate = Path(java_home) / "bin" / "java"
        if candidate.is_file():
            java = str(candidate)
    if not java:
        return None
    try:
        completed = subprocess.run(
            [java, "-XshowSettings:properties", "-version"],
            env=env,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=remaining,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    return parse_java_show_settings_property(completed.stdout or "", "user.home")


class InvalidScreencaptureHelperOverride(RuntimeError):
    """SPECTRE_SCREENCAPTURE_HELPER is set but is not an executable helper."""


@dataclass(frozen=True)
class ScreencaptureHelperChoice:
    """Which helper HelperBinaryExtractor.extract would run.

    override is set only when helperDir is unset and SPECTRE_SCREENCAPTURE_HELPER
    names an executable. Otherwise the bundled app is extracted: helper_dir is
    the non-blank property, or None for the default per-user directory (blank
    helperDir, or unset helperDir with no env override).
    """

    override: Path | None = None
    helper_dir: Path | None = None


def macos_screencapture_helper_choice(
    environ: Mapping[str, str] | None = None,
    *,
    root: Path | None = None,
) -> ScreencaptureHelperChoice:
    """Match HelperBinaryExtractor: helperDir outranks the env override.

    A non-blank helperDir wins. A blank helperDir ignores the env var and uses
    the default extract directory. The env var applies only when helperDir is
    unset.
    """
    setting = macos_screencapture_helper_dir_setting(environ, root=root)
    if setting.defined:
        return ScreencaptureHelperChoice(helper_dir=setting.path)
    override = macos_screencapture_override_path(environ)
    if override is not None:
        return ScreencaptureHelperChoice(override=override)
    return ScreencaptureHelperChoice()


def macos_screencapture_override_path(
    environ: Mapping[str, str] | None = None,
) -> Path | None:
    """Resolve SPECTRE_SCREENCAPTURE_HELPER. Absolute paths only.

    This does not apply helperDir precedence. Callers that mirror
    HelperBinaryExtractor use macos_screencapture_helper_choice.
    """
    raw = (environ if environ is not None else os.environ).get(
        SCREENCAPTURE_HELPER_OVERRIDE_ENV, ""
    )
    # HelperBinaryExtractor uses isNotBlank() then Path.of(untrimmed). Do not strip:
    # " /abs/helper" is a different path than "/abs/helper".
    if not raw.strip():
        return None
    override = Path(raw)
    # HelperBinaryExtractor.resolveOverrideExecutable accepts a relative Path.of()
    # value, but smoke CWD (repo root) and Gradle JavaExec CWD (module dir) differ.
    # Fail closed instead of probing a different helper than later capture cells.
    if not jvm_path_is_absolute(override):
        raise InvalidScreencaptureHelperOverride(
            f"{SCREENCAPTURE_HELPER_OVERRIDE_ENV} must be an absolute path "
            f"(got '{raw}'). Relative values resolve against different working "
            f"directories in smoke vs Gradle. Point it at {SCREENCAPTURE_HELPER_NAME} "
            f"or {SCREENCAPTURE_HELPER_APP_NAME}, or unset it."
        )
    # Same shapes as HelperBinaryExtractor.resolveOverrideExecutable: the path
    # itself, a .app bundle, or <dir>/Contents/MacOS/spectre-screencapture.
    if override.is_dir() and override.name.endswith(".app"):
        resolved = override / "Contents" / "MacOS" / SCREENCAPTURE_HELPER_NAME
    elif not _is_executable_helper(override):
        nested = override / "Contents" / "MacOS" / SCREENCAPTURE_HELPER_NAME
        resolved = nested if _is_executable_helper(nested) else override
    else:
        resolved = override
    if _is_executable_helper(resolved):
        return resolved
    raise InvalidScreencaptureHelperOverride(
        f"{SCREENCAPTURE_HELPER_OVERRIDE_ENV} points at {raw!r} but no executable "
        f"helper was found. Point it at {SCREENCAPTURE_HELPER_NAME} or "
        f"{SCREENCAPTURE_HELPER_APP_NAME}, or unset it."
    )


def macos_screencapture_helper_candidates(
    root: Path,
    *,
    home: Path | None = None,
    overall_deadline: float | None = None,
) -> list[Path]:
    candidates: list[Path] = []
    try:
        choice = macos_screencapture_helper_choice(root=root)
    except (InvalidScreencaptureHelperOverride, InvalidScreencaptureHelperDir):
        return []
    if choice.override is not None:
        return [choice.override]
    try:
        helper_dir = choice.helper_dir
        jvm_home = macos_screencapture_jvm_user_home()
        resolved_home = home if home is not None else jvm_home
        if resolved_home is not None or helper_dir is not None or platform.system() == "Darwin":
            candidates.append(
                macos_screencapture_runtime_helper(
                    resolved_home,
                    helper_dir=helper_dir,
                    overall_deadline=overall_deadline,
                )
            )
    except InvalidScreencaptureHelperDir:
        return []
    return candidates


def macos_screencapture_helper_path(
    root: Path,
    *,
    home: Path | None = None,
    overall_deadline: float | None = None,
) -> Path | None:
    try:
        choice = macos_screencapture_helper_choice(root=root)
    except (InvalidScreencaptureHelperOverride, InvalidScreencaptureHelperDir):
        return None
    if choice.override is not None:
        return choice.override
    for candidate in macos_screencapture_helper_candidates(
        root, home=home, overall_deadline=overall_deadline
    ):
        if _is_executable_helper(candidate):
            return candidate
    return None


def parse_screencapture_preflight_json(stdout: str) -> str:
    """Parse the first nonblank helper line, matching MacOsScreenCaptureAccess.runHelper."""
    line = next((text for raw in stdout.splitlines() if (text := raw.strip())), "")
    if not line:
        return TCC_UNKNOWN
    try:
        payload = json.loads(line)
    except json.JSONDecodeError:
        return TCC_UNKNOWN
    if not isinstance(payload, Mapping) or "granted" not in payload:
        return TCC_UNKNOWN
    return TCC_GRANTED if payload.get("granted") is True else TCC_DENIED


def interpret_screencapture_preflight(exit_code: int, stdout: str) -> str:
    """Match MacOsScreenCaptureAccess.runHelper: exit 0 granted, exit 6 denied."""
    parsed = parse_screencapture_preflight_json(stdout)
    if exit_code == 0 and parsed == TCC_GRANTED:
        return TCC_GRANTED
    if exit_code == SCREENCAPTURE_HELPER_EXIT_NOT_GRANTED and parsed == TCC_DENIED:
        return TCC_DENIED
    return TCC_UNKNOWN


def probe_macos_screen_recording(
    *,
    root: Path | None = None,
    runner: Callable[[], tuple[int, str] | None] | None = None,
    helper_path: Path | None = None,
    invoke_helper: Callable[[list[str]], tuple[int, str] | None] | None = None,
    ensure_helper: Callable[[], Path | None] | None = None,
    refresh_helper: Callable[[], Path | None] | None = None,
    home: Path | None = None,
    console_locked_probe: Callable[[], bool | None] | None = None,
    overall_deadline: float | None = None,
) -> str:
    """Run MacOsScreenCaptureAccess.preflight via the helper; never request/guide."""
    locked = (
        console_locked_probe()
        if console_locked_probe is not None
        else probe_macos_console_locked(overall_deadline=overall_deadline)
    )
    if locked is True:
        return TCC_LOCKED
    if runner is not None:
        result = runner()
        if result is None:
            return TCC_UNKNOWN
        return interpret_screencapture_preflight(result[0], result[1])

    try:
        choice = macos_screencapture_helper_choice(root=root)
    except (InvalidScreencaptureHelperOverride, InvalidScreencaptureHelperDir):
        return TCC_UNKNOWN
    override = choice.override
    resolved = override if override is not None else helper_path
    if resolved is None and ensure_helper is not None:
        resolved = ensure_helper()
    if resolved is None and root is not None:
        resolved = macos_screencapture_helper_path(
            root, home=home, overall_deadline=overall_deadline
        )
    if resolved is None:
        return TCC_UNKNOWN

    invoker = invoke_helper or (
        lambda argv: _run_screencapture_preflight(
            argv, overall_deadline=overall_deadline
        )
    )
    status = _invoke_screencapture_preflight(resolved, invoker)
    if (
        status == TCC_UNKNOWN
        and override is None
        and refresh_helper is not None
    ):
        refreshed = refresh_helper()
        if refreshed is not None:
            status = _invoke_screencapture_preflight(refreshed, invoker)
    return status


def macos_screencapture_helper_fingerprint(executable: Path) -> str | None:
    """SHA-256 of the helper .app tree, matching HelperAppBundleMaterial."""
    if not executable.is_file():
        return None
    app = macos_screencapture_app_root(executable)
    root = app if app is not None and app.is_dir() else executable
    digest = hashlib.sha256()
    if root.is_file():
        digest.update(root.name.encode("utf-8"))
        digest.update(b"\0")
        digest.update(root.read_bytes())
        return digest.hexdigest()
    files = sorted(path for path in root.rglob("*") if path.is_file())
    for path in files:
        digest.update(path.relative_to(root).as_posix().encode("utf-8"))
        digest.update(b"\0")
        digest.update(path.read_bytes())
    return digest.hexdigest()


def macos_screencapture_app_root(executable: Path) -> Path | None:
    cursor = executable
    for _ in range(6):
        if cursor.name.endswith(".app"):
            return cursor
        parent = cursor.parent
        if parent == cursor:
            break
        cursor = parent
    return None


def install_macos_screencapture_helper(
    staged_executable: Path,
    dest_executable: Path,
) -> Path | None:
    """Copy the staged .app onto the HelperBinaryExtractor runtime path."""
    src_app = macos_screencapture_app_root(staged_executable)
    dest_app = macos_screencapture_app_root(dest_executable)
    if src_app is None or dest_app is None or not src_app.is_dir():
        dest_executable.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(staged_executable, dest_executable)
        dest_executable.chmod(0o755)
        return dest_executable if _is_executable_helper(dest_executable) else None
    if dest_app.exists():
        shutil.rmtree(dest_app)
    dest_app.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(src_app, dest_app)
    if dest_executable.is_file():
        dest_executable.chmod(0o755)
    return dest_executable if _is_executable_helper(dest_executable) else None


def _invoke_screencapture_preflight(
    helper: Path,
    invoker: Callable[[list[str]], tuple[int, str] | None],
) -> str:
    invoked = invoker([str(helper), "--mode", "preflight"])
    if invoked is None:
        return TCC_UNKNOWN
    return interpret_screencapture_preflight(invoked[0], invoked[1])


def ensure_macos_screencapture_helper(
    root: Path,
    *,
    assemble: Callable[[], int] | None = None,
    home: Path | None = None,
    install: Callable[[Path, Path], Path | None] | None = None,
    refresh: bool = False,
    overall_deadline: float | None = None,
    assemble_log: Path | None = None,
) -> Path | None:
    """Install the helper to the runtime TCC path, assembling first when needed."""
    try:
        choice = macos_screencapture_helper_choice(root=root)
    except (InvalidScreencaptureHelperOverride, InvalidScreencaptureHelperDir):
        return None
    if choice.override is not None:
        return choice.override
    try:
        helper_dir = choice.helper_dir
        jvm_home = macos_screencapture_jvm_user_home()
        resolved_home = home if home is not None else jvm_home
        runtime = macos_screencapture_runtime_helper(
            resolved_home,
            helper_dir=helper_dir,
            overall_deadline=overall_deadline,
        )
    except InvalidScreencaptureHelperDir:
        return None
    assembler = (
        assemble
        if assemble is not None
        else (
            lambda: _assemble_screencapture_helper(
                root,
                overall_deadline=overall_deadline,
                log_path=assemble_log,
            )
        )
    )
    if assembler() != 0:
        return None
    staged = macos_screencapture_staged_helper(root)
    if not _is_executable_helper(staged):
        return None
    if (
        _is_executable_helper(runtime)
        and not refresh
        and macos_screencapture_helper_fingerprint(runtime)
        == macos_screencapture_helper_fingerprint(staged)
    ):
        return runtime

    if helper_dir is None and resolved_home is None and platform.system() != "Darwin":
        return None
    installer = install if install is not None else install_macos_screencapture_helper
    return installer(staged, runtime)


def _is_executable_helper(path: Path) -> bool:
    return path.is_file() and os.access(path, os.X_OK)


class InvalidGradleProjectProperty(RuntimeError):
    """A Gradle property source exists but cannot be mirrored by the smoke preflight."""


def gradle_user_home(environ: Mapping[str, str] | None = None) -> Path:
    env = environ if environ is not None else os.environ
    raw = env.get("GRADLE_USER_HOME")
    if raw:
        return Path(raw)
    return Path.home() / ".gradle"


def _java_properties_key(line: str) -> str | None:
    """Key of one Java-properties line (Gradle gradle.properties semantics)."""
    index = 0
    length = len(line)
    while index < length and line[index] in " \t\f":
        index += 1
    if index >= length or line[index] in "#!":
        return None
    key: list[str] = []
    escaped = False
    while index < length:
        char = line[index]
        if escaped:
            key.append(char)
            escaped = False
            index += 1
            continue
        if char == "\\":
            escaped = True
            index += 1
            continue
        if char in "=: \t\f":
            break
        key.append(char)
        index += 1
    return "".join(key)


def _gradle_properties_defines(path: Path, name: str) -> bool:
    if not path.is_file():
        return False
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as error:
        raise InvalidGradleProjectProperty(
            f"could not read Gradle properties {path}: {error}"
        ) from error
    aliases = (name, f"systemProp.org.gradle.project.{name}")
    continued = ""
    for raw in text.splitlines():
        line = continued + raw
        if line.endswith("\\"):
            continued = line[:-1]
            continue
        continued = ""
        key = _java_properties_key(line)
        if key in aliases:
            return True
    return False


def _jvm_defines_system_property(
    text: str,
    name: str,
    *,
    expand_argfiles: bool,
) -> bool:
    prefix = f"-D{name}"
    try:
        tokens = tokenize_jvm_options(text, expand_argfiles=expand_argfiles)
    except InvalidScreencaptureHelperDir as error:
        raise InvalidGradleProjectProperty(str(error)) from error
    return any(token == prefix or token.startswith(f"{prefix}=") for token in tokens)


def gradle_project_property_present(
    name: str,
    root: Path,
    environ: Mapping[str, str] | None = None,
) -> bool:
    """True when Gradle would see project property `name` as present."""
    env = environ if environ is not None else os.environ
    if f"ORG_GRADLE_PROJECT_{name}" in env:
        return True
    sys_name = f"org.gradle.project.{name}"
    for env_name, expand_argfiles in GRADLE_PROJECT_PROPERTY_JVM_ENVS:
        raw = env.get(env_name, "")
        if not raw:
            continue
        if _jvm_defines_system_property(
            raw, sys_name, expand_argfiles=expand_argfiles
        ):
            return True
    return _gradle_properties_defines(
        gradle_user_home(env) / "gradle.properties", name
    ) or _gradle_properties_defines(root / "gradle.properties", name)


def macos_screencapture_assemble_task(
    root: Path,
    environ: Mapping[str, str] | None = None,
) -> str:
    """Same staging task processResources / processTestResources would depend on."""
    if gradle_project_property_present(
        GRADLE_PROJECT_STUB_MAC_HELPER, root, environ
    ):
        return STAGE_STUB_MAC_HELPER_TASK
    if gradle_project_property_present(
        GRADLE_PROJECT_PREBUILT_MAC_HELPER, root, environ
    ):
        return STAGE_PREBUILT_MAC_HELPER_TASK
    if gradle_project_property_present(
        GRADLE_PROJECT_UNIVERSAL_HELPER, root, environ
    ) or gradle_project_property_present(
        GRADLE_PROJECT_NOTARIZE_HELPER, root, environ
    ):
        return ASSEMBLE_SCREENCAPTURE_HELPER_UNIVERSAL_TASK
    return ASSEMBLE_SCREENCAPTURE_HELPER_TASK


def _assemble_screencapture_helper(
    root: Path,
    *,
    overall_deadline: float | None = None,
    log_path: Path | None = None,
) -> int:
    gradlew = root / "gradlew"
    if not gradlew.is_file():
        return 127
    try:
        task = macos_screencapture_assemble_task(root)
    except InvalidGradleProjectProperty:
        return 127
    log = log_path
    if log is None:
        handle, tmp = tempfile.mkstemp(prefix="macos-tcc-assemble-", suffix=".log")
        os.close(handle)
        log = Path(tmp)
    try:
        code, _, _ = run_command(
            [str(gradlew), task, "--console=plain"],
            cwd=root,
            timeout=ASSEMBLE_SCREENCAPTURE_HELPER_TIMEOUT_SECONDS,
            log_path=log,
            overall_deadline=overall_deadline,
        )
    except OSError:
        return 124
    return int(code)


def _run_screencapture_preflight(
    argv: Sequence[str],
    *,
    overall_deadline: float | None = None,
) -> tuple[int, str] | None:
    remaining = remaining_command_timeout(
        SCREENCAPTURE_PREFLIGHT_TIMEOUT_SECONDS, overall_deadline
    )
    if remaining <= 0:
        return None
    try:
        completed = subprocess.run(
            list(argv),
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=remaining,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    return int(completed.returncode), completed.stdout or ""


def require_macos_tcc(
    *,
    accessibility_probe: Callable[[], str] | None = None,
    screen_recording_probe: Callable[[], str] | None = None,
    wrapping_screen_recording_probe: Callable[[], str] | None = None,
    system: str | None = None,
    overall_deadline: float | None = None,
) -> None:
    """Fail closed for live Robot / capture cells when Darwin TCC is missing."""
    if macos_tcc_skip_reason(system=system) is not None:
        return
    try:
        evaluate_macos_tcc(
            accessibility=(
                accessibility_probe
                or (lambda: probe_macos_accessibility(overall_deadline=overall_deadline))
            )(),
            screen_recording=(
                screen_recording_probe
                or (
                    lambda: probe_macos_screen_recording(
                        overall_deadline=overall_deadline
                    )
                )
            )(),
            wrapping_screen_recording=(
                wrapping_screen_recording_probe
                or (
                    lambda: probe_macos_wrapping_screen_recording(
                        overall_deadline=overall_deadline
                    )
                )
            )(),
        )
    except RuntimeError as error:
        # An expired deadline skips probes, which then report unknown, not a missing grant.
        if remaining_command_timeout(1, overall_deadline) > 0:
            raise
        raise RuntimeError(
            "overall smoke deadline exceeded during the macOS permission checks, "
            f"so their results may be incomplete.\n{error}"
        ) from error


def fill_blocked_remaining(
    results: Sequence[ScenarioResult],
    *,
    reason: str,
) -> list[ScenarioResult]:
    """Keep existing rows and hard-N/A any missing required IDs (fail-fast abort)."""
    filled = list(results)
    seen = {row.id for row in filled}
    for scenario_id in REQUIRED_SCENARIO_IDS:
        if scenario_id in seen:
            continue
        filled.append(
            scenario_result(
                scenario_id,
                name=f"{scenario_id} (not executed)",
                result=RESULT_NA,
                reason=reason,
                hard=True,
            )
        )
    return filled


def _default_base_tag(root: Path) -> str:
    try:
        return git_output(root, "describe", "--tags", "--abbrev=0")
    except RuntimeError:
        return ""


def scenario_result(
    scenario_id: str,
    *,
    name: str,
    result: str,
    seconds: int = 0,
    detail: str = "",
    reason: str = "",
    log: str = "",
    hard: bool = True,
) -> ScenarioResult:
    """Build a scenario row; enforces fail-closed skip policy for hard cells."""
    if result not in VALID_RESULTS:
        raise ValueError(f"invalid result {result!r} for {scenario_id}")
    if result == RESULT_NA and hard and not reason.strip():
        # Fail-closed: hard N/A without reason becomes fail.
        return ScenarioResult(
            id=scenario_id,
            name=name,
            result=RESULT_FAIL,
            seconds=seconds,
            detail=detail or "hard skip without N/A reason",
            reason="",
            log=log,
            hard=hard,
        )
    return ScenarioResult(
        id=scenario_id,
        name=name,
        result=result,
        seconds=seconds,
        detail=detail,
        reason=reason.strip(),
        log=log,
        hard=hard,
    )


def validate_scenario_result(item: Mapping[str, Any]) -> list[str]:
    """Return validation errors for one scenario result dict."""
    errors: list[str] = []
    scenario_id = item.get("id")
    if not isinstance(scenario_id, str) or not scenario_id.strip():
        errors.append("scenario missing non-empty id")
        scenario_id = "<missing>"
    result = item.get("result")
    if result not in VALID_RESULTS:
        errors.append(f"{scenario_id}: result must be pass|fail|n/a, got {result!r}")
    hard = bool(item.get("hard", True))
    reason = item.get("reason") or ""
    if result == RESULT_NA and hard and not str(reason).strip():
        errors.append(f"{scenario_id}: hard n/a requires non-empty reason")
    if "name" not in item:
        errors.append(f"{scenario_id}: missing name")
    return errors


def validate_report(
    report: Mapping[str, Any],
    *,
    required_ids: Sequence[str] | None = None,
) -> list[str]:
    """Validate versioned release-smoke report. Returns human-readable errors."""
    errors: list[str] = []
    if report.get("schemaVersion") != SCHEMA_VERSION:
        errors.append(
            f"schemaVersion must be {SCHEMA_VERSION}, got {report.get('schemaVersion')!r}"
        )
    for key in ("version", "base", "sha", "startedAt", "finishedAt", "environment", "scenarios"):
        if key not in report:
            errors.append(f"missing top-level field {key!r}")
    env = report.get("environment")
    if isinstance(env, Mapping):
        for key in ("os", "arch", "displayMode"):
            if key not in env:
                errors.append(f"environment missing {key!r}")
    else:
        if "environment" in report:
            errors.append("environment must be an object")
    scenarios = report.get("scenarios")
    if not isinstance(scenarios, list):
        errors.append("scenarios must be a list")
        return errors
    seen: set[str] = set()
    for item in scenarios:
        if not isinstance(item, Mapping):
            errors.append("scenario entry must be an object")
            continue
        errors.extend(validate_scenario_result(item))
        sid = item.get("id")
        if isinstance(sid, str):
            if sid in seen:
                errors.append(f"duplicate scenario id {sid!r}")
            seen.add(sid)
    if required_ids is not None:
        missing = [sid for sid in required_ids if sid not in seen]
        if missing:
            errors.append(f"missing required scenario ids: {', '.join(missing)}")
    return errors


def hard_failures(scenarios: Sequence[ScenarioResult | Mapping[str, Any]]) -> list[str]:
    failed: list[str] = []
    for item in scenarios:
        data = item.to_dict() if isinstance(item, ScenarioResult) else dict(item)
        if not data.get("hard", True):
            continue
        if data.get("result") == RESULT_FAIL:
            failed.append(str(data.get("id", "?")))
        if data.get("result") == RESULT_NA and not str(data.get("reason", "")).strip():
            failed.append(str(data.get("id", "?")))
    return failed


def build_report(
    preflight: PreflightInfo,
    scenarios: Sequence[ScenarioResult],
    *,
    started_at: str,
    finished_at: str | None = None,
    overall_seconds: int | None = None,
) -> dict[str, Any]:
    finished = finished_at or utc_now_iso()
    payload: dict[str, Any] = {
        "schemaVersion": SCHEMA_VERSION,
        "version": preflight.version,
        "base": preflight.base,
        "sha": preflight.sha,
        "shaShort": preflight.sha_short,
        "dirty": preflight.dirty,
        "dirtySummary": preflight.dirty_summary,
        "repoRoot": preflight.repo_root,
        "startedAt": started_at,
        "finishedAt": finished,
        "environment": preflight.environment.to_dict(),
        "scenarios": [s.to_dict() for s in scenarios],
    }
    if overall_seconds is not None:
        payload["overallSeconds"] = overall_seconds
    return payload


def write_json_report(path: Path, report: Mapping[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


def markdown_table(scenarios: Sequence[ScenarioResult | Mapping[str, Any]]) -> str:
    lines = [
        "| ID | Name | Result | Seconds | Note |",
        "| --- | --- | --- | ---: | --- |",
    ]
    for item in scenarios:
        data = item.to_dict() if isinstance(item, ScenarioResult) else dict(item)
        note = data.get("reason") or data.get("detail") or ""
        note = str(note).replace("|", "\\|").replace("\n", " ")
        lines.append(
            f"| {data.get('id', '')} | {data.get('name', '')} | {data.get('result', '')} | "
            f"{data.get('seconds', 0)} | {note} |"
        )
    return "\n".join(lines) + "\n"


def write_markdown_report(
    path: Path,
    report: Mapping[str, Any],
) -> None:
    scenarios = report.get("scenarios") or []
    env = report.get("environment") or {}
    body = [
        f"# Release smoke report",
        "",
        f"- **schemaVersion**: {report.get('schemaVersion')}",
        f"- **version**: {report.get('version')}",
        f"- **base**: {report.get('base')}",
        f"- **sha**: `{report.get('sha')}`",
        f"- **dirty**: {report.get('dirty')}",
        f"- **startedAt**: {report.get('startedAt')}",
        f"- **finishedAt**: {report.get('finishedAt')}",
        f"- **os**: {env.get('os')} / {env.get('arch')}",
        f"- **displayMode**: {env.get('displayMode')}",
        "",
        markdown_table(scenarios),  # type: ignore[arg-type]
    ]
    if report.get("dirtySummary"):
        body.insert(8, f"- **dirtySummary**: {report.get('dirtySummary')}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(body), encoding="utf-8")


def kill_process_tree(proc: subprocess.Popen[Any]) -> None:
    """Best-effort kill of the process and its descendants."""
    if proc.poll() is not None:
        return
    pid = proc.pid
    if pid is None:
        return
    try:
        if os.name == "nt":
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/T", "/F"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
            )
        else:
            try:
                os.killpg(pid, signal.SIGTERM)
            except (ProcessLookupError, PermissionError, OSError):
                proc.terminate()
            deadline = time.monotonic() + 5
            while proc.poll() is None and time.monotonic() < deadline:
                time.sleep(0.1)
            if proc.poll() is None:
                try:
                    os.killpg(pid, signal.SIGKILL)
                except (ProcessLookupError, PermissionError, OSError):
                    proc.kill()
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass
    try:
        proc.wait(timeout=10)
    except Exception:
        pass


def remaining_command_timeout(
    timeout: int,
    overall_deadline: float | None = None,
    *,
    floor: int = 0,
    now: float | None = None,
) -> int:
    """Seconds a command may run, clipped by [overall_deadline].

    Returns 0 when the overall deadline has already expired. Otherwise [floor]
    wins over a positive but tiny leftover budget so ``gradle --stop`` cannot
    be clipped to 1s.
    """
    remaining = max(0, timeout)
    if overall_deadline is not None:
        budget_left = int(overall_deadline - (now if now is not None else time.monotonic()))
        if budget_left <= 0:
            return 0
        remaining = min(remaining, budget_left)
    if floor > 0 and remaining > 0:
        remaining = max(remaining, floor)
    return remaining


def run_command(
    command: Sequence[str],
    *,
    cwd: Path,
    timeout: int,
    log_path: Path,
    env: Mapping[str, str] | None = None,
    overall_deadline: float | None = None,
    floor: int = 0,
) -> tuple[int, str, str]:
    """Run command with timeout and process-group cleanup.

    Returns (exit_code, detail, log_path_str). detail is empty on success.
    """
    log_path.parent.mkdir(parents=True, exist_ok=True)
    merged_env: MutableMapping[str, str] | None = None
    if env is not None:
        merged_env = os.environ.copy()
        merged_env.update(env)
        # Empty values unset inherited overrides (e.g. SPECTRE_WAYLAND_RESTORE_TOKEN_PATH).
        for key, value in list(merged_env.items()):
            if key in env and value == "":
                del merged_env[key]

    remaining = remaining_command_timeout(
        timeout, overall_deadline, floor=floor
    )
    if remaining <= 0:
        message = "overall smoke deadline exceeded before step start"
        log_path.write_text(message + "\n", encoding="utf-8")
        return 124, message, str(log_path)

    # start_new_session creates a new process group on POSIX so killpg works.
    popen_kwargs: dict[str, Any] = {
        "cwd": str(cwd),
        "env": merged_env,
        "stdout": subprocess.PIPE,
        "stderr": subprocess.STDOUT,
        "text": True,
    }
    if os.name != "nt":
        popen_kwargs["start_new_session"] = True

    proc = subprocess.Popen(list(command), **popen_kwargs)
    try:
        stdout, _ = proc.communicate(timeout=remaining)
        code = int(proc.returncode if proc.returncode is not None else -1)
        output = stdout or ""
        log_path.write_text(output, encoding="utf-8")
        if code == 0:
            return 0, "", str(log_path)
        return code, f"exit {code}", str(log_path)
    except subprocess.TimeoutExpired as error:
        kill_process_tree(proc)
        # communicate() stashes already-captured stdout on the exception; prefer that
        # over re-reading the pipe (which is often empty after the timeout).
        partial = ""
        if isinstance(error.stdout, (str, bytes)):
            partial = (
                error.stdout.decode("utf-8", errors="replace")
                if isinstance(error.stdout, bytes)
                else error.stdout
            )
        else:
            try:
                if proc.stdout is not None:
                    partial = proc.stdout.read() or ""
                    proc.stdout.close()
            except Exception:
                partial = ""
        try:
            proc.wait(timeout=5)
        except Exception:
            pass
        message = f"timeout after {remaining}s"
        log_path.write_text((partial or "") + f"\n\n[{message}]\n", encoding="utf-8")
        return 124, message, str(log_path)


def run_scenario(
    scenario_id: str,
    *,
    name: str,
    command: Sequence[str],
    cwd: Path,
    timeout: int,
    out_dir: Path,
    env: Mapping[str, str] | None = None,
    overall_deadline: float | None = None,
    hard: bool = True,
    na_reason: str | None = None,
) -> ScenarioResult:
    """Execute a hard scenario command, or record explicit N/A."""
    if na_reason is not None:
        return scenario_result(
            scenario_id,
            name=name,
            result=RESULT_NA,
            reason=na_reason,
            hard=hard,
        )
    started = time.monotonic()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    log_path = out_dir / f"{scenario_id}-{stamp}.log"
    code, detail, log = run_command(
        command,
        cwd=cwd,
        timeout=timeout,
        log_path=log_path,
        env=env,
        overall_deadline=overall_deadline,
    )
    seconds = int(time.monotonic() - started)
    result = RESULT_PASS if code == 0 else RESULT_FAIL
    return scenario_result(
        scenario_id,
        name=name,
        result=result,
        seconds=seconds,
        detail=detail,
        log=log,
        hard=hard,
    )


def run_callable_scenario(
    scenario_id: str,
    *,
    name: str,
    action: Callable[[], None],
    out_dir: Path,
    hard: bool = True,
    na_reason: str | None = None,
) -> ScenarioResult:
    """Run a Python action as a scenario (for layout checks, preflight, etc.)."""
    if na_reason is not None:
        return scenario_result(
            scenario_id,
            name=name,
            result=RESULT_NA,
            reason=na_reason,
            hard=hard,
        )
    started = time.monotonic()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    log_path = out_dir / f"{scenario_id}-{stamp}.log"
    try:
        action()
        log_path.write_text("ok\n", encoding="utf-8")
        return scenario_result(
            scenario_id,
            name=name,
            result=RESULT_PASS,
            seconds=int(time.monotonic() - started),
            log=str(log_path),
            hard=hard,
        )
    except Exception as error:  # noqa: BLE001 — surface any check failure as red cell
        log_path.write_text(f"{type(error).__name__}: {error}\n", encoding="utf-8")
        return scenario_result(
            scenario_id,
            name=name,
            result=RESULT_FAIL,
            seconds=int(time.monotonic() - started),
            detail=str(error),
            log=str(log_path),
            hard=hard,
        )


def gradle_ui_force_args() -> list[str]:
    """Flags that force live UI tests to re-execute rather than cache-only pass."""
    return [
        "--rerun-tasks",
        "--no-build-cache",
        "--console=plain",
    ]


WAYLAND_RESTORE_TOKEN_PREFIX = "wayland-rd-restore-token-"
WAYLAND_PORTAL_SMOKE_TOKEN_KEY = "rd-monitor-embedded"
WAYLAND_PORTAL_WARMUP_TOKEN_KEYS: tuple[str, ...] = (WAYLAND_PORTAL_SMOKE_TOKEN_KEY,)
WAYLAND_HELPER_NAME = "spectre-wayland-helper"


def is_linux_wayland_portal_session(
    env: Mapping[str, str] | None = None,
    *,
    display_is_pure_x11: Callable[[str], bool] | None = None,
) -> bool:
    """True when this process should use seated Wayland portal warmup."""
    environ = env or os.environ
    override = (environ.get("SPECTRE_CAPTURE_BACKEND") or "").strip().lower()
    if override in {"x11", "xorg", "xvfb"}:
        return False
    if override in {"wayland", "portal"}:
        return True
    session = (environ.get("XDG_SESSION_TYPE") or "").strip().lower()
    if session == "x11":
        return False
    display = (environ.get("DISPLAY") or "").strip()
    probe = display_is_pure_x11 or linux_display_is_pure_x11
    if display and probe(display):
        # Nested xvfb-run on a Wayland login inherits WAYLAND_DISPLAY, but windows live
        # on the Xvfb DISPLAY. Real Wayland+XWayland (XWAYLAND extension) stays portal.
        return False
    wayland_display = (environ.get("WAYLAND_DISPLAY") or "").strip()
    runtime_dir = (environ.get("XDG_RUNTIME_DIR") or "").strip()
    if wayland_display:
        if runtime_dir:
            return (Path(runtime_dir) / wayland_display).exists()
        return True
    return session == "wayland"


def linux_display_is_pure_x11(display: str) -> bool:
    """Best-effort Xvfb / non-XWayland probe. Unknown displays are not treated as Xvfb."""
    if not display:
        return False
    try:
        completed = subprocess.run(
            ["xdpyinfo", "-display", display],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=2,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return False
    output = completed.stdout or ""
    if completed.returncode != 0 or not output.strip():
        return False
    return "XWAYLAND" not in output.upper()


def portal_token_warmup_skip_reason(
    env: Mapping[str, str] | None = None,
    system: str | None = None,
) -> str | None:
    """Hard N/A reason when ScreenCast restore-token warmup cannot run."""
    host = system or platform.system()
    if host != "Linux":
        return f"{host} does not use xdg-desktop-portal ScreenCast restore tokens"
    if not is_linux_wayland_portal_session(env):
        return "Linux Wayland portal token warmup requires a real Wayland session"
    return None


def linux_wayland_helper_candidates(root: Path) -> list[Path]:
    machine = platform.machine()
    arch = "aarch64" if machine in {"arm64", "aarch64"} else "x86_64"
    return [
        root
        / "recording"
        / "build"
        / "generated"
        / "waylandHelper"
        / "native"
        / "linux"
        / arch
        / WAYLAND_HELPER_NAME,
        root / "recording" / "native" / "linux" / "target" / "release" / WAYLAND_HELPER_NAME,
        root
        / "recording-linux"
        / "build"
        / "resources"
        / "main"
        / "native"
        / "linux"
        / arch
        / WAYLAND_HELPER_NAME,
    ]


def linux_wayland_helper_path(root: Path) -> Path | None:
    for candidate in linux_wayland_helper_candidates(root):
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate
    return None


def wayland_restore_token_dir(
    out_dir: Path,
    environ: Mapping[str, str] | None = None,
    *,
    caller_cwd: Path | None = None,
) -> Path:
    source = os.environ if environ is None else environ
    inherited = source.get("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", "").strip()
    if not inherited:
        return Path(out_dir) / "wayland-restore-tokens"
    token_dir = Path(inherited).expanduser()
    if token_dir.is_absolute():
        # Keep operator-provided spelling (notably macOS /var versus /private/var).
        return token_dir
    return Path(os.path.abspath((caller_cwd or Path.cwd()) / token_dir))


def prepare_linux_portal_token_env(
    root: Path, out_dir: Path, environ: Mapping[str, str] | None = None
) -> dict[str, str]:
    """Pin a restore-token dir, and a private copy of the helper when one is already staged."""
    token_dir = wayland_restore_token_dir(out_dir, environ)
    token_dir_existed = token_dir.exists()
    token_dir.mkdir(parents=True, exist_ok=True)
    if not token_dir_existed:
        token_dir.chmod(0o700)
    session_dir = Path(out_dir) / "wayland-session"
    session_dir.mkdir(parents=True, exist_ok=True)
    session_dir.chmod(0o700)
    env = {
        "SPECTRE_WAYLAND_RESTORE_TOKEN_DIR": str(token_dir),
        # PATH takes precedence over DIR in the helper. Unset any inherited override.
        "SPECTRE_WAYLAND_RESTORE_TOKEN_PATH": "",
        "SPECTRE_WAYLAND_SESSION_DIR": str(session_dir),
    }
    helper = linux_wayland_helper_path(root)
    if helper is not None:
        private = linux_private_wayland_helper_path(out_dir)
        env["SPECTRE_WAYLAND_HELPER"] = str(_private_helper_copy(helper, private.parent))
    return env


def linux_private_wayland_helper_path(out_dir: Path) -> Path:
    """Where [prepare_linux_portal_token_env] puts this checkout's copy of the helper."""
    return Path(out_dir) / "wayland-session" / "bin" / WAYLAND_HELPER_NAME


def _private_helper_copy(helper: Path, dest_dir: Path) -> Path:
    """Copy the staged helper next to the session state and return the copy.

    The warmup leaves a `--session` helper running for later cells. If it ran from
    Gradle's output path, the next `:recording:assembleWaylandHelper` would fail with
    "Text file busy" while overwriting it. The copy is replaced by rename, so a helper
    that is still running keeps its old file.
    """
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest_dir.chmod(0o700)
    dest = dest_dir / helper.name
    tmp = dest_dir / f".{helper.name}.{os.getpid()}.tmp"
    shutil.copy2(helper, tmp)
    tmp.chmod(0o700)
    os.replace(tmp, dest)
    return dest


def linux_portal_token_path(
    env: Mapping[str, str],
    token_key: str = WAYLAND_PORTAL_SMOKE_TOKEN_KEY,
) -> Path:
    token_dir = Path(env.get("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR") or "")
    return token_dir / f"{WAYLAND_RESTORE_TOKEN_PREFIX}{token_key}"


def assert_linux_portal_tokens_captured(
    env: Mapping[str, str],
    *,
    token_keys: Sequence[str] = WAYLAND_PORTAL_WARMUP_TOKEN_KEYS,
    expected_mtime_ns: Mapping[str, int] | int | None = None,
) -> None:
    token_dir = Path(env.get("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR") or "")
    if not token_dir.is_dir():
        raise RuntimeError(
            "RemoteDesktop restore token dir missing: "
            f"{token_dir or '(SPECTRE_WAYLAND_RESTORE_TOKEN_DIR unset)'}"
        )
    missing: list[str] = []
    stale: list[str] = []
    for token_key in token_keys:
        path = linux_portal_token_path(env, token_key)
        if not path.is_file() or not path.read_text(encoding="utf-8").strip():
            missing.append(path.name)
            continue
        if expected_mtime_ns is None:
            continue
        required = (
            expected_mtime_ns.get(token_key)
            if isinstance(expected_mtime_ns, Mapping)
            else expected_mtime_ns
        )
        if required is not None and path.stat().st_mtime_ns < required:
            stale.append(path.name)
    if missing:
        raise RuntimeError(
            "missing RemoteDesktop restore token(s) "
            f"{', '.join(missing)} under {token_dir}; approve Share + Remember / "
            "Allow remote interaction during portal-token-warmup"
        )
    if stale:
        raise RuntimeError(
            "RemoteDesktop restore token(s) not refreshed by this warmup: "
            f"{', '.join(stale)}; later cells may prompt again"
        )


REMOTE_DESKTOP_PERSISTENCE_VERSION = 2


def remote_desktop_portal_version(
    *,
    env: Mapping[str, str] | None = None,
    run: Callable[..., subprocess.CompletedProcess[str]] = subprocess.run,
) -> tuple[int | None, str]:
    """Read the live portal's RemoteDesktop interface version, strictly."""
    command = [
        "gdbus",
        "call",
        "--session",
        "--dest",
        "org.freedesktop.portal.Desktop",
        "--object-path",
        "/org/freedesktop/portal/desktop",
        "--method",
        "org.freedesktop.DBus.Properties.Get",
        "org.freedesktop.portal.RemoteDesktop",
        "version",
    ]
    merged_env = os.environ.copy()
    if env is not None:
        merged_env.update(env)
        for key, value in env.items():
            if value == "":
                merged_env.pop(key, None)
    try:
        result = run(
            command,
            text=True,
            capture_output=True,
            timeout=15,
            check=False,
            env=merged_env,
        )
    except (OSError, subprocess.SubprocessError) as error:
        return None, str(error)
    stdout = result.stdout or ""
    stderr = result.stderr or ""
    if result.returncode != 0:
        return None, (stderr.strip() or stdout.strip() or f"exit {result.returncode}")
    if stderr.strip():
        return None, f"unexpected Properties.Get stderr: {stderr.strip()}"
    match = re.fullmatch(r"\(<uint32 ([0-9]+)>,\)\s*", stdout)
    if match is None:
        return None, f"unexpected Properties.Get response: {stdout.strip() or '(empty)'}"
    version = int(match.group(1))
    if version == 0:
        return None, "unexpected Properties.Get RemoteDesktop version 0"
    return version, ""


def verify_linux_portal_warmup(
    *,
    portal_version: int | None,
    env: Mapping[str, str],
    live_reuse_output: str,
    expected_mtime_ns: Mapping[str, int] | int | None = None,
) -> str:
    """Fail closed unless the fresh grant is active and its capability evidence is valid."""
    if portal_version is None:
        raise RuntimeError(
            "could not verify org.freedesktop.portal.RemoteDesktop version; capability unknown"
        )
    if not (
        re.search(r"(?m)^Wayland portal grant: granted\s*$", live_reuse_output)
        and re.search(r"(?m)^Session helper: running\s*$", live_reuse_output)
    ):
        raise RuntimeError(
            "noninteractive preflight did not verify the newly granted session is still active"
        )
    if portal_version == 1:
        return (
            "hard PASS (live-only): RemoteDesktop v1; newly granted session remains active "
            "under noninteractive preflight"
        )
    if portal_version < REMOTE_DESKTOP_PERSISTENCE_VERSION:
        raise RuntimeError(f"unsupported RemoteDesktop version {portal_version}")
    assert_linux_portal_tokens_captured(env, expected_mtime_ns=expected_mtime_ns)
    return (
        f"hard PASS (persisted): RemoteDesktop v{portal_version}; fresh restore token and "
        "newly granted active session verified"
    )


# Calls WaylandPortalAccess.request, the same operation as `spectre permissions request`: one
# RemoteDesktop grant, restore token stored, session helper left running for later cells.
WAYLAND_PORTAL_WARMUP_TASK = ":recording:requestWaylandPortalGrant"
WAYLAND_PORTAL_PREFLIGHT_TASK = ":recording:checkWaylandPortalGrant"
# spectre-wayland-helper waits this long for each portal Response during the warmup.
WAYLAND_PORTAL_RESPONSE_TIMEOUT_SECONDS = 60
LINUX_SEAT_ENV_KEYS: tuple[str, ...] = (
    "XDG_RUNTIME_DIR",
    "WAYLAND_DISPLAY",
    "DISPLAY",
    "XAUTHORITY",
    "DBUS_SESSION_BUS_ADDRESS",
)


def _newest(paths: Sequence[Path]) -> Path | None:
    best: tuple[int, Path] | None = None
    for path in paths:
        try:
            mtime = path.stat().st_mtime_ns
        except OSError:
            continue
        if best is None or mtime > best[0]:
            best = (mtime, path)
    return best[1] if best else None


def _x11_display_number(name: str) -> int | None:
    if not name.startswith("X"):
        return None
    try:
        return int(name[1:])
    except ValueError:
        return None


def parse_xauthority_displays(data: bytes) -> list[str]:
    """Display numbers named by an Xauthority file, in file order, without duplicates.

    Each entry is: family (u16), then address, display number, auth name and auth data,
    each as a big-endian u16 length plus bytes. A truncated file stops the scan.
    """
    displays: list[str] = []
    offset = 0

    def take() -> bytes | None:
        nonlocal offset
        if offset + 2 > len(data):
            return None
        size = int.from_bytes(data[offset : offset + 2], "big")
        start = offset + 2
        if start + size > len(data):
            return None
        offset = start + size
        return data[start:offset]

    while offset + 2 <= len(data):
        offset += 2  # family
        fields = [take() for _ in range(4)]
        if any(value is None for value in fields):
            break
        number = (fields[1] or b"").decode("ascii", errors="replace")
        if number and number not in displays:
            displays.append(number)
    return displays


def _xwayland_display_for_cookie(cookie: Path, uid: int, proc_root: Path) -> str | None:
    """The display of this user's Xwayland process that was started with `-auth <cookie>`.

    mutter writes its Xwayland cookie with an empty display number (valid for any display),
    so the cookie alone cannot name the seat's display. The Xwayland command line can.
    """
    root = Path(proc_root)
    try:
        entries = [entry for entry in root.iterdir() if entry.name.isdigit()]
    except OSError:
        return None
    for entry in entries:
        try:
            if entry.stat().st_uid != uid:
                continue
            raw = (entry / "cmdline").read_bytes()
        except OSError:
            continue
        args = [arg.decode("utf-8", errors="replace") for arg in raw.split(b"\0") if arg]
        if not args or Path(args[0]).name != "Xwayland":
            continue
        auth_files = [args[i + 1] for i, arg in enumerate(args[:-1]) if arg == "-auth"]
        if not any(Path(path) == Path(cookie) for path in auth_files):
            continue
        for arg in args[1:]:
            if re.fullmatch(r":\d+", arg):
                return arg
    return None


def _seat_x_display(
    cookie: Path | None,
    x11_socket_dir: Path,
    *,
    uid: int | None = None,
    proc_root: Path = Path("/proc"),
) -> str | None:
    """The X display that belongs to this seat, or None when it cannot be told apart.

    Prefer the display number mutter wrote into the user's Xwayland cookie: the lowest
    global socket may be a greeter or another user's server, which rejects this cookie.
    When the cookie names no display (mutter writes an empty one), ask the user's own
    Xwayland process that uses the cookie. A lone socket is the last resort.
    """
    socket_dir = Path(x11_socket_dir)
    sockets = {
        number
        for number in (
            _x11_display_number(entry.name)
            for entry in (socket_dir.iterdir() if socket_dir.is_dir() else [])
        )
        if number is not None
    }
    if cookie is not None:
        try:
            named = parse_xauthority_displays(cookie.read_bytes())
        except OSError:
            named = []
        for number in named:
            if number.isdigit() and int(number) in sockets:
                return f":{int(number)}"
        if uid is not None:
            from_process = _xwayland_display_for_cookie(cookie, uid, proc_root)
            if from_process:
                return from_process
    if len(sockets) == 1:
        return f":{next(iter(sockets))}"
    return None


def is_linux_graphical_login_seat(
    environ: Mapping[str, str],
    *,
    uid: int | None = None,
    x11_socket_dir: Path = Path("/tmp/.X11-unix"),
    proc_root: Path = Path("/proc"),
    authorize_x11: Callable[[Mapping[str, str]], bool] | None = None,
    process_uid: Callable[[Path], int] | None = None,
) -> bool:
    """Prove that display handles belong to an accessible logged-in Wayland or Xorg seat."""
    runtime = environ.get("XDG_RUNTIME_DIR", "").strip()
    wayland = environ.get("WAYLAND_DISPLAY", "").strip()
    if runtime and wayland and (Path(runtime) / wayland).exists():
        return True

    display = environ.get("DISPLAY", "").strip()
    match = re.fullmatch(r":(\d+)(?:\.\d+)?", display)
    if match is None or not (Path(x11_socket_dir) / f"X{int(match.group(1))}").exists():
        return False
    if uid is None:
        getuid = getattr(os, "getuid", None)
        if getuid is None:
            return False
        uid = int(getuid())
    try:
        entries = list(Path(proc_root).iterdir())
    except OSError:
        return False
    expected_display = f":{int(match.group(1))}"
    for entry in entries:
        if not entry.name.isdigit():
            continue
        try:
            # Xorg may retain root privileges on a genuine login seat. Other users' Xorg
            # processes remain unrelated even if they happen to use the same display number.
            owner = (process_uid or (lambda path: path.stat().st_uid))(entry)
            if owner not in {0, uid}:
                continue
            raw = (entry / "cmdline").read_bytes()
        except OSError:
            continue
        argv = [part.decode("utf-8", errors="replace") for part in raw.split(b"\0") if part]
        if not argv or Path(argv[0]).name not in {"X", "Xorg"}:
            continue
        if any(_normalize_local_x_display(arg) == expected_display for arg in argv):
            return (authorize_x11 or _can_access_x11_display)(environ)
    return False


def _normalize_local_x_display(value: str) -> str | None:
    match = re.fullmatch(r":(\d+)(?:\.\d+)?", value)
    return f":{int(match.group(1))}" if match else None


def _can_access_x11_display(environ: Mapping[str, str]) -> bool:
    """Ask the installed X11 tooling to complete authentication; do not add a dependency."""
    executable = shutil.which("xdpyinfo", path=environ.get("PATH"))
    if executable is None:
        return False
    try:
        completed = subprocess.run(
            [executable, "-display", environ["DISPLAY"]],
            env=dict(environ),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=5,
            check=False,
        )
    except (KeyError, OSError, subprocess.TimeoutExpired):
        return False
    return completed.returncode == 0


def discover_linux_seat_env(
    environ: Mapping[str, str] | None = None,
    *,
    uid: int | None = None,
    run_user_root: Path = Path("/run/user"),
    x11_socket_dir: Path = Path("/tmp/.X11-unix"),
    proc_root: Path = Path("/proc"),
) -> dict[str, str]:
    """Seat variables an SSH shell lacks but the logged-in GNOME Wayland seat provides.

    Returns only keys that are missing (or, for XAUTHORITY, point at no file), so values the
    operator exported win. Without a `wayland-*` socket in the runtime dir there is no
    Wayland seat to reach and nothing is returned, which keeps X11 and headless hosts
    unchanged. XAUTHORITY comes from mutter's `.mutter-Xwaylandauth.*`; without it Xwayland
    answers `Authorization required` and AWT cannot open `DISPLAY`. DISPLAY is the display
    that cookie names, else the display of the user's Xwayland process started with that
    cookie, else the only X socket; with several sockets and no match it stays unset.
    """
    env = os.environ if environ is None else environ

    def present(key: str) -> str:
        return (env.get(key) or "").strip()

    if uid is None:
        getuid = getattr(os, "getuid", None)
        if getuid is None:
            return {}
        uid = int(getuid())
    runtime_dir = Path(present("XDG_RUNTIME_DIR") or Path(run_user_root) / str(uid))
    if not runtime_dir.is_dir():
        return {}

    found: dict[str, str] = {}
    wayland_display = present("WAYLAND_DISPLAY")
    if not wayland_display:
        sockets = sorted(
            entry.name
            for entry in runtime_dir.glob("wayland-*")
            if not entry.name.endswith(".lock")
        )
        if not sockets:
            return {}
        wayland_display = "wayland-0" if "wayland-0" in sockets else sockets[0]
        found["WAYLAND_DISPLAY"] = wayland_display
    elif not (runtime_dir / wayland_display).exists():
        return {}
    if not present("XDG_RUNTIME_DIR"):
        found["XDG_RUNTIME_DIR"] = str(runtime_dir)

    cookie = _newest(list(runtime_dir.glob(".mutter-Xwaylandauth.*")))
    display = present("DISPLAY")
    if not display:
        discovered = _seat_x_display(cookie, x11_socket_dir, uid=uid, proc_root=proc_root)
        if discovered:
            display = discovered
            found["DISPLAY"] = display

    xauthority = present("XAUTHORITY")
    if display and cookie is not None and not (xauthority and Path(xauthority).is_file()):
        found["XAUTHORITY"] = str(cookie)

    bus = runtime_dir / "bus"
    if not present("DBUS_SESSION_BUS_ADDRESS") and bus.exists():
        found["DBUS_SESSION_BUS_ADDRESS"] = f"unix:path={bus}"

    # Stable order for logs.
    return {key: found[key] for key in LINUX_SEAT_ENV_KEYS if key in found}


def apply_linux_seat_env(
    environ: MutableMapping[str, str] | None = None,
    **discover_kwargs: Any,
) -> dict[str, str]:
    """Write [discover_linux_seat_env] into the mapping (default os.environ); return what changed."""
    target: MutableMapping[str, str] = os.environ if environ is None else environ
    found = discover_linux_seat_env(target, **discover_kwargs)
    target.update(found)
    return found


def wayland_portal_warmup_command(gradle: str) -> list[str]:
    """Warmup runs in a fresh Gradle JVM.

    A long-lived daemon can keep the environment of an earlier client, so a freshly
    exported SPECTRE_WAYLAND_RESTORE_TOKEN_DIR or seat variable may not reach the
    JavaExec. A private JVM also keeps the cell serial: no other build shares its
    classloaders (a parallel `:agent:test` once broke the portal reader thread).
    """
    return [
        gradle,
        "--no-daemon",
        WAYLAND_PORTAL_WARMUP_TASK,
        f"-PwaylandGrantTimeoutSeconds={WAYLAND_PORTAL_RESPONSE_TIMEOUT_SECONDS}",
        "--console=plain",
    ]


def wayland_portal_preflight_command(gradle: str) -> list[str]:
    """Check the warmup's live session in a fresh JVM without invoking request()."""
    return [
        gradle,
        "--no-daemon",
        WAYLAND_PORTAL_PREFLIGHT_TASK,
        "--console=plain",
    ]


def portal_warmup_operator_banner() -> str:
    """Live cue printed before warmup. Helper stderr only reaches the log after the cell."""
    rule = "=" * 78
    return "\n".join(
        [
            "",
            rule,
            "portal-token-warmup: ACTION REQUIRED ON THE SEAT",
            rule,
            "A Share / Allow remote interaction dialog opens on the logged-in desktop.",
            "Select the whole screen, tick Remember, and click Share.",
            f"Each portal step times out after {WAYLAND_PORTAL_RESPONSE_TIMEOUT_SECONDS}s.",
            "No dialog after ~10s? Open the Activities overview (Super key): GNOME may log",
            "'Failed to associate portal window with parent window' and leave the dialog",
            "behind other windows.",
            "This is the same grant as `spectre permissions request`. Later cells reuse it;",
            "window captures use GNOME Mutter window streams and open no dialog. Robot-backed",
            "cells stay under xvfb-run.",
            rule,
            "",
        ]
    )


def portal_warmup_failure_hint(log_text: str) -> str | None:
    """Operator hint for a failed warmup, or None when the log shows no seat problem."""
    text = log_text or ""
    if "Authorization required" in text or "Can't connect to X11 window server" in text:
        return (
            "the JVM could not open the seat X display: run on the GNOME Wayland seat's "
            "user, and check DISPLAY plus XAUTHORITY (/run/user/<uid>/.mutter-Xwaylandauth.*)"
        )
    if (
        "waiting for Response signal" in text
        or "Failed to associate portal window" in text
    ):
        return (
            "the portal dialog was not answered in time: it may be hidden behind other "
            "windows (open the Activities overview) or GNOME failed to associate it with "
            "the Spectre window; re-run and approve Share + Remember for the whole screen"
        )
    return None


MUTTER_VIRTUAL_MONITOR_SCRIPT = Path(__file__).resolve().parent / "mutter_virtual_monitor.py"
SEAT_MONITOR_QUERY_TIMEOUT_SECONDS = 15
# The keeper waits up to 10s for Mutter to list the new monitor; leave room for D-Bus start-up.
SEAT_MONITOR_HOLD_TIMEOUT_SECONDS = 30
SEAT_MONITOR_CLOSE_TIMEOUT_SECONDS = 10
SEAT_MONITOR_FIXES = (
    "connect a display or a dummy HDMI plug to the machine, or connect to the seat over "
    "RDP (gnome-remote-desktop adds a monitor), then re-run"
)


def _parse_json_line(text: str, what: str) -> dict[str, Any]:
    for line in (text or "").splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            value = json.loads(line)
        except ValueError:
            continue
        if isinstance(value, dict):
            return value
    raise RuntimeError(f"{what}: no JSON in output {(text or '').strip()[:200]!r}")


def parse_mutter_monitor_query(text: str) -> list[dict[str, str]]:
    """Monitors from `mutter_virtual_monitor.py query`. Raises RuntimeError on any error."""
    payload = _parse_json_line(text, "Mutter monitor query")
    if "error" in payload:
        raise RuntimeError(f"Mutter monitor query failed: {payload['error']}")
    monitors = payload.get("monitors")
    if not isinstance(monitors, list):
        raise RuntimeError(f"Mutter monitor query: no monitors list in {payload!r}")
    return [dict(monitor) for monitor in monitors]


def parse_virtual_monitor_ready(text: str) -> dict[str, str]:
    """The monitor from the first line of `mutter_virtual_monitor.py hold`, or RuntimeError."""
    payload = _parse_json_line(text, "Mutter virtual monitor")
    if payload.get("ready") is not True or not isinstance(payload.get("monitor"), dict):
        raise RuntimeError(str(payload.get("error") or f"not ready: {payload!r}"))
    return dict(payload["monitor"])


def describe_monitor(monitor: Mapping[str, str]) -> str:
    return (
        f"{monitor.get('connector', '?')} ({monitor.get('vendor', '?')} "
        f"{monitor.get('product', '?')} serial {monitor.get('serial', '?')})"
    )


def no_seat_monitor_failure(detail: str) -> str:
    """Cell detail when GNOME has no monitor and the smoke could not add a virtual one."""
    return (
        "GNOME reports no monitor on this seat, so screen capture has nothing to record, and "
        f"the smoke could not add a Mutter virtual monitor ({detail}). Fix: {SEAT_MONITOR_FIXES}"
    )


def virtual_monitor_warmup_hint(monitor: Mapping[str, str]) -> str:
    """Why the warmup can prompt again when it runs on a virtual monitor this run created."""
    return (
        f"this run added virtual monitor {describe_monitor(monitor)}. The portal restore "
        "token names one monitor by vendor:product:serial, and Mutter gives every new virtual "
        "monitor a new serial, so a token saved on another monitor shows the Share dialog "
        "again, and nobody can answer it on a seat with no display. For unattended runs, give "
        "the seat a monitor whose identity stays the same (a display, a dummy HDMI plug, or a "
        "virtual monitor kept for the whole login session) and approve the dialog once; see "
        "docs/RELEASE-SMOKE.md"
    )


def wayland_x11_fallback_failure(virtual_monitor: Mapping[str, str] | None) -> str:
    """host-native-recording detail on a Wayland seat when portal-token-warmup did not pass.

    Without a grant the cell would fall back to the X11 smoke on the Wayland seat. There JDK
    Robot captures the screen through its own portal ScreenCast request, which opens another
    Share dialog and waits for it until the cell times out (or, with no monitor, returns
    black frames). That result says nothing about Spectre's Wayland recording.
    """
    where = (
        f" on virtual monitor {describe_monitor(virtual_monitor)}"
        if virtual_monitor is not None
        else ""
    )
    return (
        f"not run: portal-token-warmup did not pass{where}, and the X11 fallback on this "
        "Wayland seat captures through JDK Robot's own portal ScreenCast request, which waits "
        "for a Share dialog that nobody may answer. Fix portal-token-warmup first"
    )


def session_helper_pids(
    helper: Path, *, uid: int | None = None, proc_root: Path = Path("/proc")
) -> list[int]:
    """PIDs of `<helper> --session` processes of this user.

    The helper path is this run's private copy under the smoke out dir, so a match was
    started by an earlier smoke run in the same checkout, never by another tool.
    """
    if uid is None:
        uid = os.getuid()
    root = Path(proc_root)
    try:
        entries = [entry for entry in root.iterdir() if entry.name.isdigit()]
    except OSError:
        return []
    found: list[int] = []
    for entry in entries:
        try:
            if entry.stat().st_uid != uid:
                continue
            raw = (entry / "cmdline").read_bytes()
        except OSError:
            continue
        args = [arg.decode("utf-8", errors="replace") for arg in raw.split(b"\0") if arg]
        if len(args) >= 2 and Path(args[0]) == Path(helper) and "--session" in args[1:]:
            found.append(int(entry.name))
    return sorted(found)


def stop_session_helpers(helper: Path, *, timeout: float = 5.0) -> list[int]:
    """SIGTERM this checkout's long-lived Wayland session helper; SIGKILL if it lingers.

    The helper holds a portal stream on one monitor. When that monitor goes away the stream
    is dead, but the helper keeps serving its socket, and the next warmup fails with
    `gst-launch exited with status 255`. A new helper opens a fresh portal session.
    """
    pids = session_helper_pids(helper)
    for pid in pids:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            pass
    deadline = time.monotonic() + timeout
    alive = list(pids)
    while alive and time.monotonic() < deadline:
        time.sleep(0.1)
        alive = [pid for pid in alive if pid in session_helper_pids(helper)]
    for pid in alive:
        try:
            os.kill(pid, signal.SIGKILL)
        except OSError:
            pass
    return pids


@dataclass
class SeatMonitorStatus:
    """Outcome of [SeatMonitorGuard.ensure].

    monitors: Mutter's monitors before the guard acted, or None when Mutter could not be
    asked (not GNOME, no PyGObject). Then the guard changes nothing.
    created: the virtual monitor the guard added for this run.
    error: set when there is no monitor and none could be added. Capture cells must fail.
    """

    monitors: list[dict[str, str]] | None
    created: dict[str, str] | None = None
    error: str | None = None
    note: str = ""


class SeatMonitorGuard:
    """Keep a Mutter virtual monitor alive for the run when the GNOME seat has none.

    The monitor lives as long as the `mutter_virtual_monitor.py hold` child. The child
    reads its stdin pipe and stops at EOF, so the monitor also goes away when this process
    dies without running [close].
    """

    def __init__(self, keeper_argv: Sequence[str] | None = None) -> None:
        self._keeper = list(keeper_argv or [sys.executable, str(MUTTER_VIRTUAL_MONITOR_SCRIPT)])
        self._proc: subprocess.Popen[bytes] | None = None
        self._helper: Path | None = None
        self._log_path: Path | None = None

    def __enter__(self) -> SeatMonitorGuard:
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def _log(self, text: str) -> None:
        if self._log_path is None:
            return
        try:
            self._log_path.parent.mkdir(parents=True, exist_ok=True)
            with self._log_path.open("a", encoding="utf-8") as handle:
                handle.write(text.rstrip() + "\n")
        except OSError:
            pass

    def ensure(
        self,
        *,
        helper: Path,
        log_path: Path | None = None,
        env: Mapping[str, str] | None = None,
    ) -> SeatMonitorStatus:
        self._helper = Path(helper)
        self._log_path = log_path
        child_env = dict(os.environ if env is None else env)
        try:
            query = subprocess.run(
                [*self._keeper, "query"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=SEAT_MONITOR_QUERY_TIMEOUT_SECONDS,
                env=child_env,
                check=False,
            )
            output = query.stdout.decode("utf-8", errors="replace")
            self._log(f"$ {' '.join(self._keeper)} query\n{output}")
            monitors = parse_mutter_monitor_query(output)
        except (OSError, subprocess.TimeoutExpired, RuntimeError) as error:
            return SeatMonitorStatus(monitors=None, note=f"seat monitor check skipped: {error}")
        if monitors:
            return SeatMonitorStatus(
                monitors=monitors,
                note="seat monitors: " + ", ".join(describe_monitor(m) for m in monitors),
            )

        stale = stop_session_helpers(self._helper)
        if stale:
            self._log(f"stopped stale session helper(s) {stale}: their monitor is gone")
        try:
            created = self._start_hold(child_env)
        except RuntimeError as error:
            self._log(f"virtual monitor failed: {error}")
            self.close()
            return SeatMonitorStatus(monitors=[], error=no_seat_monitor_failure(str(error)))
        return SeatMonitorStatus(
            monitors=[],
            created=created,
            note=(
                "seat has no monitor: added Mutter virtual monitor "
                f"{describe_monitor(created)} for this run"
            ),
        )

    def _start_hold(self, env: Mapping[str, str]) -> dict[str, str]:
        import selectors  # noqa: PLC0415 - the guard only runs on Linux seats

        stderr: Any = subprocess.DEVNULL
        if self._log_path is not None:
            self._log_path.parent.mkdir(parents=True, exist_ok=True)
            stderr = self._log_path.open("ab")
        try:
            self._proc = subprocess.Popen(
                [*self._keeper, "hold"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=stderr,
                env=dict(env),
            )
        except OSError as error:
            raise RuntimeError(f"cannot start {self._keeper}: {error}") from error
        finally:
            if stderr is not subprocess.DEVNULL:
                stderr.close()
        assert self._proc.stdout is not None
        selector = selectors.DefaultSelector()
        selector.register(self._proc.stdout, selectors.EVENT_READ)
        line = b""
        deadline = time.monotonic() + SEAT_MONITOR_HOLD_TIMEOUT_SECONDS
        try:
            while not line.endswith(b"\n"):
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not selector.select(remaining):
                    raise RuntimeError(
                        "no answer from the virtual monitor keeper in "
                        f"{SEAT_MONITOR_HOLD_TIMEOUT_SECONDS}s"
                    )
                chunk = os.read(self._proc.stdout.fileno(), 4096)
                if not chunk:
                    break
                line += chunk
        finally:
            selector.close()
        text = line.decode("utf-8", errors="replace")
        self._log(f"$ {' '.join(self._keeper)} hold\n{text}")
        return parse_virtual_monitor_ready(text)

    def close(self) -> None:
        """Stop the session helper that streams from the virtual monitor, then remove it."""
        proc, self._proc = self._proc, None
        if proc is None:
            return
        if self._helper is not None and proc.poll() is None:
            stop_session_helpers(self._helper)
        try:
            if proc.stdin is not None:
                proc.stdin.close()
        except OSError:
            pass
        try:
            proc.wait(timeout=SEAT_MONITOR_CLOSE_TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired:
            proc.terminate()
            try:
                proc.wait(timeout=SEAT_MONITOR_CLOSE_TIMEOUT_SECONDS)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        if proc.stdout is not None:
            proc.stdout.close()


def linux_toolchain_path(environ: Mapping[str, str] | None = None) -> str:
    """PATH that includes rustup/cargo for non-login SSH and xvfb-run children.

    Login shells source ~/.cargo/env. Release-smoke is started from a non-login
    SSH session whose PATH is /usr/bin:..., so `:recording:buildWaylandHelper`
    dies with "command 'cargo'" when `--rerun-tasks` rebuilds the helper.
    """
    overlay = dict(environ or {})
    current = overlay.get("PATH", os.environ.get("PATH", ""))
    parts = [p for p in current.split(os.pathsep) if p]
    cargo_home_raw = overlay.get("CARGO_HOME") or os.environ.get("CARGO_HOME")
    cargo_home = Path(cargo_home_raw) if cargo_home_raw else Path.home() / ".cargo"
    cargo_bin = cargo_home / "bin"
    if cargo_bin.is_dir() and str(cargo_bin) not in parts:
        parts.insert(0, str(cargo_bin))
    return os.pathsep.join(parts)


def apply_linux_toolchain_path(
    environ: MutableMapping[str, str] | None = None,
) -> str:
    """Write [linux_toolchain_path] into PATH on the given mapping (default os.environ)."""
    target: MutableMapping[str, str] = os.environ if environ is None else environ
    target["PATH"] = linux_toolchain_path(target)
    return target["PATH"]


def xvfb_prefix(system: str | None = None) -> list[str]:
    system = system or platform.system()
    if system == "Linux" and not os.environ.get("DISPLAY", "").strip():
        if _which("xvfb-run"):
            return ["xvfb-run", "-a"]
    return []


def robot_xvfb_prefix(system: str | None = None) -> list[str]:
    """Always wrap JBR/AWT Robot cells in Xvfb on Linux.

    Unlike [xvfb_prefix], this ignores an inherited seated DISPLAY. Helper
    ScreenCast restore tokens do not cover Robot / Remote Desktop, so Robot
    cells must not reuse the compositor seat after portal warmup.
    """
    system = system or platform.system()
    if system == "Linux" and _which("xvfb-run"):
        return ["xvfb-run", "-a"]
    return []


def robot_xvfb_unavailable_reason(system: str | None = None) -> str | None:
    """Hard-fail reason when Linux Robot cells cannot leave the compositor seat."""
    system = system or platform.system()
    if system != "Linux":
        return None
    if _which("xvfb-run"):
        return None
    return (
        "xvfb-run is required for JBR Robot cells on Linux; running them on a "
        "seated Wayland display pops a new ScreenCast/Remote Desktop dialog per JVM"
    )


def host_cli_package_target(system: str | None = None, machine: str | None = None) -> str:
    system = system or platform.system()
    machine = machine or platform.machine()
    if system == "Darwin":
        return "MacosArm64" if machine in ("arm64", "aarch64") else "MacosX64"
    if system == "Linux":
        return "LinuxX64"
    if system == "Windows":
        return "WindowsX64"
    raise RuntimeError(f"unsupported host for CLI packaging: {system}/{machine}")


def assert_mcp_fixture_e2e_executed(root: Path) -> None:
    """Fail closed if DaemonFixture MCP e2e did not execute attach/op/detach.

    JUnit assumption-skips still yield Gradle exit 0; tools/list-only is not enough for
    hard mcp-sdk-flow pass after #414. Looks for the MCP fixture testcase in
    cli/build/test-results/test/TEST-*.xml and rejects skipped/failed runs.
    """
    results_dir = root / "cli" / "build" / "test-results" / "test"
    if not results_dir.is_dir():
        raise RuntimeError(
            f"MCP e2e test results missing under {results_dir} (Gradle did not write JUnit XML)"
        )
    xml_files = sorted(results_dir.glob("TEST-*.xml"))
    if not xml_files:
        raise RuntimeError(f"MCP e2e produced no TEST-*.xml under {results_dir}")
    found_mcp = False
    for path in xml_files:
        try:
            raw = path.read_text(encoding="utf-8", errors="replace")
        except OSError as exc:
            raise RuntimeError(f"unable to read {path}: {exc}") from exc
        if "MCP stdio drives" not in raw:
            continue
        found_mcp = True
        if "<skipped" in raw:
            raise RuntimeError(
                "MCP fixture e2e was skipped (assumption); hard pass requires "
                "attach→op→detach on a headed display (Windows also needs "
                "-Pspectre.agent.attachE2e.allowWindows=true)"
            )
        # failures/errors attributes on testsuite
        for attr in ("failures", "errors"):
            match = re.search(rf'{attr}="(\d+)"', raw)
            if match and int(match.group(1)) > 0:
                raise RuntimeError(
                    f"MCP fixture e2e reported {attr}={match.group(1)} in {path.name}"
                )
        break
    if not found_mcp:
        raise RuntimeError(f"MCP fixture e2e testcase not found in JUnit XML under {results_dir}")


_COMPOSE_AUTOMATOR_KT = Path(
    "core/src/main/kotlin/dev/sebastiano/spectre/core/ComposeAutomator.kt"
)
_MOVE_TO_FUN = re.compile(
    r"^\s*(?:public\s+)?(?:suspend\s+)?fun\s+moveTo\s*\(",
    re.MULTILINE,
)
_MOVE_BY_FUN = re.compile(
    r"^\s*(?:public\s+)?(?:suspend\s+)?fun\s+moveBy\s*\(",
    re.MULTILINE,
)


def pointer_move_api_skip_reason(root: Path) -> str | None:
    """Hard N/A until ComposeAutomator exposes moveTo/moveBy (#433)."""
    path = Path(root) / _COMPOSE_AUTOMATOR_KT
    if not path.is_file():
        return "ComposeAutomator.kt missing; cannot prove #433 pointer-move verbs"
    text = path.read_text(encoding="utf-8")
    missing: list[str] = []
    if _MOVE_TO_FUN.search(text) is None:
        missing.append("moveTo")
    if _MOVE_BY_FUN.search(text) is None:
        missing.append("moveBy")
    if not missing:
        return None
    return "ComposeAutomator." + "/".join(missing) + " not shipped (#433)"


def assert_pointer_move_live_executed(root: Path) -> None:
    """Fail closed if PointerMoveLive validation was skipped or never ran.

    Gradle --tests can exit 0 when JUnit assumptions skip every method. Hard
    pointer-move pass requires the live hover test to actually execute.
    """
    results_dir = root / "sample-desktop" / "build" / "test-results" / "validationTest"
    if not results_dir.is_dir():
        raise RuntimeError(
            f"pointer-move test results missing under {results_dir} "
            "(Gradle did not write validationTest JUnit XML)"
        )
    xml_files = sorted(results_dir.glob("TEST-*.xml"))
    if not xml_files:
        raise RuntimeError(f"pointer-move produced no TEST-*.xml under {results_dir}")
    found = False
    for path in xml_files:
        try:
            raw = path.read_text(encoding="utf-8", errors="replace")
        except OSError as exc:
            raise RuntimeError(f"unable to read {path}: {exc}") from exc
        if "PointerMoveLive" not in raw:
            continue
        found = True
        if "<skipped" in raw:
            raise RuntimeError(
                "PointerMoveLive validation was skipped (assumption); hard pass "
                "requires a headed display and shipped moveTo/moveBy (#433)"
            )
        for attr in ("failures", "errors"):
            match = re.search(rf'{attr}="(\d+)"', raw)
            if match and int(match.group(1)) > 0:
                raise RuntimeError(
                    f"PointerMoveLive reported {attr}={match.group(1)} in {path.name}"
                )
        break
    if not found:
        raise RuntimeError(
            f"PointerMoveLive testcase not found in JUnit XML under {results_dir}"
        )


# --- Experimental desktop input coordination (#459 release gate) ---------------------------------

# The coordinator's own deterministic + forked-process tests are the automated proof for each
# gate bullet in docs/RELEASE-SMOKE.md. They do not need a display, so the cells stay hard on
# every OS. A missing test source means the experimental surface was removed or moved, which is a
# regression the smoke must surface (mirrors pointer_move_api_skip_reason).
_INPUT_COORDINATOR_SERVER_TEST_SOURCE = Path(
    "input-coordinator-server/src/test/kotlin/dev/sebastiano/spectre/input/server/"
    "LocalCoordinatorServerTest.kt"
)
_INPUT_ISOLATION_TEST_SOURCE = Path(
    "testing/src/test/kotlin/dev/sebastiano/spectre/testing/InputIsolationLifecycleTest.kt"
)


def input_coordination_missing_surface(root: Path) -> str | None:
    """Detail for a coordination cell whose proof source is gone, else None.

    Absence is a **fail**, never a reasoned `n/a`. [hard_failures] ignores a reasoned `n/a`, so
    returning one here would let deleting or renaming a single test file turn all six coordination
    cells green-by-omission and still print "ALL HARD SCENARIOS PASSED" — the whole gate defeated
    by a rename. Legitimately dropping the feature means affirmatively re-scoping the release:
    remove the IDs from [REQUIRED_SCENARIO_IDS] and update docs/RELEASE-SMOKE.md, which is a
    reviewable change rather than a silent one.
    """
    for source in (_INPUT_COORDINATOR_SERVER_TEST_SOURCE, _INPUT_ISOLATION_TEST_SOURCE):
        if not (Path(root) / source).is_file():
            return (
                f"experimental input coordination proof missing ({source.name}); this is a "
                "failure, not a skip: if the surface was genuinely removed or graduated, "
                "re-scope the release by dropping the input-coord-* IDs from "
                "REQUIRED_SCENARIO_IDS and updating docs/RELEASE-SMOKE.md"
            )
    return None


def assert_junit_testcases_passed(
    results_dir: Path,
    *,
    needles: Sequence[str],
    cell: str,
) -> None:
    """Fail closed unless every named JUnit testcase actually executed and passed.

    Gradle `--tests` exits 0 when a filter matches nothing or when every method assumption-skips,
    so a hard coordination pass must prove the specific testcase ran (present, not `<skipped/>`,
    and its testsuite reported no failures/errors). Mirrors assert_pointer_move_live_executed and
    assert_mcp_fixture_e2e_executed.
    """
    results_dir = Path(results_dir)
    if not results_dir.is_dir():
        raise RuntimeError(
            f"{cell} test results missing under {results_dir} (Gradle did not write JUnit XML)"
        )
    xml_files = sorted(results_dir.glob("TEST-*.xml"))
    if not xml_files:
        raise RuntimeError(f"{cell} produced no TEST-*.xml under {results_dir}")
    for needle in needles:
        found = False
        for path in xml_files:
            try:
                raw = path.read_text(encoding="utf-8", errors="replace")
            except OSError as exc:
                raise RuntimeError(f"unable to read {path}: {exc}") from exc
            if needle not in raw:
                continue
            found = True
            if "<skipped" in raw:
                raise RuntimeError(
                    f"{cell} testcase '{needle}' was skipped (assumption); hard pass "
                    "requires the coordination test to execute"
                )
            for attr in ("failures", "errors"):
                match = re.search(rf'{attr}="(\d+)"', raw)
                if match and int(match.group(1)) > 0:
                    raise RuntimeError(
                        f"{cell} reported {attr}={match.group(1)} for '{needle}' in {path.name}"
                    )
            break
        if not found:
            raise RuntimeError(
                f"{cell} testcase '{needle}' not found in JUnit XML under {results_dir}"
            )


def headed_robot_missing_surface(root: Path) -> str | None:
    """Detail when the headed Robot contention e2e's sources are gone, else None.

    Same fail-closed rule as [input_coordination_missing_surface], and kept separate from it so a
    change to one proof cannot quietly re-colour the other's cells. Deleting the e2e does not fall
    back to the operator signature: the signature covers a *host* that cannot run the proof, not
    the proof ceasing to exist. Dropping the claim means re-scoping the release on purpose.
    """
    for source in (HEADED_ROBOT_TEST_SOURCE, HEADED_ROBOT_PROBE_SOURCE):
        if not (Path(root) / source).is_file():
            name = source.rsplit("/", maxsplit=1)[-1]
            return (
                f"headed two-JVM Robot contention proof missing ({name}); this is a failure, "
                "not a skip, and an operator signature does not substitute for a deleted test: "
                "if the surface was genuinely removed or graduated, re-scope the release by "
                "dropping input-coord-headed-robot from REQUIRED_SCENARIO_IDS and updating "
                "docs/RELEASE-SMOKE.md"
            )
    return None


def headed_robot_cell(
    evidence: str | None,
    automated: ScenarioResult | None = None,
    unavailable_reason: str | None = None,
    missing_surface: str | None = None,
) -> ScenarioResult:
    """Hard cell for the headed two-JVM Robot contention proof (#459, #484, #491).

    Four inputs, one precedence, and the order is the whole design:

    1. `missing_surface` — the e2e's sources are gone. Fail; nothing else is consulted.
    2. `automated` — the e2e actually ran on this host. Its verdict wins, and a **red** run wins
       over operator evidence too: a signature is a claim about a run nobody can re-read, and an
       observed interleave is a measurement. Letting the note outrank the measurement would put
       the escape hatch exactly where it must never be.
    3. `evidence` — nothing ran here, but an operator attests they ran it on a real desktop. The
       host's `unavailable_reason` is recorded alongside so the report says *why* automation was
       skipped rather than leaving a reader to assume it passed.
    4. Neither — **fail**, never a reasoned `n/a`. [hard_failures] deliberately ignores an `n/a`
       that carries a reason, so recording this as `n/a` would let the runner exit 0 and print
       "ALL HARD SCENARIOS PASSED" without the headed proof the release gate requires. The
       `input-coord-*` cells never fill this gap: they construct no RobotDriver and pass headless.
    """
    if missing_surface:
        return scenario_result(
            HEADED_ROBOT_SCENARIO_ID,
            name=HEADED_ROBOT_NAME,
            result=RESULT_FAIL,
            detail=missing_surface,
            hard=True,
        )
    recorded = (evidence or "").strip()
    if automated is not None:
        if automated.result == RESULT_PASS:
            detail = HEADED_ROBOT_AUTOMATED_DETAIL
            if recorded:
                detail = f"{detail}; operator evidence also recorded: {recorded}"
            return scenario_result(
                HEADED_ROBOT_SCENARIO_ID,
                name=HEADED_ROBOT_NAME,
                result=RESULT_PASS,
                seconds=automated.seconds,
                detail=detail,
                log=automated.log,
                hard=True,
            )
        detail = (
            "the automated headed two-JVM Robot contention proof "
            f"({HEADED_ROBOT_GRADLE_TASK}) went red on this host: {automated.detail}"
        )
        if recorded:
            detail = (
                f"{detail}. Operator evidence was also supplied ({recorded}) and does not "
                "override an observed failure."
            )
        return scenario_result(
            HEADED_ROBOT_SCENARIO_ID,
            name=HEADED_ROBOT_NAME,
            result=RESULT_FAIL,
            seconds=automated.seconds,
            detail=detail,
            log=automated.log,
            hard=True,
        )
    blocked = (unavailable_reason or "").strip()
    if recorded:
        detail = f"operator evidence: {recorded}"
        if blocked:
            detail = f"{detail} (the automated proof did not run here: {blocked})"
        return scenario_result(
            HEADED_ROBOT_SCENARIO_ID,
            name=HEADED_ROBOT_NAME,
            result=RESULT_PASS,
            detail=detail,
            hard=True,
        )
    detail = HEADED_ROBOT_MISSING_EVIDENCE
    if blocked:
        detail = f"{detail}. The automated proof did not run here: {blocked}"
    return scenario_result(
        HEADED_ROBOT_SCENARIO_ID,
        name=HEADED_ROBOT_NAME,
        result=RESULT_FAIL,
        detail=detail,
        hard=True,
    )


def packaged_cli_executable(root: Path, system: str | None = None, machine: str | None = None) -> Path:
    system = system or platform.system()
    machine = machine or platform.machine()
    if system == "Darwin":
        if machine in ("arm64", "aarch64"):
            return root / "cli/build/construo/macosArm64/Spectre.app/Contents/MacOS/spectre"
        return root / "cli/build/construo/macosX64/Spectre.app/Contents/MacOS/spectre"
    if system == "Linux":
        return root / "cli/build/construo/linuxX64/roast/spectre"
    if system == "Windows":
        roast = root / "cli/build/construo/windowsX64/roast"
        for name in ("spectre.exe", "Spectre.exe"):
            candidate = roast / name
            if candidate.is_file():
                return candidate
        return roast / "spectre.exe"
    raise RuntimeError(f"unsupported host for CLI executable: {system}")
