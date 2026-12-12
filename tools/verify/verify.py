#!/usr/bin/env python3
"""共有 verify スクリプト（quick / full モードの自己検証を1本化する）。"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time
from typing import Callable, Sequence


sys.dont_write_bytecode = True

QUICK_GRADLE_TASKS: tuple[str, ...] = (
    ":app:compileDebugKotlin",
    ":app:compileDebugAndroidTestKotlin",
    ":app:testDebugUnitTest",
)

FULL_GRADLE_ARGS: tuple[str, ...] = (
    ":app:lintDebug",
    ":app:testDebugUnitTest",
    ":app:assembleDebug",
    ":app:assembleDebugAndroidTest",
    ":app:processReleaseMainManifest",
    ":app:testReleaseUnitTest",
    "--tests",
    "dev.cinematic.p0.NonDebugUiMessageContractTest",
    "--tests",
    "dev.cinematic.p0.photoroll.NonDebugDevelopFailureFallbackTest",
    "--no-daemon",
)

LWJGL_DEPENDENCY_CONFIGURATIONS: tuple[str, ...] = (
    "debugRuntimeClasspath",
    "debugUnitTestRuntimeClasspath",
)

RETIRED_DEBUG_MANIFEST = (
    "app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml"
)
RETIRED_RELEASE_MANIFEST = (
    "app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml"
)

REPORT_RELATIVE_PATH = Path("app") / "build" / "reports" / "verify" / "verify-result.json"
DEFAULT_VM_GRADLE_RELATIVE_PATH = Path("tools") / "vm-gradle.sh"
DEFAULT_VM_GRADLE_LOG_RELATIVE_DIR = Path("workspace") / "compile-trial"
VERIFY_RESULT_PREFIX = "VERIFY_RESULT_JSON="
_GRADLE_EXIT_RE = re.compile(r"^GRADLE_EXIT=(-?\d+)\s*$")


@dataclass(frozen=True)
class StepSpec:
    name: str
    command: list[str]
    parse_vm_gradle_exit: bool = False
    workflow_step: str | None = None
    stdout_log_path: str | None = None
    vm_gradle_label: str | None = None


@dataclass(frozen=True)
class GitSnapshot:
    head: str | None
    tree: str | None
    dirty: bool | None
    worktree_fingerprint: str | None
    errors: dict[str, str]


CommandRunner = Callable[[StepSpec, Path], int]
GitQueryRunner = Callable[[list[str], Path], tuple[int, str, str]]
GitBytesRunner = Callable[[list[str], Path], tuple[int, bytes, bytes]]


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def default_vm_gradle_path() -> Path:
    return Path.home() / DEFAULT_VM_GRADLE_RELATIVE_PATH


def default_vm_gradle_log_dir() -> Path:
    return Path.home() / DEFAULT_VM_GRADLE_LOG_RELATIVE_DIR


def is_executable_file(path: Path) -> bool:
    return path.is_file() and os.access(path, os.X_OK)


def resolve_runner(requested: str, vm_gradle_path: Path | None = None) -> str:
    if requested not in ("auto", "vm", "direct"):
        raise ValueError(f"Unsupported runner: {requested}")
    if requested == "auto":
        candidate = vm_gradle_path if vm_gradle_path is not None else default_vm_gradle_path()
        return "vm" if is_executable_file(candidate) else "direct"
    return requested


def resolve_python_executable(is_windows: bool | None = None) -> str:
    win = (os.name == "nt") if is_windows is None else is_windows
    return sys.executable if win else "python3"


def build_gradle_args(mode: str, tests: Sequence[str] = ()) -> list[str]:
    if mode == "quick":
        args = list(QUICK_GRADLE_TASKS)
        for pattern in tests:
            if not pattern or not pattern.strip():
                raise ValueError("--tests パターンは空にできません")
            args.extend(["--tests", pattern])
        args.append("--no-daemon")
        return args
    if mode == "full":
        if tests:
            raise ValueError("--tests は quick モードでのみ指定できます")
        return list(FULL_GRADLE_ARGS)
    raise ValueError(f"Unsupported mode: {mode}")


def build_gradle_command(
    mode: str,
    gradle_args: Sequence[str],
    runner: str,
    repo_root: Path,
    vm_gradle_path: Path | None = None,
    is_windows: bool | None = None,
    label: str | None = None,
) -> list[str]:
    if runner == "vm":
        script_path = vm_gradle_path if vm_gradle_path is not None else default_vm_gradle_path()
        vm_label = label if label is not None else f"verify-{mode}"
        return [
            "bash",
            str(script_path),
            vm_label,
            str(repo_root.resolve()),
            *gradle_args,
        ]
    if runner == "direct":
        win = (os.name == "nt") if is_windows is None else is_windows
        gradlew = str(repo_root / "gradlew.bat") if win else "./gradlew"
        return [gradlew, *gradle_args]
    raise ValueError(f"Unsupported runner: {runner}")


def _lwjgl_step_slug(configuration: str) -> str:
    if configuration == "debugRuntimeClasspath":
        return "debug-runtime"
    if configuration == "debugUnitTestRuntimeClasspath":
        return "debug-unit-test-runtime"
    return re.sub(r"[^a-zA-Z0-9_-]+", "-", configuration).lower()


def build_steps(
    mode: str,
    tests: Sequence[str] = (),
    runner: str = "direct",
    repo_root: Path | None = None,
    vm_gradle_path: Path | None = None,
    is_windows: bool | None = None,
    python_executable: str | None = None,
) -> list[StepSpec]:
    root = repo_root if repo_root is not None else default_repo_root()
    gradle_args = build_gradle_args(mode, tests)
    diff_steps = [
        StepSpec(name="git-diff-check", command=["git", "diff", "--check"]),
        StepSpec(name="git-diff-check-cached", command=["git", "diff", "--cached", "--check"]),
        StepSpec(name="git-diff-check-head", command=["git", "diff", "HEAD", "--check"]),
    ]

    if mode == "quick":
        gradle_command = build_gradle_command(
            mode=mode,
            gradle_args=gradle_args,
            runner=runner,
            repo_root=root,
            vm_gradle_path=vm_gradle_path,
            is_windows=is_windows,
        )
        return [
            *diff_steps,
            StepSpec(
                name="gradle-quick",
                command=gradle_command,
                parse_vm_gradle_exit=(runner == "vm"),
                vm_gradle_label=("verify-quick" if runner == "vm" else None),
            ),
        ]

    if mode != "full":
        raise ValueError(f"Unsupported mode: {mode}")

    py = (
        python_executable
        if python_executable is not None
        else resolve_python_executable(is_windows=is_windows)
    )
    full_gradle_command = build_gradle_command(
        mode="full",
        gradle_args=gradle_args,
        runner=runner,
        repo_root=root,
        vm_gradle_path=vm_gradle_path,
        is_windows=is_windows,
        label="verify-full",
    )

    lwjgl_steps: list[StepSpec] = []
    lwjgl_workflow_step = "Verify LWJGL is absent from normal APK and unit-test dependencies"
    for configuration in LWJGL_DEPENDENCY_CONFIGURATIONS:
        slug = _lwjgl_step_slug(configuration)
        vm_label = f"verify-full-deps-{slug}"
        dep_args = (
            ":app:dependencies",
            "--configuration",
            configuration,
            "--console=plain",
            "--no-daemon",
        )
        dep_command = build_gradle_command(
            mode="full",
            gradle_args=dep_args,
            runner=runner,
            repo_root=root,
            vm_gradle_path=vm_gradle_path,
            is_windows=is_windows,
            label=vm_label,
        )
        lwjgl_steps.append(
            StepSpec(
                name=f"ci-lwjgl-deps-{slug}",
                command=dep_command,
                parse_vm_gradle_exit=(runner == "vm"),
                workflow_step=lwjgl_workflow_step,
                stdout_log_path=f"app/build/reports/gpuMesaIsolation/{configuration}.txt",
                vm_gradle_label=(vm_label if runner == "vm" else None),
            )
        )
    lwjgl_steps.append(
        StepSpec(
            name="ci-lwjgl-isolation-verify",
            command=[py, "-B", "tools/verify/product_checks.py", "lwjgl-isolation"],
            workflow_step=lwjgl_workflow_step,
        )
    )

    return [
        *diff_steps,
        StepSpec(
            name="ci-release-tests",
            command=[py, "-B", "-m", "unittest", "discover", "-s", "tools/release", "-v"],
            workflow_step="Release notes and version history tests (no signing or publication)",
        ),
        StepSpec(
            name="ci-gpu-golden-tests",
            command=[py, "-B", "-m", "unittest", "discover", "-s", "tools/gpu-golden", "-v"],
            workflow_step="GPU golden tooling unit tests (no emulator)",
        ),
        StepSpec(
            name="ci-gpu-instance-evidence-tests",
            command=["pwsh", "-NoProfile", "-File", "./tools/gpu-golden/test_instance_evidence.ps1"],
            workflow_step="GPU instance evidence unit tests (no emulator)",
        ),
        StepSpec(
            name="ci-preview-timing-tests",
            command=[py, "-B", "-m", "unittest", "discover", "-s", "tools/preview-timing", "-v"],
            workflow_step="Preview timing summary unit tests",
        ),
        StepSpec(
            name="gradle-full",
            command=full_gradle_command,
            parse_vm_gradle_exit=(runner == "vm"),
            workflow_step="lint・unit・debug build",
            vm_gradle_label=("verify-full" if runner == "vm" else None),
        ),
        StepSpec(
            name="ci-retired-diagnostic-tests",
            command=[
                py,
                "-B",
                "-m",
                "unittest",
                "discover",
                "-s",
                "tools/diagnostic-retirement",
                "-v",
            ],
            workflow_step="Retired diagnostic entry points stay absent",
        ),
        StepSpec(
            name="ci-retired-diagnostic-verify",
            command=[
                py,
                "-B",
                "tools/diagnostic-retirement/verify_retired.py",
                ".",
                RETIRED_DEBUG_MANIFEST,
                RETIRED_RELEASE_MANIFEST,
            ],
            workflow_step="Retired diagnostic entry points stay absent",
        ),
        *lwjgl_steps,
        StepSpec(
            name="ci-dng-test-runner-check",
            command=[py, "-B", "tools/verify/product_checks.py", "dng-test-runner"],
            workflow_step="DNG test runner登録を確認",
        ),
        StepSpec(
            name="ci-apk-signature-and-hash",
            command=[py, "-B", "tools/verify/product_checks.py", "apk-signature-and-hash"],
            workflow_step="APKの署名・識別子・ハッシュを記録",
        ),
    ]


def parse_vm_gradle_exit_code(output_lines: Sequence[str]) -> int | None:
    parsed: int | None = None
    for line in output_lines:
        match = _GRADLE_EXIT_RE.match(line.rstrip("\r\n"))
        if match:
            parsed = int(match.group(1))
    return parsed


def _default_git_query_runner(command: list[str], cwd: Path) -> tuple[int, str, str]:
    try:
        completed = subprocess.run(
            command,
            cwd=cwd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
    except OSError as exc:
        return (127, "", str(exc))
    return (completed.returncode, completed.stdout, completed.stderr)


def _default_git_bytes_runner(command: list[str], cwd: Path) -> tuple[int, bytes, bytes]:
    try:
        completed = subprocess.run(
            command,
            cwd=cwd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
    except OSError as exc:
        return (127, b"", str(exc).encode("utf-8", errors="replace"))
    return (completed.returncode, completed.stdout, completed.stderr)


def parse_untracked_paths_from_porcelain_z(status_bytes: bytes) -> list[bytes]:
    if not status_bytes:
        return []
    tokens = status_bytes.split(b"\0")
    untracked: list[bytes] = []
    idx = 0
    while idx < len(tokens):
        entry = tokens[idx]
        idx += 1
        if not entry:
            continue
        if len(entry) < 4 or entry[2:3] != b" ":
            continue
        status_xy = entry[:2]
        path_bytes = entry[3:]
        if b"R" in status_xy or b"C" in status_xy:
            # Rename/copy entries are followed by an extra NUL-terminated original path.
            idx += 1
        elif status_xy == b"??":
            untracked.append(path_bytes)
    return sorted(untracked)


def _update_framed(hasher: "hashlib._Hash", tag: bytes, data: bytes) -> None:
    hasher.update(tag)
    hasher.update(b":")
    hasher.update(str(len(data)).encode("ascii"))
    hasher.update(b":")
    hasher.update(data)
    hasher.update(b"\n")


def _hash_untracked_entry(
    hasher: "hashlib._Hash",
    repo_root: Path,
    rel_path_bytes: bytes,
) -> None:
    rel_path = os.fsdecode(rel_path_bytes)
    full_path = repo_root / rel_path
    _update_framed(hasher, b"untracked-path", rel_path_bytes)
    st = os.lstat(full_path)
    if stat.S_ISLNK(st.st_mode):
        target = os.fsencode(os.readlink(full_path))
        _update_framed(hasher, b"untracked-symlink", target)
    elif stat.S_ISREG(st.st_mode):
        mode_bytes = b"100755" if (st.st_mode & 0o111) else b"100644"
        _update_framed(hasher, b"untracked-mode", mode_bytes)
        file_hasher = hashlib.sha256()
        with full_path.open("rb") as fh:
            while True:
                chunk = fh.read(65536)
                if not chunk:
                    break
                file_hasher.update(chunk)
        _update_framed(hasher, b"untracked-file-sha256", file_hasher.hexdigest().encode("ascii"))
    elif stat.S_ISDIR(st.st_mode):
        _update_framed(hasher, b"untracked-dir", b"dir")
    else:
        _update_framed(hasher, b"untracked-other", str(st.st_mode).encode("ascii"))


def _adapt_text_git_runner_to_bytes(text_runner: GitQueryRunner) -> GitBytesRunner:
    def wrapped(command: list[str], cwd: Path) -> tuple[int, bytes, bytes]:
        rc, stdout, stderr = text_runner(command, cwd)
        return (
            rc,
            stdout.encode("utf-8", errors="surrogateescape"),
            stderr.encode("utf-8", errors="surrogateescape"),
        )

    return wrapped


def resolve_git_snapshot(
    repo_root: Path,
    git_query_runner: GitQueryRunner | None = None,
    git_bytes_runner: GitBytesRunner | None = None,
) -> GitSnapshot:
    text_runner = git_query_runner if git_query_runner is not None else _default_git_query_runner
    if git_bytes_runner is not None:
        bytes_runner = git_bytes_runner
    elif git_query_runner is not None:
        bytes_runner = _adapt_text_git_runner_to_bytes(git_query_runner)
    else:
        bytes_runner = _default_git_bytes_runner

    values: dict[str, str | None] = {"head": None, "tree": None}
    errors: dict[str, str] = {}
    for key, cmd in (
        ("head", ["git", "rev-parse", "HEAD"]),
        ("tree", ["git", "rev-parse", "HEAD^{tree}"]),
    ):
        rc, stdout, stderr = text_runner(cmd, repo_root)
        value = stdout.strip()
        if rc == 0 and value:
            values[key] = value
        else:
            detail = stderr.strip() or f"exit_code={rc}"
            errors[key] = f"{' '.join(cmd)} failed: {detail}"

    status_cmd = ["git", "status", "--porcelain=v1", "--untracked-files=all", "-z"]
    status_rc, status_bytes, status_stderr = bytes_runner(status_cmd, repo_root)
    dirty: bool | None = None
    if status_rc == 0:
        dirty = bool(status_bytes)
    else:
        detail = status_stderr.decode("utf-8", errors="replace").strip() or f"exit_code={status_rc}"
        errors["status"] = f"{' '.join(status_cmd)} failed: {detail}"

    worktree_fingerprint: str | None = None
    if values["tree"] is not None and dirty is not None:
        diff_head_cmd = ["git", "diff", "--binary", "--full-index", "--no-ext-diff", "HEAD"]
        diff_cached_cmd = ["git", "diff", "--cached", "--binary", "--full-index", "--no-ext-diff"]
        dh_rc, dh_bytes, dh_stderr = bytes_runner(diff_head_cmd, repo_root)
        dc_rc, dc_bytes, dc_stderr = bytes_runner(diff_cached_cmd, repo_root)
        if dh_rc != 0:
            detail = dh_stderr.decode("utf-8", errors="replace").strip() or f"exit_code={dh_rc}"
            errors["diff_head"] = f"{' '.join(diff_head_cmd)} failed: {detail}"
        if dc_rc != 0:
            detail = dc_stderr.decode("utf-8", errors="replace").strip() or f"exit_code={dc_rc}"
            errors["diff_cached"] = f"{' '.join(diff_cached_cmd)} failed: {detail}"
        if dh_rc == 0 and dc_rc == 0:
            hasher = hashlib.sha256()
            _update_framed(hasher, b"version", b"worktree-v1")
            _update_framed(hasher, b"head-tree", values["tree"].encode("ascii"))
            _update_framed(hasher, b"status-z", status_bytes)
            _update_framed(hasher, b"diff-head", dh_bytes)
            _update_framed(hasher, b"diff-cached", dc_bytes)
            try:
                for rel_bytes in parse_untracked_paths_from_porcelain_z(status_bytes):
                    _hash_untracked_entry(hasher, repo_root, rel_bytes)
            except OSError as exc:
                errors["worktree_fingerprint"] = f"untracked file read failed: {exc}"
            else:
                worktree_fingerprint = f"sha256:{hasher.hexdigest()}"

    return GitSnapshot(
        head=values["head"],
        tree=values["tree"],
        dirty=dirty,
        worktree_fingerprint=worktree_fingerprint,
        errors=errors,
    )


def _default_command_runner(
    step: StepSpec,
    cwd: Path,
    vm_gradle_log_dir: Path | None = None,
) -> int:
    if not step.parse_vm_gradle_exit:
        try:
            if step.stdout_log_path is None:
                completed = subprocess.run(step.command, cwd=cwd, check=False)
                return completed.returncode
            target_log = cwd / step.stdout_log_path
            target_log.parent.mkdir(parents=True, exist_ok=True)
            with target_log.open("wb") as log_file:
                completed = subprocess.run(step.command, cwd=cwd, stdout=log_file, check=False)
            return completed.returncode
        except FileNotFoundError as exc:
            print(f"error: command not found: {step.command[0]} ({exc})", file=sys.stderr)
            return 127
        except PermissionError as exc:
            print(f"error: permission denied: {step.command[0]} ({exc})", file=sys.stderr)
            return 126
        except OSError as exc:
            print(f"error: failed to run {step.command[0]}: {exc}", file=sys.stderr)
            return 1

    # vm-gradle.sh prints GRADLE_EXIT=<rc> but its final awk command may exit 0 even when Gradle failed.
    captured_lines: list[str] = []
    try:
        proc = subprocess.Popen(
            step.command,
            cwd=cwd,
            stdout=subprocess.PIPE,
            stderr=None,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except FileNotFoundError as exc:
        print(f"error: command not found: {step.command[0]} ({exc})", file=sys.stderr)
        return 127
    except PermissionError as exc:
        print(f"error: permission denied: {step.command[0]} ({exc})", file=sys.stderr)
        return 126
    except OSError as exc:
        print(f"error: failed to run {step.command[0]}: {exc}", file=sys.stderr)
        return 1

    assert proc.stdout is not None
    last_ended_with_newline = True
    for line in proc.stdout:
        captured_lines.append(line)
        sys.stdout.write(line)
        sys.stdout.flush()
        last_ended_with_newline = line.endswith("\n")
    proc.stdout.close()
    returncode = proc.wait()
    if captured_lines and not last_ended_with_newline:
        sys.stdout.write("\n")
        sys.stdout.flush()

    parsed_gradle_exit = parse_vm_gradle_exit_code(captured_lines)
    effective_rc = (
        parsed_gradle_exit if (returncode == 0 and parsed_gradle_exit is not None) else returncode
    )

    if effective_rc == 0 and step.stdout_log_path is not None:
        if not step.vm_gradle_label:
            print(
                f"error: vm_gradle_label missing for log capture step {step.name}",
                file=sys.stderr,
            )
            return 1
        log_dir = vm_gradle_log_dir if vm_gradle_log_dir is not None else default_vm_gradle_log_dir()
        source_log = log_dir / f"gradle-{step.vm_gradle_label}.log"
        if not source_log.is_file():
            print(f"error: expected vm-gradle log not found: {source_log}", file=sys.stderr)
            return 1
        target_log = cwd / step.stdout_log_path
        target_log.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source_log, target_log)

    return effective_rc


def _iso_now() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def write_result_json(report_path: Path, payload: dict[str, object]) -> None:
    report_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = report_path.with_name(f"{report_path.name}.tmp.{os.getpid()}")
    tmp_path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    os.replace(tmp_path, report_path)


def run_verify(
    mode: str,
    tests: Sequence[str] = (),
    requested_runner: str = "auto",
    repo_root: Path | None = None,
    vm_gradle_path: Path | None = None,
    is_windows: bool | None = None,
    command_runner: CommandRunner | None = None,
    git_query_runner: GitQueryRunner | None = None,
    git_bytes_runner: GitBytesRunner | None = None,
    report_path: Path | None = None,
    clock: Callable[[], float] = time.monotonic,
    now_iso: Callable[[], str] = _iso_now,
) -> dict[str, object]:
    root = repo_root if repo_root is not None else default_repo_root()
    resolved_runner = resolve_runner(requested_runner, vm_gradle_path=vm_gradle_path)
    steps = build_steps(
        mode=mode,
        tests=tests,
        runner=resolved_runner,
        repo_root=root,
        vm_gradle_path=vm_gradle_path,
        is_windows=is_windows,
    )
    executor = command_runner if command_runner is not None else _default_command_runner

    started_at = now_iso()
    snapshot = resolve_git_snapshot(
        root,
        git_query_runner=git_query_runner,
        git_bytes_runner=git_bytes_runner,
    )

    executed_steps: list[dict[str, object]] = []
    overall_pass = True
    for step in steps:
        t0 = clock()
        exit_code = int(executor(step, root))
        duration_sec = round(max(0.0, clock() - t0), 3)
        executed_steps.append(
            {
                "name": step.name,
                "command": list(step.command),
                "exit_code": exit_code,
                "duration_sec": duration_sec,
            }
        )
        if exit_code != 0:
            overall_pass = False
            break

    finished_at = now_iso()
    payload: dict[str, object] = {
        "mode": mode,
        "runner": resolved_runner,
        "head": snapshot.head,
        "tree": snapshot.tree,
        "dirty": snapshot.dirty,
        "worktree_fingerprint": snapshot.worktree_fingerprint,
        "started_at": started_at,
        "finished_at": finished_at,
        "steps": executed_steps,
        "result": "pass" if overall_pass else "fail",
    }
    if snapshot.errors:
        payload["git_errors"] = snapshot.errors

    target_report = report_path if report_path is not None else (root / REPORT_RELATIVE_PATH)
    write_result_json(target_report, payload)
    return payload


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="cinematic-camera 共有自己検証スクリプト（quick / full）",
    )
    parser.add_argument(
        "mode",
        choices=("quick", "full"),
        help="検証モード（quick: VM自己検証向け、full: CI相当）",
    )
    parser.add_argument(
        "--tests",
        action="append",
        dest="tests",
        default=[],
        metavar="PATTERN",
        help="quick モードで :app:testDebugUnitTest に渡す --tests フィルタ（複数指定可）",
    )
    parser.add_argument(
        "--runner",
        choices=("auto", "vm", "direct"),
        default="auto",
        help="Gradle 実行経路（既定: auto）",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.mode == "full" and args.tests:
        parser.error("--tests は quick モードでのみ指定できます")
    for pattern in args.tests:
        if not pattern or not pattern.strip():
            parser.error("--tests パターンは空にできません")

    payload = run_verify(
        mode=args.mode,
        tests=args.tests,
        requested_runner=args.runner,
    )
    one_line = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    print(f"{VERIFY_RESULT_PREFIX}{one_line}", flush=True)
    return 0 if payload["result"] == "pass" else 1


if __name__ == "__main__":
    raise SystemExit(main())
