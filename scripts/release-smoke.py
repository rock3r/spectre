#!/usr/bin/env python3
"""Cross-platform baseline pre-release smoke (macOS / Linux).

Writes versioned machine-readable results under build/smoke/:
  - release-smoke.json   (schemaVersion report)
  - release-smoke.md     (Markdown results table)
  - <scenario-id>-<stamp>.log per step

Windows: use scripts/windows-release-smoke.ps1 from an interactive desktop
(especially for WGC). That entrypoint emits the same schemaVersion shape and
stable scenario IDs.

See docs/RELEASE-SMOKE.md and scripts/smoke_lib.py for scenario IDs.
"""
from __future__ import annotations

import argparse
import contextlib
import json
import os
import platform
import queue
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
from pathlib import Path

# Allow `python3 scripts/release-smoke.py` without installing a package.
sys.path.insert(0, str(Path(__file__).resolve().parent))

from smoke_lib import (  # noqa: E402
    GRADLE_STOP_MIN_TIMEOUT_SECONDS,
    GRADLE_STOP_TIMEOUT_SECONDS,
    HEADED_ROBOT_GRADLE_TASK,
    HEADED_ROBOT_NAME,
    HEADED_ROBOT_RESULTS_SUBPATH,
    HEADED_ROBOT_SCENARIO_ID,
    HEADED_ROBOT_TESTCASE,
    MACOS_TCC_BLOCKED_REASON,
    REQUIRED_SCENARIO_IDS,
    A11Y_ACCESSKIT_SCENARIO_IDS,
    RESULT_FAIL,
    RESULT_PASS,
    ScenarioResult,
    SeatMonitorGuard,
    apply_linux_seat_env,
    apply_linux_toolchain_path,
    assert_junit_testcases_passed,
    assert_accessibility_snapshot,
    assert_accessibility_limit_result,
    assert_mcp_fixture_e2e_executed,
    assert_pointer_move_live_executed,
    input_coordination_missing_surface,
    headed_robot_cell,
    headed_robot_missing_surface,
    WAYLAND_PORTAL_WARMUP_TOKEN_KEYS,
    linux_portal_token_path,
    linux_private_wayland_helper_path,
    stop_session_helpers,
    build_report,
    collect_preflight,
    configure_linux_display_mode,
    ensure_macos_screencapture_helper,
    fill_blocked_remaining,
    gradle_ui_force_args,
    hard_failures,
    host_cli_package_target,
    macos_tcc_skip_reason,
    packaged_cli_executable,
    pointer_move_api_skip_reason,
    portal_token_warmup_skip_reason,
    portal_warmup_failure_hint,
    portal_warmup_operator_banner,
    remote_desktop_portal_version,
    virtual_monitor_warmup_hint,
    wayland_x11_fallback_failure,
    prepare_linux_portal_token_env,
    probe_macos_accessibility,
    probe_macos_screen_recording,
    probe_macos_wrapping_screen_recording,
    require_macos_tcc,
    robot_xvfb_prefix,
    robot_xvfb_unavailable_reason,
    run_callable_scenario,
    run_command,
    run_scenario,
    scenario_result,
    utc_now_iso,
    validate_report,
    verify_linux_portal_warmup,
    wayland_portal_preflight_command,
    wayland_portal_warmup_command,
    write_json_report,
    write_markdown_report,
    wayland_restore_token_dir,
    xvfb_prefix,
)

ROOT = Path(__file__).resolve().parents[1]
LINUX_ACCESSIBILITY_ENABLE_NOTE = (
    "enabled Linux accessibility for this snapshot; restored the previous setting afterwards"
)
OUT = ROOT / "build" / "smoke"

# Default overall budget for a full baseline (seconds). Overridable via CLI.
DEFAULT_OVERALL_TIMEOUT = 7200

# Stable IDs are spelled out here as well as in smoke_lib so wiring checks catch accidental
# removal from this entrypoint: a11y-accesskit-macos, a11y-accesskit-windows,
# a11y-accesskit-linux.


def _accesskit_fixture_pid(ready_line: str) -> int:
    match = re.fullmatch(
        r"SPECTRE_ACCESSKIT_FIXTURE_READY(?:\s+.*)?\s+pid=([1-9]\d*)\s*",
        ready_line,
    )
    if match is None:
        raise ValueError(
            f"fixture readiness did not report a valid positive pid: {ready_line!r}"
        )
    return int(match.group(1))


def _assert_accessibility_cli_refusal(
    completed: subprocess.CompletedProcess[str],
) -> None:
    if completed.returncode != 5:
        raise AssertionError(
            f"default packaged CLI refusal must exit 5, got {completed.returncode}"
        )
    if completed.stdout != "":
        raise AssertionError("default packaged CLI refusal must leave stdout empty")
    if re.fullmatch(
        r"Spectre daemon error: AccessibilityDisabled: [^\r\n]+"
        r"(?:\r?\nHint: [^\r\n]+)?\r?\n?",
        completed.stderr,
    ) is None:
        raise AssertionError(
            f"unexpected default packaged CLI refusal stderr: {completed.stderr!r}"
        )


@contextlib.contextmanager
def _private_daemon_environment():
    parent = "/tmp" if os.name == "posix" else None
    directory = Path(tempfile.mkdtemp(prefix="sp-a11y-", dir=parent))
    if os.name == "posix":
        directory.chmod(0o700)
    try:
        yield {"SPECTRE_DAEMON_SOCKET_DIR": str(directory)}
    finally:
        shutil.rmtree(directory, ignore_errors=True)


def _read_process_line(process: subprocess.Popen[str], *, timeout: float) -> str:
    assert process.stdout is not None
    result: queue.Queue[str | BaseException] = queue.Queue(maxsize=1)

    def read() -> None:
        try:
            result.put(process.stdout.readline())
        except BaseException as error:
            result.put(error)

    threading.Thread(target=read, daemon=True).start()
    try:
        value = result.get(timeout=timeout)
    except queue.Empty as error:
        raise TimeoutError(
            "process did not emit a complete line before the deadline"
        ) from error
    if isinstance(value, BaseException):
        raise value
    return value


def _wait_for_accesskit_ready(
    process: subprocess.Popen[str], *, timeout: float = 30
) -> str:
    deadline = time.monotonic() + timeout
    last_line = ""
    while (remaining := deadline - time.monotonic()) > 0:
        line = _read_process_line(process, timeout=remaining)
        if not line:
            raise RuntimeError(f"AccessKit fixture exited before ready: {last_line}")
        last_line = line.strip()
        if last_line.startswith("SPECTRE_ACCESSKIT_FIXTURE_READY"):
            return last_line
        if process.poll() is not None:
            raise RuntimeError(f"AccessKit fixture exited before ready: {last_line}")
    raise TimeoutError("AccessKit fixture did not report ready within 30s")


def _process_group_has_live_members(group: int) -> bool:
    """Return whether an owned process group contains anything except zombies."""
    proc = Path("/proc")
    if platform.system() != "Linux" or not proc.is_dir():
        try:
            os.killpg(group, 0)
        except ProcessLookupError:
            return False
        except PermissionError as error:
            if platform.system() != "Darwin":
                raise
            states = _darwin_process_group_states(group)
            if states and all(state == "Z" for state in states):
                return False
            if not states:
                # The group can disappear between Darwin's authority check and ps.
                # Recheck once: only ESRCH proves that the empty snapshot was a race.
                try:
                    os.killpg(group, 0)
                except ProcessLookupError:
                    return False
                except PermissionError:
                    raise error
                return True
            raise error
        if platform.system() != "Darwin":
            return True
        states = _darwin_process_group_states(group)
        return not states or any(state != "Z" for state in states)
    for stat_path in proc.glob("[0-9]*/stat"):
        try:
            stat = stat_path.read_text()
            comm_end = stat.rfind(")")
            fields = stat[comm_end + 2 :].split()
            if int(fields[2]) == group and fields[0] != "Z":
                return True
        except (FileNotFoundError, IndexError, PermissionError, ValueError):
            continue
    return False


def _darwin_process_group_states(group: int) -> list[str]:
    """Read status only; signalling authority still comes solely from the owned PGID."""
    completed = subprocess.run(
        ["ps", "-axo", "pgid=,stat="],
        check=True,
        capture_output=True,
        text=True,
        timeout=2,
    )
    states = []
    for line in completed.stdout.splitlines():
        fields = line.split()
        if len(fields) >= 2:
            try:
                process_group = int(fields[0])
            except ValueError:
                continue
            if process_group == group:
                states.append(fields[1][0])
    return states


def _wait_for_owned_process_group(
    process: subprocess.Popen[str], group: int, *, timeout: float
) -> bool:
    deadline = time.monotonic() + timeout
    while True:
        # poll() is intentional: an unreaped group leader makes Darwin report EPERM
        # for group existence checks until its parent collects the zombie.
        process.poll()
        if not _process_group_has_live_members(group):
            return True
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        time.sleep(min(0.01, remaining))


def _terminate_owned_process(process: subprocess.Popen[str]) -> None:
    """Terminate the narrowly owned process group, even after its leader exits."""
    primary_exception_active = sys.exc_info()[0] is not None
    cleanup_error: BaseException | None = None
    try:
        if os.name == "posix":
            group = process.pid
            try:
                os.killpg(group, signal.SIGTERM)
            except ProcessLookupError:
                pass
            except PermissionError:
                if _process_group_has_live_members(group):
                    raise
            if not _wait_for_owned_process_group(process, group, timeout=0.5):
                try:
                    os.killpg(group, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                except PermissionError:
                    if _process_group_has_live_members(group):
                        raise
                if not _wait_for_owned_process_group(process, group, timeout=5):
                    raise TimeoutError(
                        f"owned process group {group} survived SIGKILL"
                    )
        elif process.poll() is None:
            process.terminate()
    except BaseException as error:
        cleanup_error = error
    try:
        process.wait(timeout=0.5)
    except subprocess.TimeoutExpired:
        process.kill()
        try:
            process.wait(timeout=5)
        except BaseException as error:
            if cleanup_error is None:
                cleanup_error = error
    except BaseException as error:
        if cleanup_error is None:
            cleanup_error = error
    finally:
        if process.stdout is not None:
            try:
                process.stdout.close()
            except BaseException as error:
                if cleanup_error is None:
                    cleanup_error = error
    if cleanup_error is not None and not primary_exception_active:
        raise cleanup_error


@contextlib.contextmanager
def _private_linux_dbus(required: bool):
    if not required:
        yield {}
        return
    daemon_environment = os.environ.copy()
    daemon_environment.pop("AT_SPI_BUS_ADDRESS", None)
    daemon_environment["GSETTINGS_BACKEND"] = "memory"
    parent = "/tmp" if os.name == "posix" else None
    with tempfile.TemporaryDirectory(dir=parent, prefix="sp-bus-") as socket_directory:
        socket_path = Path(socket_directory) / "bus"
        process = subprocess.Popen(
            [
                "dbus-daemon",
                "--session",
                "--nofork",
                "--print-address=1",
                f"--address=unix:path={socket_path}",
            ],
            cwd=ROOT,
            env=daemon_environment,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            start_new_session=True,
        )
        try:
            address = _read_process_line(process, timeout=10).strip()
            if not address:
                raise RuntimeError("private D-Bus daemon emitted no session address")
            yield {
                "DBUS_SESSION_BUS_ADDRESS": address,
                "GSETTINGS_BACKEND": "memory",
            }
        finally:
            _terminate_owned_process(process)


def _linux_accessibility_enabled(env: dict[str, str]) -> bool:
    completed = subprocess.run(
        ["gdbus", "call", "--session", "--dest", "org.a11y.Bus", "--object-path", "/org/a11y/bus", "--method", "org.freedesktop.DBus.Properties.Get", "org.a11y.Status", "IsEnabled"],
        cwd=ROOT, env=env, check=True, capture_output=True, text=True, timeout=30,
    )
    match = re.search(r"\b(true|false)\b", completed.stdout, re.IGNORECASE)
    if match is None:
        raise RuntimeError(
            f"could not parse org.a11y.Status.IsEnabled: {completed.stdout!r}"
        )
    return match.group(1).lower() == "true"


def _assert_linux_accessibility_disabled(env: dict[str, str], operation: str) -> None:
    if _linux_accessibility_enabled(env):
        raise AssertionError(
            f"{operation} did not restore org.a11y.Status.IsEnabled=false"
        )


def _accesskit_success_detail(system: str) -> str:
    platform_detail = (
        "Linux default refusal, public CLI/MCP opt-in notes, immediate D-Bus restoration, "
        if system == "Linux"
        else ""
    )
    return (
        "real packaged CLI read fixture by pid and title; "
        f"{platform_detail}stable native roles, values, ownership, and schemaVersion=2 verified; "
        "app session launch, find, act, refusals, still, recording and detach verified"
    )


def _app_session_smoke(
    executable: Path,
    fixture: Path,
    environment: dict[str, str],
    prefix: list[str] | None = None,
) -> None:
    """Launch, find, act, capture, record and detach through the packaged CLI (#697)."""
    # A daemon keeps the display it was started with, so this step needs its own.
    subprocess.run(
        [str(executable), "daemon", "kill"],
        cwd=ROOT,
        env=environment,
        check=False,
        capture_output=True,
        timeout=30,
    )
    completed = subprocess.run(
        [
            *(prefix or []),
            sys.executable,
            str(ROOT / "scripts" / "app-session-smoke.py"),
            "--cli", str(executable),
            "--fixture", str(fixture),
        ],
        cwd=ROOT,
        env=environment,
        check=False,
        capture_output=True,
        text=True,
        timeout=300,
    )
    if completed.returncode != 0:
        raise RuntimeError(
            f"app-session smoke failed: {completed.stdout.strip()} {completed.stderr.strip()}"
        )


def _accesskit_cli_smoke(executable: Path, expected_version: str) -> str:
    system = platform.system()
    manifest = ROOT / "fixtures/accesskit/Cargo.toml"
    if not manifest.is_file():
        raise RuntimeError(f"AccessKit fixture manifest missing: {manifest}")
    subprocess.run(
        ["cargo", "build", "--locked", "--manifest-path", str(manifest)],
        cwd=ROOT,
        check=True,
        timeout=600,
    )
    fixture = manifest.parent / "target/debug/spectre-accesskit-fixture"
    prefix = xvfb_prefix(system)
    with _private_daemon_environment() as daemon_environment:
        # Never borrow the operator's accessibility bus. In particular, an opt-in
        # smoke must not disable a desktop which was already enabled by its user.
        with _private_linux_dbus(system == "Linux") as bus_environment:
            environment = {**os.environ, **daemon_environment, **bus_environment}
            if system == "Linux":
                # Keep the real display/runtime seat, but isolate both the a11y bus
                # address and GSettings state from the operator's desktop session.
                environment.pop("AT_SPI_BUS_ADDRESS", None)
                environment["GSETTINGS_BACKEND"] = "memory"
            process = subprocess.Popen(
                [*prefix, str(fixture)],
                cwd=ROOT,
                env=environment,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                start_new_session=os.name == "posix",
            )
            try:
                ready = _wait_for_accesskit_ready(process)
                fixture_pid = _accesskit_fixture_pid(ready)

                def invoke(*arguments: str) -> subprocess.CompletedProcess[str]:
                    completed = subprocess.run(
                        [str(executable), "a11y", "tree", *arguments, "--timeout-ms", "5000"],
                        cwd=ROOT,
                        env=environment,
                        check=False,
                        capture_output=True,
                        text=True,
                        timeout=120,
                    )
                    if system == "Linux":
                        _assert_linux_accessibility_disabled(environment, "packaged CLI")
                    return completed

                def read(*target: str) -> dict:
                    completed = invoke(*target)
                    if completed.returncode != 0:
                        raise RuntimeError(
                            "packaged accessibility CLI exited "
                            f"{completed.returncode}: {completed.stderr.strip()}"
                        )
                    json_start = completed.stdout.find("{")
                    if json_start < 0:
                        raise AssertionError(
                            f"CLI emitted no JSON snapshot: {completed.stdout!r}"
                        )
                    snapshot = json.loads(completed.stdout[json_start:])
                    if system == "Linux":
                        expected_notice = f"notice: {LINUX_ACCESSIBILITY_ENABLE_NOTE}"
                        if (
                            expected_notice not in completed.stderr
                            or LINUX_ACCESSIBILITY_ENABLE_NOTE not in snapshot.get("notes", [])
                        ):
                            raise AssertionError(
                                "Linux opt-in must be exposed in CLI stderr and snapshot notes"
                            )
                    return snapshot

                opt_in = ("--allow-accessibility-enable",) if system == "Linux" else ()
                if system == "Linux":
                    _assert_linux_accessibility_disabled(environment, "fixture startup")
                    refused = invoke("--pid", str(fixture_pid))
                    _assert_accessibility_cli_refusal(refused)
                assert_accessibility_snapshot(
                    read("--pid", str(fixture_pid), *opt_in), system
                )
                assert_accessibility_snapshot(
                    read("--window", "Spectre AccessKit Fixture", *opt_in), system
                )
                limited = invoke(
                    "--pid", str(fixture_pid), "--maximum-node-count", "2", *opt_in
                )
                preceding_lines = (
                    (f"notice: {LINUX_ACCESSIBILITY_ENABLE_NOTE}",)
                    if system == "Linux"
                    else ()
                )
                assert_accessibility_limit_result(
                    limited,
                    maximum_node_count=2,
                    preceding_stderr_lines=preceding_lines,
                )
                if system != "Linux":
                    _app_session_smoke(executable, fixture, environment)
                if system == "Linux":
                    subprocess.run(
                        [
                            sys.executable,
                            str(ROOT / "scripts" / "mcp-stdio-smoke.py"),
                            "--expected-version", expected_version,
                            "--accessibility-pid", str(fixture_pid),
                            "--", str(executable),
                        ],
                        cwd=ROOT,
                        env=environment,
                        check=True,
                        timeout=120,
                    )
                    _assert_linux_accessibility_disabled(environment, "packaged MCP")
                    blocked = robot_xvfb_unavailable_reason(system)
                    if blocked:
                        raise RuntimeError(f"attached CLI/MCP capture: {blocked}")
                    # The private session bus has no Wayland capture portals.
                    attached_environment = {
                        key: value
                        for key, value in _robot_env(environment).items()
                        if value != ""
                    }
                    subprocess.run(
                        [
                            *robot_xvfb_prefix(system),
                            str(ROOT / "gradlew"),
                            ":cli:test",
                            "--tests",
                            "*DaemonFixtureIntegrationTest.packaged CLI and MCP capture*",
                            f"-PVERSION_NAME={expected_version}",
                            f"-Dspectre.cli.distributionExecutable={executable}",
                            "--rerun-tasks",
                            "--console=plain",
                        ],
                        cwd=ROOT,
                        env=attached_environment,
                        check=True,
                        timeout=600,
                    )
                    assert_junit_testcases_passed(
                        ROOT / "cli/build/test-results/test",
                        needles=(
                            "packaged CLI and MCP capture an attached JVM through private AT-SPI consent",
                        ),
                        cell="a11y-accesskit-linux attached CLI/MCP capture",
                    )
                    _assert_linux_accessibility_disabled(
                        environment, "attached CLI/MCP capture"
                    )
                    # Last, because it leaves accessibility on for the rest of the private bus.
                    _app_session_smoke(
                        executable,
                        fixture,
                        attached_environment,
                        prefix=robot_xvfb_prefix(system),
                    )
                return _accesskit_success_detail(system)
            finally:
                try:
                    _terminate_owned_process(process)
                finally:
                    subprocess.run(
                        [str(executable), "daemon", "kill"],
                        cwd=ROOT,
                        env=environment,
                        check=False,
                        capture_output=True,
                        text=True,
                        timeout=30,
                    )


def _print_result(item: ScenarioResult) -> None:
    note = item.reason or item.detail or ""
    suffix = f": {note}" if note else ""
    print(f"{item.result.upper():4} {item.id} ({item.seconds}s){suffix}  {item.log}", flush=True)


def _run_preflight_scenario(preflight, out_dir: Path) -> ScenarioResult:
    """Encode preflight collection as a hard scenario row."""

    def action() -> None:
        if not preflight.sha or len(preflight.sha) < 7:
            raise RuntimeError(f"invalid SHA from preflight: {preflight.sha!r}")
        if not preflight.version.strip():
            raise RuntimeError("version is required")
        if not preflight.environment.display_mode:
            raise RuntimeError("displayMode missing from environment")

    return run_callable_scenario(
        "preflight",
        name="Environment / SHA / clean-tree preflight",
        action=action,
        out_dir=out_dir,
    )


def _run_macos_tcc_scenario(
    out_dir: Path,
    system: str,
    *,
    overall_deadline: float | None = None,
) -> ScenarioResult:
    """Fail closed on missing Screen Recording / Accessibility before ./gradlew check."""
    skip = macos_tcc_skip_reason(system=system)
    if skip is not None:
        return run_callable_scenario(
            "macos-tcc",
            name="macOS Screen Recording / Accessibility TCC preflight",
            action=lambda: None,
            out_dir=out_dir,
            na_reason=skip,
        )

    def _ensure(*, refresh: bool = False):
        return ensure_macos_screencapture_helper(
            ROOT,
            refresh=refresh,
            overall_deadline=overall_deadline,
            assemble_log=out_dir / "macos-tcc-assemble.log",
        )

    def action() -> None:
        require_macos_tcc(
            accessibility_probe=lambda: probe_macos_accessibility(
                overall_deadline=overall_deadline
            ),
            screen_recording_probe=lambda: probe_macos_screen_recording(
                root=ROOT,
                ensure_helper=lambda: _ensure(),
                refresh_helper=lambda: _ensure(refresh=True),
                overall_deadline=overall_deadline,
            ),
            wrapping_screen_recording_probe=lambda: (
                probe_macos_wrapping_screen_recording(
                    overall_deadline=overall_deadline
                )
            ),
            overall_deadline=overall_deadline,
        )

    return run_callable_scenario(
        "macos-tcc",
        name="macOS Screen Recording / Accessibility TCC preflight",
        action=action,
        out_dir=out_dir,
    )


def _macos_tcc_recheck_failure(
    scenario_id: str,
    name: str,
    system: str,
    *,
    overall_deadline: float | None = None,
    out_dir: Path | None = None,
) -> ScenarioResult | None:
    """Optional mid-run TCC re-check so a grant after start cannot salvage stale daemons."""
    if macos_tcc_skip_reason(system=system) is not None:
        return None

    def _ensure(*, refresh: bool = False):
        return ensure_macos_screencapture_helper(
            ROOT,
            refresh=refresh,
            overall_deadline=overall_deadline,
            assemble_log=(
                out_dir / "macos-tcc-assemble.log" if out_dir is not None else None
            ),
        )

    try:
        require_macos_tcc(
            accessibility_probe=lambda: probe_macos_accessibility(
                overall_deadline=overall_deadline
            ),
            screen_recording_probe=lambda: probe_macos_screen_recording(
                root=ROOT,
                ensure_helper=lambda: _ensure(),
                refresh_helper=lambda: _ensure(refresh=True),
                overall_deadline=overall_deadline,
            ),
            wrapping_screen_recording_probe=lambda: (
                probe_macos_wrapping_screen_recording(
                    overall_deadline=overall_deadline
                )
            ),
            overall_deadline=overall_deadline,
        )
    except RuntimeError as error:
        return scenario_result(
            scenario_id,
            name=name,
            result=RESULT_FAIL,
            detail=str(error),
            hard=True,
        )
    return None


def _write_smoke_report(
    preflight,
    results: list[ScenarioResult],
    *,
    started_at: str,
    wall_start: float,
    out_dir: Path,
) -> tuple[int, list[str]]:
    finished_at = utc_now_iso()
    overall_seconds = int(time.monotonic() - wall_start)
    report = build_report(
        preflight,
        results,
        started_at=started_at,
        finished_at=finished_at,
        overall_seconds=overall_seconds,
    )
    schema_errors = validate_report(report, required_ids=list(REQUIRED_SCENARIO_IDS))
    json_path = out_dir / "release-smoke.json"
    md_path = out_dir / "release-smoke.md"
    write_json_report(json_path, report)
    write_markdown_report(md_path, report)
    print(f"Report JSON: {json_path}")
    print(f"Report MD:   {md_path}")
    print(f"displayMode: {preflight.environment.display_mode}")
    print(f"SHA: {preflight.sha}  dirty={preflight.dirty}")
    if schema_errors:
        print("REPORT SCHEMA ERRORS:", file=sys.stderr)
        for err in schema_errors:
            print(f"  - {err}", file=sys.stderr)
    return overall_seconds, schema_errors


def _native_helper_layout_check(root: Path, system: str) -> None:
    """Assert host-OS native helpers exist in the release-shaped CLI package zip."""
    target = host_cli_package_target(system)
    # packageMacosArm64 → spectre-macosArm64.zip (Roast target name is macosArm64).
    roast_name = {
        "MacosArm64": "macosArm64",
        "MacosX64": "macosX64",
        "LinuxX64": "linuxX64",
        "LinuxArm64": "linuxArm64",
        "WindowsX64": "windowsX64",
    }.get(target)
    if not roast_name:
        raise RuntimeError(f"unknown package target {target}")
    zip_path = (
        root
        / "cli"
        / "build"
        / "construo"
        / "distributions"
        / roast_name
        / f"spectre-{roast_name}.zip"
    )
    if not zip_path.is_file():
        # Fall back to inspecting the unpacked launcher tree for host helpers.
        executable = packaged_cli_executable(root, system)
        if not executable.is_file():
            raise RuntimeError(
                f"neither distribution zip ({zip_path}) nor executable ({executable}) present"
            )
        _assert_helper_near_executable(executable, system)
        return

    with zipfile.ZipFile(zip_path) as archive:
        names = set(archive.namelist())
    if system == "Darwin":
        markers = (
            "native/macos/SpectreCaptureHelper.app/Contents/MacOS/spectre-screencapture",
            "SpectreCaptureHelper.app/Contents/MacOS/spectre-screencapture",
        )
        if not any(any(marker in name for name in names) for marker in markers):
            # Some layouts nest helpers only under the app runtime jar — require the app bundle.
            if not any("Spectre.app/" in name for name in names):
                raise RuntimeError(
                    f"macOS package zip missing Spectre.app / SCK helper markers: {zip_path}"
                )
    elif system == "Linux":
        if not any("spectre-wayland-helper" in name or "native/linux" in name for name in names):
            # Host-only filter may still ship helper under jar resources; require zip non-empty + spectre launcher.
            if not any(name.endswith("/spectre") or name.endswith("spectre") for name in names):
                raise RuntimeError(f"Linux package zip missing launcher: {zip_path}")
    executable = packaged_cli_executable(root, system)
    if not executable.is_file():
        raise RuntimeError(f"packaged executable missing after package: {executable}")


def _assert_helper_near_executable(executable: Path, system: str) -> None:
    """Lightweight existence checks when only the unpacked package tree is present."""
    if not executable.is_file():
        raise RuntimeError(f"executable missing: {executable}")
    if system == "Darwin":
        app = executable
        while app.name != "Spectre.app" and app != app.parent:
            app = app.parent
        if app.name != "Spectre.app":
            raise RuntimeError(f"expected Spectre.app bundle above {executable}")
        # Helper may live inside the sealed jar; require the outer app Contents tree.
        contents = app / "Contents"
        if not (contents / "MacOS").is_dir():
            raise RuntimeError(f"Spectre.app missing Contents/MacOS: {app}")
    elif system == "Linux":
        if executable.stat().st_size < 1024:
            raise RuntimeError(f"Linux launcher unexpectedly tiny: {executable}")


def _host_recording_task(system: str, *, wayland_portal: bool = False) -> str | None:
    if system == "Darwin":
        return ":recording:runMacOsSckRegionSmoke"
    if system == "Linux":
        if wayland_portal:
            return ":recording:runWaylandPortalSmoke"
        return ":recording:runLinuxX11RecordingSmoke"
    return None


def _ui_prefix(system: str, *, wayland_portal: bool = False) -> list[str]:
    """Xvfb only for X11 Linux. A real Wayland portal JFrame must stay on the seat."""
    if wayland_portal:
        return []
    return xvfb_prefix(system)


def _robot_ui_prefix(system: str, *, wayland_portal: bool = False) -> list[str]:
    """Prefix for JBR/AWT Robot cells.

    Helper ScreenCast restore tokens do not cover Robot / Remote Desktop. Even
    after a successful Wayland portal warmup, these cells must stay off the
    seated compositor or each JVM pops a new Share dialog.
    """
    del wayland_portal
    return robot_xvfb_prefix(system)


def _robot_cell_blocked_result(
    scenario_id: str, name: str, system: str
) -> ScenarioResult | None:
    reason = robot_xvfb_unavailable_reason(system)
    if reason is None:
        return None
    return scenario_result(
        scenario_id,
        name=name,
        result=RESULT_FAIL,
        detail=reason,
        hard=True,
    )


def _robot_env(env: dict[str, str] | None) -> dict[str, str]:
    """Force Robot cells onto X11/Xvfb even when the login session is Wayland.

    Nested xvfb-run inherits WAYLAND_DISPLAY from the seat. Empty values are
    stripped by run_command, so clearing that variable plus SPECTRE_CAPTURE_BACKEND=x11
    keeps JBR Robot off xdg-desktop-portal.
    """
    robot = dict(env or {})
    robot["SPECTRE_CAPTURE_BACKEND"] = "x11"
    robot["WAYLAND_DISPLAY"] = ""
    robot["XDG_SESSION_TYPE"] = "x11"
    apply_linux_toolchain_path(robot)
    return robot


def _packaged_cli_portal_env(env: dict[str, str] | None) -> dict[str, str] | None:
    """Keep the restore-token dir, but use the packaged helper rather than the staged binary."""
    if env is None:
        return None
    packaged = dict(env)
    packaged["SPECTRE_WAYLAND_HELPER"] = ""
    return packaged


def _read_log(path: str | None) -> str:
    if not path:
        return ""
    try:
        return Path(path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def _maven_local_version(release_version: str) -> str:
    # Keep smoke publication off the SNAPSHOT and release coordinates consumers might already have.
    return f"{release_version}-rc.smoke"


def _fresh_consumer_check(root: Path, version: str) -> None:
    """Resolve spectre-core from Maven Local into a throwaway compile classpath."""
    group_path = root.home() / ".m2" / "repository" / "dev" / "sebastiano" / "spectre"
    core_jar = group_path / "spectre-core" / version / f"spectre-core-{version}.jar"
    if not core_jar.is_file():
        raise RuntimeError(f"Maven Local core jar missing after publish: {core_jar}")
    # Fresh consumer: jar listing proves the coordinate resolves without spinning a
    # second Gradle project that re-enters the monorepo configuration.
    completed = subprocess.run(
        ["jar", "tf", str(core_jar)],
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=60,
        check=False,
    )
    if completed.returncode != 0:
        raise RuntimeError(f"jar tf failed for {core_jar}: {completed.stdout}")
    if "dev/sebastiano/spectre/" not in completed.stdout:
        raise RuntimeError(f"core jar does not look like spectre-core: {core_jar}")


def main(argv: list[str] | None = None) -> int:
    # On a GNOME seat with no display the run adds a Mutter virtual monitor. Remove it (and
    # the session helper that streams from it) however the run ends.
    seat_monitor = SeatMonitorGuard()
    try:
        return _main(argv, seat_monitor)
    finally:
        seat_monitor.close()


def _main(argv: list[str] | None, seat_monitor: SeatMonitorGuard) -> int:
    caller_cwd = Path.cwd()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--version",
        required=True,
        help="Expected release version recorded in the report and MCP server check (e.g. 0.5.0)",
    )
    parser.add_argument(
        "--base",
        default=None,
        help="Previous release tag / base for the delta inventory (default: latest git tag)",
    )
    parser.add_argument("--skip-check", action="store_true", help="Skip ./gradlew check")
    parser.add_argument(
        "--display-mode",
        choices=("auto", "xvfb", "seat"),
        default="auto",
        help="Linux display selection: discover automatically, force Xvfb, or force the real seat",
    )
    parser.add_argument(
        "--allow-dirty",
        action="store_true",
        help="Accepted for compatibility; dirty state is always recorded, never auto-failed",
    )
    parser.add_argument(
        "--overall-timeout",
        type=int,
        default=DEFAULT_OVERALL_TIMEOUT,
        help=f"Overall smoke budget in seconds (default {DEFAULT_OVERALL_TIMEOUT})",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=None,
        help="Directory for JSON/MD reports and per-step logs (default: build/smoke)",
    )
    parser.add_argument(
        "--skip-maven-local",
        action="store_true",
        help="Skip Maven Local publish + consumer (records hard n/a with reason)",
    )
    parser.add_argument(
        "--skip-recording",
        action="store_true",
        help="Skip host native recording smoke (records hard n/a with reason)",
    )
    parser.add_argument(
        "--headed-robot-evidence",
        default=None,
        help=(
            "Operator attestation that headed two-JVM Robot contention was run on this desktop "
            "(e.g. a note or run URL). Only needed where the automated proof cannot run (no "
            f"xvfb-run on Linux, no interactive desktop); elsewhere {HEADED_ROBOT_GRADLE_TASK} "
            "drives the cell. Without either the hard input-coord-headed-robot cell FAILS; the "
            "automated coordinator cells never satisfy it."
        ),
    )
    parser.add_argument(
        "--preflight-only",
        action="store_true",
        help=(
            "Run only preflight and emit a full required-ID report with remaining "
            "scenarios as hard n/a (reason: preflight-only). Not a release GO."
        ),
    )
    args = parser.parse_args(argv)

    # Freeze a relative operator override before any subprocess can change its cwd. The same
    # absolute value is then reported and exported to Gradle, the CLI, and portal warmup.
    inherited_token_dir = os.environ.get("SPECTRE_WAYLAND_RESTORE_TOKEN_DIR", "").strip()
    if inherited_token_dir:
        os.environ["SPECTRE_WAYLAND_RESTORE_TOKEN_DIR"] = str(
            wayland_restore_token_dir(Path("."), caller_cwd=caller_cwd)
        )

    system = platform.system()
    if system == "Linux":
        # Non-login SSH PATH lacks ~/.cargo/bin; xvfb-run inherits that and
        # :recording:buildWaylandHelper then cannot start cargo.
        apply_linux_toolchain_path()
        # Explicit Xvfb mode removes every inherited seat handle and skips discovery. Auto and
        # seat mode retain #501 discovery for SSH shells that lack the seat environment; seat
        # mode fails immediately when discovery finds no real display.
        configure_linux_display_mode(args.display_mode)
        seat_env = apply_linux_seat_env() if args.display_mode == "auto" else {}
        if seat_env:
            print(
                "linux seat env: "
                + " ".join(f"{key}={value}" for key, value in seat_env.items()),
                flush=True,
            )
    if system == "Windows":
        print(
            "Use scripts/windows-release-smoke.ps1 from the interactive desktop "
            "(WGC requires a native console session).",
            file=sys.stderr,
        )
        return 2

    out_dir = args.out_dir if args.out_dir is not None else OUT
    if not out_dir.is_absolute():
        out_dir = ROOT / out_dir
    out_dir.mkdir(parents=True, exist_ok=True)

    started_at = utc_now_iso()
    wall_start = time.monotonic()
    overall_deadline = wall_start + max(60, int(args.overall_timeout))

    stop_failure_detail = ""
    stop_failure_log = ""
    if system in ("Linux", "Darwin") and not args.preflight_only:
        # Linux: leftover daemons started without the rustup PATH cannot exec cargo.
        # macOS: leftover daemons started by an ungranted wrapping app keep that TCC
        # identity for later Robot/capture cells. macos-tcc helper assembly would
        # otherwise reuse them. Never --stop during --preflight-only:
        # verifyReleaseSmokeScripts invokes that entrypoint under ./gradlew check.
        # Bound by --overall-timeout so a stuck wrapper/daemon cannot hang the run.
        # Any nonzero exit (timeout or failed stop) fails closed so a stale TCC
        # daemon cannot survive into later Robot/capture cells.
        stop_code, stop_detail, stop_log = run_command(
            [str(ROOT / "gradlew"), "--stop"],
            cwd=ROOT,
            timeout=GRADLE_STOP_TIMEOUT_SECONDS,
            log_path=out_dir / "gradle-stop.log",
            overall_deadline=overall_deadline,
            floor=GRADLE_STOP_MIN_TIMEOUT_SECONDS,
        )
        if stop_code != 0:
            stop_failure_detail = stop_detail or f"exit {stop_code}"
            stop_failure_log = stop_log

    preflight = collect_preflight(ROOT, version=args.version, base=args.base)
    if system == "Linux" and args.display_mode != "auto":
        preflight.environment.display_mode = f"{args.display_mode}-forced"
    if system == "Linux":
        preflight.environment.extra["waylandRestoreTokenDir"] = str(
            wayland_restore_token_dir(out_dir)
        )
    results: list[ScenarioResult] = []

    if stop_failure_detail:
        preflight_result = scenario_result(
            "preflight",
            name="Environment / SHA / clean-tree preflight",
            result=RESULT_FAIL,
            detail=f"gradle --stop failed before smoke start: {stop_failure_detail}",
            log=stop_failure_log,
            hard=True,
        )
        results.append(preflight_result)
        _print_result(preflight_result)
        blocked = fill_blocked_remaining(
            results, reason="blocked by gradle --stop failure"
        )
        already = {item.id for item in results}
        results[:] = blocked
        for item in blocked:
            if item.id not in already:
                _print_result(item)
        _, schema_errors = _write_smoke_report(
            preflight,
            results,
            started_at=started_at,
            wall_start=wall_start,
            out_dir=out_dir,
        )
        print("HARD FAILURES: preflight")
        return 2 if schema_errors else 1

    preflight_result = _run_preflight_scenario(preflight, out_dir)
    if preflight.dirty and preflight_result.result == RESULT_PASS:
        # Annotate dirty state only when preflight checks already passed — never
        # overwrite a real preflight failure with a synthetic PASS.
        preflight_result = scenario_result(
            "preflight",
            name=preflight_result.name,
            result=RESULT_PASS,
            seconds=preflight_result.seconds,
            detail=f"dirty worktree: {preflight.dirty_summary}",
            log=preflight_result.log,
        )
    results.append(preflight_result)
    _print_result(preflight_result)

    if args.preflight_only:
        # Schema/orchestration self-check: every required ID present, none silently omitted.
        # Remaining cells are explicit hard n/a so validate_report(required_ids=...) holds.
        for sid in REQUIRED_SCENARIO_IDS:
            if sid == "preflight":
                continue
            results.append(
                scenario_result(
                    sid,
                    name=f"{sid} (not executed)",
                    result="n/a",
                    reason="preflight-only mode; scenario not executed",
                    hard=True,
                )
            )
            _print_result(results[-1])
        finished_at = utc_now_iso()
        overall_seconds = int(time.monotonic() - wall_start)
        report = build_report(
            preflight,
            results,
            started_at=started_at,
            finished_at=finished_at,
            overall_seconds=overall_seconds,
        )
        schema_errors = validate_report(report, required_ids=list(REQUIRED_SCENARIO_IDS))
        json_path = out_dir / "release-smoke.json"
        md_path = out_dir / "release-smoke.md"
        write_json_report(json_path, report)
        write_markdown_report(md_path, report)
        print(f"Report JSON: {json_path}")
        print(f"Report MD:   {md_path}")
        print(f"displayMode: {preflight.environment.display_mode}")
        print(f"SHA: {preflight.sha}  dirty={preflight.dirty}")
        if schema_errors:
            print("REPORT SCHEMA ERRORS:", file=sys.stderr)
            for err in schema_errors:
                print(f"  - {err}", file=sys.stderr)
            return 2
        if preflight_result.result == RESULT_FAIL:
            print("PREFLIGHT-ONLY FAILED")
            return 1
        print("PREFLIGHT-ONLY OK (not a full release smoke GO)")
        return 0

    gradle = str(ROOT / "gradlew")
    force = gradle_ui_force_args()
    scenario_env: dict[str, str] | None = None
    def add(item: ScenarioResult) -> None:
        results.append(item)
        _print_result(item)

    # --- macOS TCC (#502): fail closed before the long ./gradlew check ---
    tcc_result = _run_macos_tcc_scenario(
        out_dir, system, overall_deadline=overall_deadline
    )
    add(tcc_result)
    if tcc_result.result == RESULT_FAIL:
        blocked = fill_blocked_remaining(results, reason=MACOS_TCC_BLOCKED_REASON)
        already = {item.id for item in results}
        results[:] = blocked
        for item in blocked:
            if item.id not in already:
                _print_result(item)
        _, schema_errors = _write_smoke_report(
            preflight,
            results,
            started_at=started_at,
            wall_start=wall_start,
            out_dir=out_dir,
        )
        print("HARD FAILURES: macos-tcc")
        return 2 if schema_errors else 1

    # --- Linux Wayland portal token warmup ---
    portal_skip = portal_token_warmup_skip_reason(system=system)
    seat_monitor_error: str | None = None
    virtual_monitor: dict[str, str] | None = None
    if portal_skip is None:
        # GNOME with no display connected (and no RDP client) has zero monitors: the portal
        # stream fails and X11 captures are black. Add a virtual monitor for the run.
        seat_status = seat_monitor.ensure(
            helper=linux_private_wayland_helper_path(out_dir),
            log_path=out_dir / "seat-monitor.log",
        )
        print(seat_status.note, flush=True)
        seat_monitor_error = seat_status.error
        virtual_monitor = seat_status.created
    if portal_skip is not None:
        add(
            scenario_result(
                "portal-token-warmup",
                name="Verify Wayland portal grant reuse",
                result="n/a",
                reason=portal_skip,
                hard=True,
            )
        )
    elif seat_monitor_error is not None:
        add(
            scenario_result(
                "portal-token-warmup",
                name="Verify Wayland portal grant reuse",
                result=RESULT_FAIL,
                detail=seat_monitor_error,
                log=str(out_dir / "seat-monitor.log"),
            )
        )
    else:
        print(portal_warmup_operator_banner(), flush=True)
        scenario_env = prepare_linux_portal_token_env(ROOT, out_dir)
        if "SPECTRE_WAYLAND_HELPER" not in scenario_env:
            staged = run_scenario(
                "portal-token-warmup",
                name="Stage spectre-wayland-helper for token warmup",
                command=[gradle, ":recording:assembleWaylandHelper", "--console=plain"],
                cwd=ROOT,
                timeout=600,
                out_dir=out_dir,
                env=scenario_env,
                overall_deadline=overall_deadline,
            )
            if staged.result != RESULT_PASS:
                add(staged)
                scenario_env = None
            else:
                scenario_env = prepare_linux_portal_token_env(ROOT, out_dir)
        if scenario_env is not None:
            # A `--session` helper left by an earlier run would serve the warmup without a new
            # portal Start, so the restore token is not rewritten and the freshness check fails.
            # A fresh helper proves the stored token still restores without a dialog.
            leftover = stop_session_helpers(linux_private_wayland_helper_path(out_dir))
            if leftover:
                print(
                    "portal-token-warmup: stopped session helper(s) left by an earlier run: "
                    + " ".join(str(pid) for pid in leftover),
                    flush=True,
                )
            before_mtime = {
                key: (
                    linux_portal_token_path(scenario_env, key).stat().st_mtime_ns + 1
                    if linux_portal_token_path(scenario_env, key).is_file()
                    else 0
                )
                for key in WAYLAND_PORTAL_WARMUP_TOKEN_KEYS
            }
            warmup = run_scenario(
                "portal-token-warmup",
                name="Verify Wayland portal grant reuse",
                command=wayland_portal_warmup_command(gradle),
                cwd=ROOT,
                # --no-daemon pays JVM startup + configuration on top of the dialog wait.
                timeout=300,
                out_dir=out_dir,
                env=scenario_env,
                overall_deadline=overall_deadline,
            )
            if warmup.result == RESULT_PASS:
                try:
                    # Run the real noninteractive preflight in a fresh JVM. Never call request()
                    # here: it intentionally overrides the ordinary no-prompt policy.
                    reuse_log = out_dir / "portal-token-warmup-live-reuse.log"
                    reuse_code, reuse_error, _ = run_command(
                        wayland_portal_preflight_command(gradle),
                        cwd=ROOT,
                        timeout=180,
                        log_path=reuse_log,
                        env=scenario_env,
                        overall_deadline=overall_deadline,
                    )
                    if reuse_code != 0:
                        raise RuntimeError(
                            "noninteractive live-session preflight failed: "
                            + (reuse_error or f"exit {reuse_code}")
                        )
                    portal_version, version_error = remote_desktop_portal_version(
                        env=scenario_env
                    )
                    if portal_version is None:
                        raise RuntimeError(
                            "could not verify org.freedesktop.portal.RemoteDesktop version: "
                            + version_error
                        )
                    warmup.detail = verify_linux_portal_warmup(
                        portal_version=portal_version,
                        env=scenario_env,
                        live_reuse_output=_read_log(str(reuse_log)),
                        expected_mtime_ns=before_mtime,
                    )
                except RuntimeError as error:
                    warmup = scenario_result(
                        "portal-token-warmup",
                        name=warmup.name,
                        result=RESULT_FAIL,
                        seconds=warmup.seconds,
                        detail=str(error),
                        log=warmup.log,
                    )
                    scenario_env = None
            else:
                scenario_env = None
                hint = portal_warmup_failure_hint(_read_log(warmup.log))
                if virtual_monitor is not None:
                    vm_hint = virtual_monitor_warmup_hint(virtual_monitor)
                    hint = f"{hint}; {vm_hint}" if hint else vm_hint
                if hint:
                    warmup = scenario_result(
                        "portal-token-warmup",
                        name=warmup.name,
                        result=RESULT_FAIL,
                        seconds=warmup.seconds,
                        detail=f"{warmup.detail}; {hint}" if warmup.detail else hint,
                        log=warmup.log,
                    )
            add(warmup)

    seat_prefix = _ui_prefix(system, wayland_portal=scenario_env is not None)
    robot_prefix = _robot_ui_prefix(system, wayland_portal=scenario_env is not None)

    # --- check ---
    if args.skip_check:
        add(
            scenario_result(
                "check",
                name="./gradlew check",
                result="n/a",
                reason="skipped via --skip-check",
                hard=True,
            )
        )
    else:
        blocked = _robot_cell_blocked_result("check", "./gradlew check", system)
        add(
            blocked
            or run_scenario(
                "check",
                name="./gradlew check",
                command=[*robot_prefix, gradle, "check", "--console=plain"],
                cwd=ROOT,
                timeout=1200,
                out_dir=out_dir,
                env=_robot_env(scenario_env),
                overall_deadline=overall_deadline,
            )
        )

    # --- live JUnit failure artifacts/video + atomic capture ---
    junit_name = "Live JUnit failure artifacts/video and atomic capture"
    blocked = _macos_tcc_recheck_failure(
        "junit-live",
        junit_name,
        system,
        overall_deadline=overall_deadline,
        out_dir=out_dir,
    ) or (
        _robot_cell_blocked_result(
            "junit-live",
            junit_name,
            system,
        )
    )
    add(
        blocked
        or run_scenario(
            "junit-live",
            name="Live JUnit failure artifacts/video and atomic capture",
            command=[*robot_prefix, gradle, ":sample-desktop:validationTest", *force],
            cwd=ROOT,
            timeout=900,
            out_dir=out_dir,
            env=_robot_env(scenario_env),
            overall_deadline=overall_deadline,
        )
    )

    # --- #433 pointer-move live hover ---
    pointer_name = "In-process moveTo/moveBy hover without click"
    pointer_skip = pointer_move_api_skip_reason(ROOT)
    if pointer_skip is not None:
        add(
            scenario_result(
                "pointer-move",
                name=pointer_name,
                result="n/a",
                reason=pointer_skip,
                hard=True,
            )
        )
    else:
        blocked = _macos_tcc_recheck_failure(
            "pointer-move",
            pointer_name,
            system,
            overall_deadline=overall_deadline,
            out_dir=out_dir,
        ) or _robot_cell_blocked_result("pointer-move", pointer_name, system)
        pointer = blocked or run_scenario(
            "pointer-move",
            name=pointer_name,
            command=[
                *robot_prefix,
                gradle,
                ":sample-desktop:validationTest",
                "--tests",
                "*PointerMoveLive*",
                *force,
            ],
            cwd=ROOT,
            timeout=600,
            out_dir=out_dir,
            env=_robot_env(scenario_env),
            overall_deadline=overall_deadline,
        )
        if pointer.result == RESULT_PASS:
            try:
                assert_pointer_move_live_executed(ROOT)
            except RuntimeError as exc:
                pointer = scenario_result(
                    "pointer-move",
                    name=pointer_name,
                    result=RESULT_FAIL,
                    seconds=pointer.seconds,
                    detail=str(exc),
                    log=pointer.log,
                )
        add(pointer)

    # --- experimental desktop input coordination (#459 delta hard cells) ---
    # Deterministic coordinator protocol + forked-process + JUnit-isolation proofs for the
    # spectre-release input-coordination gate. These do not need a display, so they stay hard on
    # macOS, Windows, and Linux Xorg/Xvfb (Experimental status does not make them soft — see
    # docs/RELEASE-SMOKE.md "Experimental input coordination release gate"). They are not Robot
    # cells, so they run with the plain scenario env, never the xvfb/robot wrapper.
    coordination_missing = input_coordination_missing_surface(ROOT)
    server_results = ROOT / "input-coordinator-server" / "build" / "test-results" / "test"
    testing_results = ROOT / "testing" / "build" / "test-results" / "test"
    coordination_cells = (
        (
            "input-coord-contention",
            "Two independent client JVMs take one desktop lease without interleaving",
            ":input-coordinator-server:test",
            (
                # The real gate claim: two separate client processes, not two sessions in one JVM.
                "*TwoClientJvmContentionTest",
                "*LocalCoordinatorServerTest.two independent clients receive one desktop "
                "lease in FIFO order",
                "*CoordinatorProcessLauncherTest.forked coordinator accepts a real client lease",
            ),
            server_results,
            (
                "two independent client JVMs never hold the desktop lease at the same time",
                "two independent clients receive one desktop lease in FIFO order",
                "forked coordinator accepts a real client lease",
            ),
        ),
        (
            "input-coord-cancellation",
            "Cancelled queued waiter does not strand the next waiter",
            ":input-coordinator-server:test",
            (
                "*LocalCoordinatorServerTest.interrupting a queued acquisition removes it "
                "without disturbing FIFO",
            ),
            server_results,
            ("interrupting a queued acquisition removes it without disturbing FIFO",),
        ),
        (
            "input-coord-quarantine",
            "Crashed holder stays fenced/quarantined without stale ownership",
            ":input-coordinator-server:test",
            (
                "*LocalCoordinatorServerTest.successor quarantines a crashed holder until "
                "exact-id unsafe recovery",
            ),
            server_results,
            ("successor quarantines a crashed holder until exact-id unsafe recovery",),
        ),
        (
            "input-coord-revoke",
            "Exact-ID normal revoke cannot affect a newer lease",
            ":input-coordinator-server:test",
            (
                "*LocalCoordinatorServerTest.exact-id revoke rejects stale observation and "
                "fences the actual holder",
            ),
            server_results,
            ("exact-id revoke rejects stale observation and fences the actual holder",),
        ),
        (
            "input-coord-forced-recovery",
            "Explicit forced recovery reports unsafeTakeover and advances the queue",
            ":input-coordinator-server:test",
            ("*LocalCoordinatorServerTest.explicit force advances FIFO and reports unsafe takeover",),
            server_results,
            ("explicit force advances FIFO and reports unsafe takeover",),
        ),
        (
            "input-coord-junit-pertest",
            "Parallel JUnit PerTest serialises factory/body/evidence/teardown",
            ":testing:test",
            (
                # Lifecycle test proves the lease spans factory/body/evidence/teardown; the
                # parallel test proves concurrent invocations cannot overlap. Both are required.
                "*InputIsolationLifecycleTest",
                "*ParallelPerTestInputIsolationTest",
            ),
            testing_results,
            (
                "InputIsolationLifecycleTest",
                "concurrent per-test invocations never hold the desktop lease at the same time",
                # Named explicitly: the class-level filter would still run without it, so gating
                # only the class name would let the evidence half of the bullet silently vanish.
                "the per-test lease is still held while failure evidence is captured",
            ),
        ),
    )
    for scenario_id, name, task, filters, results_dir, needles in coordination_cells:
        if coordination_missing is not None:
            # Fail, not a reasoned n/a: hard_failures() ignores the latter, so a deleted or
            # renamed test file would turn every coordination cell green by omission.
            add(
                scenario_result(
                    scenario_id,
                    name=name,
                    result=RESULT_FAIL,
                    detail=coordination_missing,
                    hard=True,
                )
            )
            continue
        tests_args: list[str] = []
        for test_filter in filters:
            tests_args += ["--tests", test_filter]
        cell = run_scenario(
            scenario_id,
            name=name,
            command=[gradle, task, *tests_args, *force],
            cwd=ROOT,
            timeout=600,
            out_dir=out_dir,
            env=scenario_env,
            overall_deadline=overall_deadline,
        )
        if cell.result == RESULT_PASS:
            try:
                assert_junit_testcases_passed(results_dir, needles=needles, cell=scenario_id)
            except RuntimeError as exc:
                cell = scenario_result(
                    scenario_id,
                    name=name,
                    result=RESULT_FAIL,
                    seconds=cell.seconds,
                    detail=str(exc),
                    log=cell.log,
                )
        add(cell)

    # --- headed two-JVM Robot contention (hard cell) ---
    # SKILL.md requires *headed* two-JVM contention as a delta hard cell. Every cell above proves
    # the coordinator lease is mutually exclusive across processes, but none constructs a
    # RobotDriver, so they all pass headless and under SSH. This one does, so unlike them it runs
    # under the xvfb/robot wrapper and the forced-X11 env (same lane as junit-live), never the
    # plain scenario env. Absent both the automated proof and operator evidence this is a hard
    # FAIL, not a reasoned n/a: hard_failures() ignores a reasoned n/a, so an n/a here would print
    # "ALL HARD SCENARIOS PASSED" without the headed proof.
    headed_missing = headed_robot_missing_surface(ROOT)
    headed_blocked = robot_xvfb_unavailable_reason(system)
    headed_tcc = _macos_tcc_recheck_failure(
        HEADED_ROBOT_SCENARIO_ID,
        HEADED_ROBOT_NAME,
        system,
        overall_deadline=overall_deadline,
        out_dir=out_dir,
    )
    headed_automated: ScenarioResult | None = None
    if headed_tcc is not None:
        headed_automated = headed_tcc
    elif headed_missing is None and headed_blocked is None:
        headed_automated = run_scenario(
            HEADED_ROBOT_SCENARIO_ID,
            name=HEADED_ROBOT_NAME,
            command=[*robot_prefix, gradle, HEADED_ROBOT_GRADLE_TASK, *force],
            cwd=ROOT,
            timeout=900,
            out_dir=out_dir,
            env=_robot_env(scenario_env),
            overall_deadline=overall_deadline,
        )
        if headed_automated.result == RESULT_PASS:
            try:
                # Gradle exits 0 on a tag filter that matches nothing, so the pass has to prove
                # the e2e itself ran -- present in the XML and not <skipped/>.
                assert_junit_testcases_passed(
                    ROOT / HEADED_ROBOT_RESULTS_SUBPATH,
                    needles=(HEADED_ROBOT_TESTCASE,),
                    cell=HEADED_ROBOT_SCENARIO_ID,
                )
            except RuntimeError as exc:
                headed_automated = scenario_result(
                    HEADED_ROBOT_SCENARIO_ID,
                    name=HEADED_ROBOT_NAME,
                    result=RESULT_FAIL,
                    seconds=headed_automated.seconds,
                    detail=str(exc),
                    log=headed_automated.log,
                )
    add(
        headed_robot_cell(
            args.headed_robot_evidence,
            automated=headed_automated,
            unavailable_reason=headed_blocked,
            missing_surface=headed_missing,
        )
    )

    # --- agent attach / corpus / inject / launch-and-attach ---
    for scenario_id, name, test_filter in (
        (
            "agent-attach-core",
            "Agent attach with preinstalled core",
            "*AgentAttachIntegration*",
        ),
        ("agent-contract-corpus", "Agent contract corpus", "*AgentContractCorpus*"),
        (
            "agent-inject",
            "Injected attach without preinstalled core",
            "*AgentInjectAttachIntegration*",
        ),
        ("agent-launch-and-attach", "Launch-and-attach", "*LaunchAndAttachIntegration*"),
    ):
        blocked = _macos_tcc_recheck_failure(
            scenario_id,
            name,
            system,
            overall_deadline=overall_deadline,
            out_dir=out_dir,
        ) or _robot_cell_blocked_result(scenario_id, name, system)
        add(
            blocked
            or run_scenario(
                scenario_id,
                name=name,
                command=[
                    *robot_prefix,
                    gradle,
                    ":agent:test",
                    # The Robot keyboard paths are opt-in off CI so `./gradlew check` stays
                    # runnable on a machine in use (#444, #449): AgentAttachIntegrationTest's
                    # typeText subpath, and the corpus' press-key-tab-after-focus scenario. The
                    # smoke desktop is dedicated, so keep both.
                    *(
                        ["-Pspectre.agent.realKeyboard=true"]
                        if scenario_id in ("agent-attach-core", "agent-contract-corpus")
                        else []
                    ),
                    "--tests",
                    test_filter,
                    *force,
                ],
                cwd=ROOT,
                timeout=600,
                out_dir=out_dir,
                env=_robot_env(scenario_env),
                overall_deadline=overall_deadline,
            )
        )

    # --- CLI package + native helper layout ---
    # Bake --version into the package so MCP serverInfo.version matches strict stdio
    # (default gradle.properties VERSION_NAME is 0.1.0-SNAPSHOT on main).
    target = host_cli_package_target(system)
    package_result = run_scenario(
        "cli-packaged",
        name=f"Release-shaped host CLI package (:cli:package{target})",
        command=[
            gradle,
            f":cli:package{target}",
            f"-PVERSION_NAME={args.version}",
            "--console=plain",
        ],
        cwd=ROOT,
        timeout=900,
        out_dir=out_dir,
        env=scenario_env,
        overall_deadline=overall_deadline,
    )
    add(package_result)

    if package_result.result == RESULT_PASS:
        add(
            run_callable_scenario(
                "cli-native-helper-layout",
                name="Native-helper layout in packaged CLI",
                action=lambda: _native_helper_layout_check(ROOT, system),
                out_dir=out_dir,
            )
        )
    else:
        add(
            scenario_result(
                "cli-native-helper-layout",
                name="Native-helper layout in packaged CLI",
                result=RESULT_FAIL,
                detail="skipped because cli-packaged failed",
            )
        )

    executable = packaged_cli_executable(ROOT, system)
    active_a11y_id = A11Y_ACCESSKIT_SCENARIO_IDS[system]
    for smoke_system, scenario_id in A11Y_ACCESSKIT_SCENARIO_IDS.items():
        if smoke_system != system:
            add(
                scenario_result(
                    scenario_id,
                    name=f"AccessKit accessibility snapshot ({smoke_system})",
                    result="n/a",
                    reason=f"requires a native {smoke_system} desktop",
                    hard=True,
                )
            )
    if package_result.result == RESULT_PASS and executable.is_file():
        add(
            run_callable_scenario(
                active_a11y_id,
                name=f"AccessKit accessibility snapshot ({system})",
                action=lambda: _accesskit_cli_smoke(executable, args.version),
                out_dir=out_dir,
            )
        )
    else:
        add(
            scenario_result(
                active_a11y_id,
                name=f"AccessKit accessibility snapshot ({system})",
                result=RESULT_FAIL,
                detail="packaged CLI unavailable; cannot invoke the real accessibility helper",
            )
        )
    if not executable.is_file():
        add(
            scenario_result(
                "cli-user-flow",
                name="Packaged CLI user flow (ps/attach/tree/input/capture/detach)",
                result=RESULT_FAIL,
                detail=f"packaged executable missing: {executable}",
            )
        )
        add(
            scenario_result(
                "mcp-sdk-flow",
                name="Packaged MCP attach/op/detach lifecycle + strict stdio",
                result=RESULT_FAIL,
                detail=f"packaged executable missing: {executable}",
            )
        )
    else:
        # CLI path: ps, attach, find/click, fail-closed window screenshot, fullscreen, cleanup.
        blocked = _robot_cell_blocked_result(
            "cli-user-flow",
            "Packaged CLI user flow (ps/attach/tree/input/capture/detach)",
            system,
        )
        add(
            blocked
            or run_scenario(
                "cli-user-flow",
                name="Packaged CLI user flow (ps/attach/tree/input/capture/detach)",
                command=[
                    *robot_prefix,
                    gradle,
                    ":cli:test",
                    "--tests",
                    "*DaemonFixtureIntegrationTest.CLI binary drives*",
                    f"-Dspectre.cli.distributionExecutable={executable}",
                    *force,
                ],
                cwd=ROOT,
                timeout=600,
                out_dir=out_dir,
                env=_robot_env(_packaged_cli_portal_env(scenario_env)),
                overall_deadline=overall_deadline,
            )
        )
        # MCP via official Kotlin SDK: fixture attach → op → detach session-gone is required
        # for hard pass after #399/#414 (tools/list + unknown-detach alone is insufficient).
        mcp_name = "Packaged MCP attach/op/detach lifecycle + strict stdio"
        blocked = _robot_cell_blocked_result("mcp-sdk-flow", mcp_name, system)
        mcp_sdk = blocked or run_scenario(
            "mcp-sdk-flow",
            name=mcp_name,
            command=[
                *robot_prefix,
                gradle,
                ":cli:test",
                # Same VERSION_NAME as package so SpectreMcpStdioIntegrationTest
                # expectedMcpVersion() matches packaged serverInfo.version.
                f"-PVERSION_NAME={args.version}",
                "--tests",
                "*DaemonFixtureIntegrationTest.MCP stdio drives*",
                "--tests",
                "*SpectreMcpStdioIntegrationTest*",
                f"-Dspectre.cli.distributionExecutable={executable}",
                *force,
            ],
            cwd=ROOT,
            timeout=600,
            out_dir=out_dir,
            env=_robot_env(_packaged_cli_portal_env(scenario_env)),
            overall_deadline=overall_deadline,
        )
        if mcp_sdk.result == RESULT_PASS:
            # Fail closed if the fixture e2e was assumption-skipped (Gradle exit 0).
            try:
                assert_mcp_fixture_e2e_executed(ROOT)
            except RuntimeError as exc:
                mcp_sdk = scenario_result(
                    "mcp-sdk-flow",
                    name=mcp_name,
                    result=RESULT_FAIL,
                    seconds=mcp_sdk.seconds,
                    detail=str(exc),
                    log=mcp_sdk.log,
                )
            else:
                strict = run_scenario(
                    "mcp-sdk-flow",
                    name="Packaged MCP strict stdio (version/tools/list/unknown-detach)",
                    command=[
                        sys.executable,
                        str(ROOT / "scripts" / "mcp-stdio-smoke.py"),
                        "--expected-version",
                        args.version,
                        "--",
                        str(executable),
                    ],
                    cwd=ROOT,
                    timeout=60,
                    out_dir=out_dir,
                    env=scenario_env,
                    overall_deadline=overall_deadline,
                )
                # Merge seconds/detail: fail closed if either leg fails.
                if strict.result != RESULT_PASS:
                    mcp_sdk = scenario_result(
                        "mcp-sdk-flow",
                        name=mcp_name,
                        result=RESULT_FAIL,
                        seconds=mcp_sdk.seconds + strict.seconds,
                        detail=f"strict stdio smoke: {strict.detail or strict.result}",
                        log=strict.log or mcp_sdk.log,
                    )
                else:
                    mcp_sdk = scenario_result(
                        "mcp-sdk-flow",
                        name=mcp_name,
                        result=RESULT_PASS,
                        seconds=mcp_sdk.seconds + strict.seconds,
                        detail=(
                            "SDK e2e attach/op/detach session-gone + strict stdio "
                            "(tools + unknown detach isError)"
                        ),
                        log=mcp_sdk.log,
                    )
        add(mcp_sdk)

    # --- host native recording ---
    recording_task = _host_recording_task(
        system, wayland_portal=scenario_env is not None
    )
    if args.skip_recording:
        add(
            scenario_result(
                "host-native-recording",
                name="Host native recording smoke",
                result="n/a",
                reason="skipped via --skip-recording",
                hard=True,
            )
        )
    elif seat_monitor_error is not None:
        add(
            scenario_result(
                "host-native-recording",
                name="Host native recording smoke",
                result=RESULT_FAIL,
                detail=seat_monitor_error,
                log=str(out_dir / "seat-monitor.log"),
            )
        )
    elif portal_skip is None and scenario_env is None:
        # Wayland seat without a portal grant: the X11 fallback would wait for JDK Robot's own
        # Share dialog until the cell timeout. Point at the warmup instead.
        add(
            scenario_result(
                "host-native-recording",
                name="Host native recording smoke",
                result=RESULT_FAIL,
                detail=wayland_x11_fallback_failure(virtual_monitor),
                log=next(
                    (item.log for item in results if item.id == "portal-token-warmup"), ""
                ),
            )
        )
    elif recording_task is None:
        add(
            scenario_result(
                "host-native-recording",
                name="Host native recording smoke",
                result="n/a",
                reason=f"no Unix host recording task for {system}; Windows uses windows-release-smoke.ps1 WGC cell",
                hard=True,
            )
        )
    else:
        add(
            run_scenario(
                "host-native-recording",
                name=f"Host native recording ({recording_task})",
                command=[*seat_prefix, gradle, recording_task, "--console=plain"],
                cwd=ROOT,
                timeout=300,
                out_dir=out_dir,
                env=scenario_env,
                overall_deadline=overall_deadline,
            )
        )

    # --- Maven Local + fresh consumer ---
    if args.skip_maven_local:
        add(
            scenario_result(
                "maven-local-consumer",
                name="Maven Local publication + fresh consumer",
                result="n/a",
                reason="skipped via --skip-maven-local",
                hard=True,
            )
        )
    else:
        smoke_version = _maven_local_version(args.version)
        maven_cmd = [
            gradle,
            "verifyMavenLocalPublication",
            f"-PVERSION_NAME={smoke_version}",
            "--console=plain",
        ]
        # Linux cannot build the real mac helper; stub keeps the shape check honest.
        if system == "Linux":
            maven_cmd.append("-PstubMacHelperForTesting")
        elif system == "Darwin":
            # Host builds real mac helper; still stub foreign Windows helpers unless present.
            pass
        maven_result = run_scenario(
            "maven-local-consumer",
            name="Maven Local publication + shape verify",
            command=maven_cmd,
            cwd=ROOT,
            timeout=1200,
            out_dir=out_dir,
            env=scenario_env,
            overall_deadline=overall_deadline,
        )
        if maven_result.result == RESULT_PASS:
            consumer = run_callable_scenario(
                "maven-local-consumer",
                name="Maven Local publication + fresh consumer",
                action=lambda: _fresh_consumer_check(ROOT, smoke_version),
                out_dir=out_dir,
            )
            if consumer.result != RESULT_PASS:
                maven_result = consumer
            else:
                maven_result = scenario_result(
                    "maven-local-consumer",
                    name="Maven Local publication + fresh consumer",
                    result=RESULT_PASS,
                    seconds=maven_result.seconds + consumer.seconds,
                    detail=f"published {smoke_version}; core jar resolved from Maven Local",
                    log=maven_result.log,
                )
        add(maven_result)

    finished_at = utc_now_iso()
    overall_seconds = int(time.monotonic() - wall_start)
    report = build_report(
        preflight,
        results,
        started_at=started_at,
        finished_at=finished_at,
        overall_seconds=overall_seconds,
    )

    schema_errors = validate_report(report, required_ids=list(REQUIRED_SCENARIO_IDS))
    if schema_errors:
        print("REPORT SCHEMA ERRORS:", file=sys.stderr)
        for err in schema_errors:
            print(f"  - {err}", file=sys.stderr)

    json_path = out_dir / "release-smoke.json"
    md_path = out_dir / "release-smoke.md"
    write_json_report(json_path, report)
    write_markdown_report(md_path, report)
    print(f"Report JSON: {json_path}")
    print(f"Report MD:   {md_path}")
    print(f"displayMode: {preflight.environment.display_mode}")
    print(f"SHA: {preflight.sha}  dirty={preflight.dirty}")

    failed = hard_failures(results)
    if schema_errors or failed:
        if failed:
            print(f"HARD FAILURES: {', '.join(failed)}")
        return 1 if failed and not schema_errors else 2 if schema_errors else 1
    print("ALL HARD SCENARIOS PASSED")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
