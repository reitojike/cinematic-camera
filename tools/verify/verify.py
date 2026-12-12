#!/usr/bin/env python3
"""共有 verify スクリプト（quick / full モードの自己検証を1本化する）。"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from typing import Callable, Sequence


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

REPORT_RELATIVE_PATH = Path("app") / "build" / "reports" / "verify" / "verify-result.json"
DEFAULT_VM_GRADLE_RELATIVE_PATH = Path("tools") / "vm-gradle.sh"
VERIFY_RESULT_PREFIX = "VERIFY_RESULT_JSON="
_GRADLE_EXIT_RE = re.compile(r"^GRADLE_EXIT=(-?\d+)\s*$")


@dataclass(frozen=True)
class StepSpec:
    name: str
    command: list[str]
    parse_vm_gradle_exit: bool = False


CommandRunner = Callable[[StepSpec, Path], int]
GitQueryRunner = Callable[[list[str], Path], tuple[int, str, str]]


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def default_vm_gradle_path() -> Path:
    return Path.home() / DEFAULT_VM_GRADLE_RELATIVE_PATH


def is_executable_file(path: Path) -> bool:
    return path.is_file() and os.access(path, os.X_OK)


def resolve_runner(requested: str, vm_gradle_path: Path | None = None) -> str:
    if requested not in ("auto", "vm", "direct"):
        raise ValueError(f"Unsupported runner: {requested}")
    if requested == "auto":
        candidate = vm_gradle_path if vm_gradle_path is not None else default_vm_gradle_path()
        return "vm" if is_executable_file(candidate) else "direct"
    return requested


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
) -> list[str]:
    if runner == "vm":
        script_path = vm_gradle_path if vm_gradle_path is not None else default_vm_gradle_path()
        return [
            "bash",
            str(script_path),
            f"verify-{mode}",
            str(repo_root.resolve()),
            *gradle_args,
        ]
    if runner == "direct":
        win = (os.name == "nt") if is_windows is None else is_windows
        gradlew = str(repo_root / "gradlew.bat") if win else "./gradlew"
        return [gradlew, *gradle_args]
    raise ValueError(f"Unsupported runner: {runner}")


def build_steps(
    mode: str,
    tests: Sequence[str] = (),
    runner: str = "direct",
    repo_root: Path | None = None,
    vm_gradle_path: Path | None = None,
    is_windows: bool | None = None,
) -> list[StepSpec]:
    root = repo_root if repo_root is not None else default_repo_root()
    gradle_args = build_gradle_args(mode, tests)
    gradle_command = build_gradle_command(
        mode=mode,
        gradle_args=gradle_args,
        runner=runner,
        repo_root=root,
        vm_gradle_path=vm_gradle_path,
        is_windows=is_windows,
    )
    return [
        StepSpec(name="git-diff-check", command=["git", "diff", "--check"]),
        StepSpec(name="git-diff-check-cached", command=["git", "diff", "--cached", "--check"]),
        StepSpec(name="git-diff-check-head", command=["git", "diff", "HEAD", "--check"]),
        StepSpec(
            name=f"gradle-{mode}",
            command=gradle_command,
            parse_vm_gradle_exit=(runner == "vm"),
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


def resolve_git_metadata(
    repo_root: Path,
    git_query_runner: GitQueryRunner | None = None,
) -> tuple[str | None, str | None, dict[str, str]]:
    runner = git_query_runner if git_query_runner is not None else _default_git_query_runner
    values: dict[str, str | None] = {"head": None, "tree": None}
    errors: dict[str, str] = {}
    queries = (
        ("head", ["git", "rev-parse", "HEAD"]),
        ("tree", ["git", "rev-parse", "HEAD^{tree}"]),
    )
    for key, cmd in queries:
        rc, stdout, stderr = runner(cmd, repo_root)
        value = stdout.strip()
        if rc == 0 and value:
            values[key] = value
        else:
            detail = stderr.strip() or f"exit_code={rc}"
            errors[key] = f"{' '.join(cmd)} failed: {detail}"
    return values["head"], values["tree"], errors


def _default_command_runner(step: StepSpec, cwd: Path) -> int:
    if not step.parse_vm_gradle_exit:
        try:
            completed = subprocess.run(step.command, cwd=cwd, check=False)
        except FileNotFoundError as exc:
            print(f"error: command not found: {step.command[0]} ({exc})", file=sys.stderr)
            return 127
        except PermissionError as exc:
            print(f"error: permission denied: {step.command[0]} ({exc})", file=sys.stderr)
            return 126
        except OSError as exc:
            print(f"error: failed to run {step.command[0]}: {exc}", file=sys.stderr)
            return 1
        return completed.returncode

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
    if returncode == 0 and parsed_gradle_exit is not None:
        return parsed_gradle_exit
    return returncode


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
    head, tree, git_errors = resolve_git_metadata(root, git_query_runner=git_query_runner)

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
        "head": head,
        "tree": tree,
        "started_at": started_at,
        "finished_at": finished_at,
        "steps": executed_steps,
        "result": "pass" if overall_pass else "fail",
    }
    if git_errors:
        payload["git_errors"] = git_errors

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
