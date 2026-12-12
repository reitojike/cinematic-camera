#!/usr/bin/env python3
"""android.yml の product ジョブにおける APK・依存関係の検証ステップを実行するヘルパー。"""

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import Callable, Mapping, Sequence
import zipfile


LWJGL_DEPENDENCY_CONFIGURATIONS: tuple[str, ...] = (
    "debugRuntimeClasspath",
    "debugUnitTestRuntimeClasspath",
)
GPU_MESA_ISOLATION_REPORT_DIR = Path("app") / "build" / "reports" / "gpuMesaIsolation"
DEBUG_APK_RELATIVE_PATH = Path("app") / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
DEBUG_APK_SHA256SUMS_RELATIVE_PATH = (
    Path("app") / "build" / "outputs" / "apk" / "debug" / "SHA256SUMS.txt"
)
ANDROID_TEST_APK_RELATIVE_PATH = (
    Path("app") / "build" / "outputs" / "apk" / "androidTest" / "debug" / "app-debug-androidTest.apk"
)
BUILD_TOOLS_VERSION = "36.0.0"
EXPECTED_PACKAGE_NAME = "dev.cinematic.p0"
REQUIRED_DNG_TEST_RUNNERS: tuple[str, ...] = (
    "androidx.test.runner.AndroidJUnitRunner",
    "dev.cinematic.p0.rawcapture.DngHandoffInstrumentation",
)

_VERSION_CODE_FALLBACK_RE = re.compile(
    r'providers\.environmentVariable\(\s*"CINEMATIC_VERSION_CODE"\s*\)'
    r"\.orNull\?\.toInt\(\)\s*\?:\s*(\d+)"
)

SubprocessRunner = Callable[
    [list[str], Path, Mapping[str, str]],
    tuple[int, str, str],
]


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def _unescape_java_properties_value(raw: str) -> str:
    out: list[str] = []
    i = 0
    while i < len(raw):
        ch = raw[i]
        if ch == "\\" and i + 1 < len(raw):
            nxt = raw[i + 1]
            if nxt == "n":
                out.append("\n")
            elif nxt == "r":
                out.append("\r")
            elif nxt == "t":
                out.append("\t")
            else:
                out.append(nxt)
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _read_sdk_dir_from_local_properties(repo_root: Path) -> Path | None:
    local_props = repo_root / "local.properties"
    if not local_props.is_file():
        return None
    for raw_line in local_props.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        match = re.match(r"^sdk\.dir\s*[:=]\s*(.*)$", line)
        if match:
            value = _unescape_java_properties_value(match.group(1).strip())
            if value:
                return Path(value)
    return None


def resolve_android_home(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    home_dir: Path | None = None,
) -> Path:
    source_env = os.environ if env is None else env
    candidates: list[Path] = []
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = source_env.get(key, "").strip()
        if value:
            candidates.append(Path(value))
    from_props = _read_sdk_dir_from_local_properties(repo_root)
    if from_props is not None:
        candidates.append(from_props)
    base_home = Path.home() if home_dir is None else home_dir
    candidates.append(base_home / "Android" / "Sdk")

    for candidate in candidates:
        if candidate.is_dir():
            return candidate
    raise FileNotFoundError(
        "Android SDK directory not found (checked ANDROID_HOME, ANDROID_SDK_ROOT, "
        "local.properties sdk.dir, and ~/Android/Sdk)"
    )


def build_sdk_tool_env(
    env: Mapping[str, str] | None = None,
    home_dir: Path | None = None,
    is_windows: bool | None = None,
) -> dict[str, str]:
    result = dict(os.environ if env is None else env)
    win = (os.name == "nt") if is_windows is None else is_windows
    if not result.get("JAVA_HOME", "").strip() and shutil.which("java", path=result.get("PATH")) is None:
        base_home = Path.home() if home_dir is None else home_dir
        jdk_candidate = base_home / "tools" / "jdk-25"
        java_bin = jdk_candidate / "bin" / ("java.exe" if win else "java")
        if java_bin.is_file():
            result["JAVA_HOME"] = str(jdk_candidate)
            existing_path = result.get("PATH", "")
            sep = ";" if win else os.pathsep
            result["PATH"] = f"{jdk_candidate / 'bin'}{sep}{existing_path}" if existing_path else str(
                jdk_candidate / "bin"
            )
    return result


def resolve_sdk_tool(
    android_home: Path,
    relative_parts: Sequence[str],
    windows_suffix: str,
    is_windows: bool | None = None,
) -> Path:
    win = (os.name == "nt") if is_windows is None else is_windows
    tool = android_home.joinpath(*relative_parts)
    if win and windows_suffix:
        tool = tool.with_name(f"{tool.name}{windows_suffix}")
    if not tool.is_file():
        raise FileNotFoundError(f"Required Android SDK tool not found: {tool}")
    return tool


def resolve_expected_version_code(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
) -> str:
    source_env = os.environ if env is None else env
    env_vc = source_env.get("CINEMATIC_VERSION_CODE", "").strip()
    if env_vc:
        return env_vc
    gradle_file = repo_root / "app" / "build.gradle.kts"
    if not gradle_file.is_file():
        raise FileNotFoundError(f"Cannot resolve default versionCode: {gradle_file} not found")
    content = gradle_file.read_text(encoding="utf-8")
    match = _VERSION_CODE_FALLBACK_RE.search(content)
    if not match:
        raise RuntimeError(
            "Could not parse default CINEMATIC_VERSION_CODE fallback from app/build.gradle.kts"
        )
    return match.group(1)


def _default_subprocess_runner(
    command: list[str],
    cwd: Path,
    env: Mapping[str, str],
) -> tuple[int, str, str]:
    try:
        completed = subprocess.run(
            command,
            cwd=cwd,
            env=dict(env),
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


def check_lwjgl_isolation(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    runner: SubprocessRunner | None = None,
    is_windows: bool | None = None,
) -> None:
    report_dir = repo_root / GPU_MESA_ISOLATION_REPORT_DIR
    report_dir.mkdir(parents=True, exist_ok=True)

    for configuration in LWJGL_DEPENDENCY_CONFIGURATIONS:
        report_file = report_dir / f"{configuration}.txt"
        if not report_file.is_file():
            raise RuntimeError(f"Missing Gradle dependency report: {report_file}")
        content = report_file.read_text(encoding="utf-8", errors="replace")
        if configuration not in content:
            raise RuntimeError(
                f"Dependency report {report_file} does not contain expected configuration {configuration}"
            )
        leaks = [line for line in content.splitlines() if "org.lwjgl:" in line]
        if leaks:
            for line in leaks:
                print(line)
            raise RuntimeError(f"LWJGL leaked into normal {configuration}")

    apk = repo_root / DEBUG_APK_RELATIVE_PATH
    if not apk.is_file():
        raise FileNotFoundError(f"Debug APK not found: {apk}")

    with zipfile.ZipFile(apk, "r") as zf:
        apk_entries = zf.namelist()
    apk_files_report = report_dir / "apk-files.txt"
    apk_files_report.write_text("\n".join(apk_entries) + ("\n" if apk_entries else ""), encoding="utf-8")

    android_home = resolve_android_home(repo_root, env=env)
    apkanalyzer = resolve_sdk_tool(
        android_home,
        ("cmdline-tools", "latest", "bin", "apkanalyzer"),
        windows_suffix=".bat",
        is_windows=is_windows,
    )
    tool_env = build_sdk_tool_env(env=env, is_windows=is_windows)
    exec_fn = _default_subprocess_runner if runner is None else runner
    rc, stdout, stderr = exec_fn(
        [str(apkanalyzer), "dex", "packages", "--defined-only", str(apk)],
        repo_root,
        tool_env,
    )
    if rc != 0:
        detail = stderr.strip() or stdout.strip() or f"exit_code={rc}"
        raise RuntimeError(f"apkanalyzer failed ({rc}): {detail}")

    dex_packages_report = report_dir / "apk-dex-packages.txt"
    dex_packages_report.write_text(stdout, encoding="utf-8")

    native_leaks = [entry for entry in apk_entries if "lwjgl" in entry.lower()]
    dex_leaks = [line for line in stdout.splitlines() if "org.lwjgl" in line]
    if native_leaks or dex_leaks:
        for line in native_leaks + dex_leaks:
            print(line)
        raise RuntimeError("LWJGL native or classes leaked into normal APK")

    print(
        "GPU_MESA_ISOLATION PASS: no LWJGL in normal debug runtime, unit-test runtime, "
        "APK natives or DEX packages"
    )


def check_dng_test_runner(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    runner: SubprocessRunner | None = None,
    is_windows: bool | None = None,
) -> None:
    apk = repo_root / ANDROID_TEST_APK_RELATIVE_PATH
    if not apk.is_file():
        raise FileNotFoundError(f"AndroidTest APK not found: {apk}")

    android_home = resolve_android_home(repo_root, env=env)
    aapt = resolve_sdk_tool(
        android_home,
        ("build-tools", BUILD_TOOLS_VERSION, "aapt"),
        windows_suffix=".exe",
        is_windows=is_windows,
    )
    tool_env = build_sdk_tool_env(env=env, is_windows=is_windows)
    exec_fn = _default_subprocess_runner if runner is None else runner
    rc, stdout, stderr = exec_fn(
        [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"],
        repo_root,
        tool_env,
    )
    if rc != 0:
        detail = stderr.strip() or stdout.strip() or f"exit_code={rc}"
        raise RuntimeError(f"aapt dump xmltree failed ({rc}): {detail}")

    for runner_name in REQUIRED_DNG_TEST_RUNNERS:
        needle = f'"{runner_name}"'
        if needle not in stdout:
            raise RuntimeError(
                f"Required test instrumentation runner missing from androidTest manifest: {runner_name}"
            )
    print(f"DNG_TEST_RUNNER PASS: verified {', '.join(REQUIRED_DNG_TEST_RUNNERS)}")


def check_apk_signature_and_hash(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    runner: SubprocessRunner | None = None,
    is_windows: bool | None = None,
) -> str:
    apk = repo_root / DEBUG_APK_RELATIVE_PATH
    if not apk.is_file():
        raise FileNotFoundError(f"Debug APK not found: {apk}")

    android_home = resolve_android_home(repo_root, env=env)
    apksigner = resolve_sdk_tool(
        android_home,
        ("build-tools", BUILD_TOOLS_VERSION, "apksigner"),
        windows_suffix=".bat",
        is_windows=is_windows,
    )
    aapt = resolve_sdk_tool(
        android_home,
        ("build-tools", BUILD_TOOLS_VERSION, "aapt"),
        windows_suffix=".exe",
        is_windows=is_windows,
    )
    tool_env = build_sdk_tool_env(env=env, is_windows=is_windows)
    exec_fn = _default_subprocess_runner if runner is None else runner

    rc, stdout, stderr = exec_fn(
        [str(apksigner), "verify", "--verbose", "--print-certs", str(apk)],
        repo_root,
        tool_env,
    )
    if stdout:
        print(stdout, end="" if stdout.endswith("\n") else "\n")
    if rc != 0:
        detail = stderr.strip() or stdout.strip() or f"exit_code={rc}"
        raise RuntimeError(f"apksigner verify failed ({rc}): {detail}")

    rc, badging, stderr = exec_fn(
        [str(aapt), "dump", "badging", str(apk)],
        repo_root,
        tool_env,
    )
    if rc != 0:
        detail = stderr.strip() or badging.strip() or f"exit_code={rc}"
        raise RuntimeError(f"aapt dump badging failed ({rc}): {detail}")

    expected_vc = resolve_expected_version_code(repo_root, env=env)
    pattern = re.compile(
        rf"^package: name='{re.escape(EXPECTED_PACKAGE_NAME)}' "
        rf"versionCode='{re.escape(expected_vc)}'",
        re.MULTILINE,
    )
    match = pattern.search(badging)
    if not match:
        raise RuntimeError(
            f"APK package/versionCode mismatch (expected package='{EXPECTED_PACKAGE_NAME}', "
            f"versionCode='{expected_vc}')"
        )

    hasher = hashlib.sha256()
    with apk.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            hasher.update(chunk)
    digest = hasher.hexdigest()
    sha_line = f"{digest}  {DEBUG_APK_RELATIVE_PATH.as_posix()}\n"
    sha_file = repo_root / DEBUG_APK_SHA256SUMS_RELATIVE_PATH
    sha_file.parent.mkdir(parents=True, exist_ok=True)
    sha_file.write_text(sha_line, encoding="utf-8")
    print(sha_line, end="")
    return digest


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="android.yml の product ジョブにおける APK・依存関係検証ヘルパー",
    )
    parser.add_argument(
        "check",
        choices=("lwjgl-isolation", "dng-test-runner", "apk-signature-and-hash"),
        help="実行する検証項目",
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=None,
        help="リポジトリルート（既定: 自動解決）",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    repo_root = args.repo_root if args.repo_root is not None else default_repo_root()
    try:
        if args.check == "lwjgl-isolation":
            check_lwjgl_isolation(repo_root)
        elif args.check == "dng-test-runner":
            check_dng_test_runner(repo_root)
        elif args.check == "apk-signature-and-hash":
            check_apk_signature_and_hash(repo_root)
    except Exception as exc:  # noqa: BLE001 - CLI boundary reports check failures cleanly
        print(f"error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
