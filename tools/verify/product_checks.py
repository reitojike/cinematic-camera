#!/usr/bin/env python3
"""android.yml の必須ジョブ（product / product-jni-isolation / mesa）の検証・環境判定ヘルパー。"""

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Callable, Mapping, Sequence
import zipfile


sys.dont_write_bytecode = True

EXIT_CODE_UNVERIFIED = 3
UNVERIFIED_REASON_PREFIX = "UNVERIFIED_REASON="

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
NDK_VERSION = "29.0.14206865"
EXPECTED_PACKAGE_NAME = "dev.cinematic.p0"
REQUIRED_DNG_TEST_RUNNERS: tuple[str, ...] = (
    "androidx.test.runner.AndroidJUnitRunner",
    "dev.cinematic.p0.rawcapture.DngHandoffInstrumentation",
)
REQUIRED_JNI_ABIS: tuple[str, ...] = ("arm64-v8a", "x86_64")
JNI_LIBRARY_NAME = "libcinematic_dng.so"
REQUIRED_PRODUCT_JNI_SYMBOL = "Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decode24"
FORBIDDEN_DIAGNOSTIC_JNI_PREFIX = "Java_dev_cinematic_rawprobe_"
MESA_MANIFEST_RELATIVE_PATH = Path("tools") / "gpu-mesa" / "mesa-debs-manifest.txt"
MESA_INSTALL_RECORD_RELATIVE_PATH = Path("mesa-install-record") / "dpkg-after.txt"
MESA_KEY_SEED_PACKAGES: tuple[str, ...] = (
    "libegl1",
    "libgles2",
    "libegl-mesa0",
    "libgl1-mesa-dri",
)

_VERSION_CODE_FALLBACK_RE = re.compile(
    r'providers\.environmentVariable\(\s*"CINEMATIC_VERSION_CODE"\s*\)'
    r"\.orNull\?\.toInt\(\)\s*\?:\s*(\d+)"
)
_SHA256SUM_LINE_RE = re.compile(r"^([0-9a-fA-F]{64}) [ *](.+)$")
_DT_NEEDED_LIBOMP_RE = re.compile(r"NEEDED.*\[libomp\.so\]")
_MESA_INSTALL_RECORD_LINE_RE = re.compile(
    r"^(\S+) class=([AB]) source=(runner|stored) (\S+) install ok installed$"
)


class EnvironmentUnavailableError(Exception):
    """検証に必要なローカルツール・環境前提が満たされていない場合の例外。"""


SubprocessRunner = Callable[
    [list[str], Path, Mapping[str, str]],
    tuple[int, str, str],
]
WhichFn = Callable[[str], str | None]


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
    raise EnvironmentUnavailableError(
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
        raise EnvironmentUnavailableError(f"Required Android SDK tool not found: {tool}")
    return tool


def resolve_ndk_readelf(
    android_home: Path,
    is_windows: bool | None = None,
    platform_name: str | None = None,
) -> Path:
    plat = sys.platform if platform_name is None else platform_name
    win = (os.name == "nt") if is_windows is None else is_windows
    if win or plat.startswith("win"):
        host_dirs: tuple[str, ...] = ("windows-x86_64",)
        binary = "llvm-readelf.exe"
    elif plat == "darwin":
        host_dirs = ("darwin-x86_64", "darwin-arm64")
        binary = "llvm-readelf"
    else:
        host_dirs = ("linux-x86_64",)
        binary = "llvm-readelf"

    prebuilt_root = android_home / "ndk" / NDK_VERSION / "toolchains" / "llvm" / "prebuilt"
    checked: list[Path] = []
    for host in host_dirs:
        candidate = prebuilt_root / host / "bin" / binary
        checked.append(candidate)
        if candidate.is_file():
            return candidate

    checked_str = ", ".join(str(p) for p in checked)
    raise EnvironmentUnavailableError(
        f"Required Android NDK {NDK_VERSION} llvm-readelf not found (checked: {checked_str})"
    )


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

    native_leaks = [entry for entry in apk_entries if "lwjgl" in entry.lower()]
    if native_leaks:
        for line in native_leaks:
            print(line)
        raise RuntimeError("LWJGL native or classes leaked into normal APK")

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

    dex_leaks = [line for line in stdout.splitlines() if "org.lwjgl" in line]
    if dex_leaks:
        for line in dex_leaks:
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


def _sha256_file(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            hasher.update(chunk)
    return hasher.hexdigest()


def check_product_apk_checksum(repo_root: Path) -> None:
    sha_file = repo_root / DEBUG_APK_SHA256SUMS_RELATIVE_PATH
    if not sha_file.is_file():
        raise FileNotFoundError(f"Product APK checksum file not found: {sha_file}")

    lines = [line for line in sha_file.read_text(encoding="utf-8").splitlines() if line.strip()]
    if not lines:
        raise RuntimeError(f"Checksum file is empty: {sha_file}")

    expected_apk_rel = DEBUG_APK_RELATIVE_PATH.as_posix()
    verified_paths: set[str] = set()
    for line in lines:
        match = _SHA256SUM_LINE_RE.match(line)
        if not match:
            raise RuntimeError(f"Malformed checksum line in {sha_file}: {line!r}")
        expected_digest = match.group(1).lower()
        rel_path_str = match.group(2)
        target = repo_root / rel_path_str
        if not target.is_file():
            raise FileNotFoundError(f"Checksum target file not found: {target}")
        actual_digest = _sha256_file(target)
        if actual_digest != expected_digest:
            raise RuntimeError(
                f"SHA256 checksum mismatch for {rel_path_str}: "
                f"expected={expected_digest} actual={actual_digest}"
            )
        verified_paths.add(Path(rel_path_str).as_posix())

    if expected_apk_rel not in verified_paths:
        raise RuntimeError(
            f"Checksum file {sha_file} does not cover {expected_apk_rel}"
        )
    print(f"PRODUCT_APK_CHECKSUM PASS: verified {len(verified_paths)} file(s)")


def check_product_jni_isolation(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    runner: SubprocessRunner | None = None,
    is_windows: bool | None = None,
    platform_name: str | None = None,
) -> None:
    android_home = resolve_android_home(repo_root, env=env)
    readelf = resolve_ndk_readelf(
        android_home,
        is_windows=is_windows,
        platform_name=platform_name,
    )

    apk = repo_root / DEBUG_APK_RELATIVE_PATH
    if not apk.is_file():
        raise FileNotFoundError(f"Debug APK not found: {apk}")

    tool_env = build_sdk_tool_env(env=env, is_windows=is_windows)
    exec_fn = _default_subprocess_runner if runner is None else runner

    with zipfile.ZipFile(apk, "r") as zf, tempfile.TemporaryDirectory() as tmp_dir:
        tmp_root = Path(tmp_dir)
        for abi in REQUIRED_JNI_ABIS:
            entry_name = f"lib/{abi}/{JNI_LIBRARY_NAME}"
            try:
                so_bytes = zf.read(entry_name)
            except KeyError as exc:
                raise RuntimeError(
                    f"Missing native library {entry_name} in {apk}"
                ) from exc

            so_path = tmp_root / f"product-{abi}.so"
            so_path.write_bytes(so_bytes)

            rc_syms, symbols_out, symbols_err = exec_fn(
                [str(readelf), "--dyn-syms", "--wide", str(so_path)],
                repo_root,
                tool_env,
            )
            if rc_syms != 0:
                detail = symbols_err.strip() or symbols_out.strip() or f"exit_code={rc_syms}"
                raise RuntimeError(f"llvm-readelf --dyn-syms failed for {abi} ({rc_syms}): {detail}")

            rc_dyn, dynamic_out, dynamic_err = exec_fn(
                [str(readelf), "--dynamic", "--wide", str(so_path)],
                repo_root,
                tool_env,
            )
            if rc_dyn != 0:
                detail = dynamic_err.strip() or dynamic_out.strip() or f"exit_code={rc_dyn}"
                raise RuntimeError(f"llvm-readelf --dynamic failed for {abi} ({rc_dyn}): {detail}")

            if _DT_NEEDED_LIBOMP_RE.search(dynamic_out):
                raise RuntimeError(
                    f"libomp.so is a DT_NEEDED of the camera app library ({abi}); "
                    "it must be statically linked"
                )
            if REQUIRED_PRODUCT_JNI_SYMBOL not in symbols_out:
                raise RuntimeError(
                    f"Expected product JNI symbol missing from the camera app library ({abi})"
                )
            if FORBIDDEN_DIAGNOSTIC_JNI_PREFIX in symbols_out:
                raise RuntimeError(f"Diagnostic JNI leaked into the camera app ({abi})")

    print(f"PRODUCT_JNI_ISOLATION PASS: verified {', '.join(REQUIRED_JNI_ABIS)}")


def parse_mesa_install_targets(manifest_path: Path) -> list[tuple[str, str, str]]:
    if not manifest_path.is_file():
        raise EnvironmentUnavailableError(f"Mesa manifest not found: {manifest_path}")
    expected_install_count: int | None = None
    targets: list[tuple[str, str, str]] = []
    for raw_line in manifest_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("install-count:"):
            raw_count = line.split(":", 1)[1].strip()
            expected_install_count = int(raw_count)
            continue
        fields = line.split(" | ")
        if len(fields) == 7:
            _, package, version, _, _, pkg_class, install = fields
            if install == "yes":
                targets.append((package, version, pkg_class))
    if not targets:
        raise EnvironmentUnavailableError(
            f"Mesa manifest has no install=yes targets: {manifest_path}"
        )
    if expected_install_count is not None and len(targets) != expected_install_count:
        raise EnvironmentUnavailableError(
            f"Mesa manifest install-count mismatch: expected {expected_install_count}, found {len(targets)}"
        )
    return targets


def _parse_dpkg_installed_versions(
    dpkg_query_stdout: str,
    native_arch: str,
) -> dict[str, str]:
    installed: dict[str, str] = {}
    ranks: dict[str, tuple[bool, bool, str]] = {}
    for line in dpkg_query_stdout.splitlines():
        parts = line.split("\t")
        if len(parts) != 4:
            continue
        package, arch, version, status = parts
        status_fields = status.split()
        if (
            len(status_fields) != 3
            or status_fields[0] not in ("install", "hold")
            or status_fields[1] != "ok"
            or status_fields[2] != "installed"
        ):
            continue
        if not package or not arch or not version:
            continue
        rank = (arch != native_arch, arch != "all", arch)
        if package not in installed or rank < ranks[package]:
            installed[package] = version
            ranks[package] = rank
    return installed


def check_mesa_runtime_environment(
    repo_root: Path,
    env: Mapping[str, str] | None = None,
    runner: SubprocessRunner | None = None,
    platform_name: str | None = None,
    which_fn: WhichFn | None = None,
) -> None:
    plat = sys.platform if platform_name is None else platform_name
    if not plat.startswith("linux"):
        raise EnvironmentUnavailableError(
            f"Mesa pinned runtime requires Linux (current platform: {plat})"
        )

    which = shutil.which if which_fn is None else which_fn
    missing_tools = [tool for tool in ("dpkg", "dpkg-query") if which(tool) is None]
    if missing_tools:
        raise EnvironmentUnavailableError(
            f"Mesa pinned runtime requires dpkg tooling (missing: {', '.join(missing_tools)})"
        )

    manifest_path = repo_root / MESA_MANIFEST_RELATIVE_PATH
    targets = parse_mesa_install_targets(manifest_path)

    exec_env = dict(os.environ if env is None else env)
    exec_fn = _default_subprocess_runner if runner is None else runner

    rc_arch, arch_out, arch_err = exec_fn(["dpkg", "--print-architecture"], repo_root, exec_env)
    native_arch = arch_out.strip()
    if rc_arch != 0 or not native_arch:
        detail = arch_err.strip() or f"exit_code={rc_arch}"
        raise EnvironmentUnavailableError(
            f"Failed to determine dpkg architecture for Mesa runtime check: {detail}"
        )

    rc_query, query_out, query_err = exec_fn(
        ["dpkg-query", "-W", "-f=${Package}\t${Architecture}\t${Version}\t${Status}\n"],
        repo_root,
        exec_env,
    )
    if rc_query != 0:
        detail = query_err.strip() or f"exit_code={rc_query}"
        raise EnvironmentUnavailableError(
            f"Failed to query installed dpkg packages for Mesa runtime check: {detail}"
        )

    installed = _parse_dpkg_installed_versions(query_out, native_arch)
    mismatches_priority: list[str] = []
    mismatches_other: list[str] = []
    priority_packages = set(MESA_KEY_SEED_PACKAGES)

    for package, expected_version, pkg_class in targets:
        actual_version = installed.get(package)
        problem: str | None = None
        if actual_version is None:
            problem = f"{package}=not-installed (expected {expected_version})"
        elif pkg_class == "A":
            if actual_version != expected_version:
                problem = f"{package}={actual_version} (expected exact {expected_version})"
        else:
            if actual_version != expected_version:
                rc_cmp, _, _ = exec_fn(
                    ["dpkg", "--compare-versions", actual_version, "ge", expected_version],
                    repo_root,
                    exec_env,
                )
                if rc_cmp != 0:
                    problem = f"{package}={actual_version} (expected >= {expected_version})"

        if problem is not None:
            if pkg_class == "A" or package in priority_packages:
                mismatches_priority.append(problem)
            else:
                mismatches_other.append(problem)

    all_mismatches = mismatches_priority + mismatches_other
    if all_mismatches:
        sample = "; ".join(all_mismatches[:5])
        suffix = f"; ... (+{len(all_mismatches) - 5} more)" if len(all_mismatches) > 5 else ""
        raise EnvironmentUnavailableError(
            f"Pinned Mesa runtime from {MESA_MANIFEST_RELATIVE_PATH.as_posix()} is not installed "
            f"({len(all_mismatches)}/{len(targets)} package(s) missing or mismatched: {sample}{suffix})"
        )

    record_path = repo_root / MESA_INSTALL_RECORD_RELATIVE_PATH
    if not record_path.is_file():
        raise EnvironmentUnavailableError(
            f"Mesa install record not found: {MESA_INSTALL_RECORD_RELATIVE_PATH.as_posix()} "
            "(required by MesaGoldenHarnessTest)"
        )

    expected_class_b = {pkg for pkg, _, pkg_class in targets if pkg_class == "B"}
    recorded_class_b: set[str] = set()
    for line_no, line in enumerate(record_path.read_text(encoding="utf-8").splitlines(), start=1):
        match = _MESA_INSTALL_RECORD_LINE_RE.match(line)
        if not match:
            raise EnvironmentUnavailableError(
                f"Invalid Mesa install record at {MESA_INSTALL_RECORD_RELATIVE_PATH.as_posix()}:{line_no}"
            )
        pkg_name, pkg_class, _, _ = match.groups()
        if pkg_class == "B":
            if pkg_name in recorded_class_b:
                raise EnvironmentUnavailableError(
                    f"Duplicate category B package {pkg_name} in {MESA_INSTALL_RECORD_RELATIVE_PATH.as_posix()}"
                )
            recorded_class_b.add(pkg_name)

    if recorded_class_b != expected_class_b:
        missing_b = sorted(expected_class_b - recorded_class_b)
        extra_b = sorted(recorded_class_b - expected_class_b)
        raise EnvironmentUnavailableError(
            f"Mesa install record category B mismatch in {MESA_INSTALL_RECORD_RELATIVE_PATH.as_posix()} "
            f"(missing={missing_b[:5]}, extra={extra_b[:5]})"
        )

    print(f"MESA_RUNTIME_ENV PASS: verified {len(targets)} pinned Mesa packages and install record")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="android.yml の必須ジョブ（product / product-jni-isolation / mesa）の検証ヘルパー",
    )
    parser.add_argument(
        "check",
        choices=(
            "lwjgl-isolation",
            "dng-test-runner",
            "apk-signature-and-hash",
            "product-apk-checksum",
            "product-jni-isolation",
            "mesa-runtime-check",
        ),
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
        elif args.check == "product-apk-checksum":
            check_product_apk_checksum(repo_root)
        elif args.check == "product-jni-isolation":
            check_product_jni_isolation(repo_root)
        elif args.check == "mesa-runtime-check":
            check_mesa_runtime_environment(repo_root)
    except EnvironmentUnavailableError as exc:
        print(f"{UNVERIFIED_REASON_PREFIX}{exc}", file=sys.stderr)
        return EXIT_CODE_UNVERIFIED
    except Exception as exc:  # noqa: BLE001 - CLI boundary reports check failures cleanly
        print(f"error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
