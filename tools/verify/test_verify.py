"""tools/verify/verify.py および product_checks.py の単体テスト（Gradle 実走なし）。"""

from __future__ import annotations

import sys

sys.dont_write_bytecode = True

from contextlib import redirect_stdout
from dataclasses import dataclass
from datetime import datetime
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import product_checks
import verify


@dataclass(frozen=True)
class WorkflowStep:
    name: str | None
    uses: str | None
    shell: str | None
    run: str | None
    if_expr: str | None = None
    env: tuple[tuple[str, str], ...] = ()


KNOWN_NON_VERIFICATION_ACTION_PREFIXES: tuple[str, ...] = (
    "actions/checkout@",
    "actions/setup-java@",
    "android-actions/setup-android@",
    "gradle/actions/setup-gradle@",
    "actions/upload-artifact@",
    "actions/download-artifact@",
)

ALLOWED_SETUP_RUN_STEPS_BY_JOB: dict[str, dict[str, tuple[str, ...]]] = {
    "product": {
        "Android SDK 37 and pinned native tools": ("sdkmanager ",),
    },
    "product-jni-isolation": {
        "Pinned APK and native inspection tools": ("sdkmanager ",),
    },
    "mesa": {
        "Android SDK 37 and pinned native tools": ("sdkmanager ",),
        "Download Mesa packages from the pinned storage release": ("gh release download",),
        "Verify Mesa packages against the manifest and SHA256SUMS": (
            "mesa-debs-manifest.txt",
            "sha256sum -c SHA256SUMS",
        ),
        "Install Mesa packages and record the result": (
            "dpkg --install",
            "mesa-install-record",
        ),
    },
}

MANUAL_DISPATCH_IF_EXPR = "github.event_name == 'workflow_dispatch' && inputs.mesa_golden"
ALLOWED_MANUAL_ONLY_STEPS_BY_JOB: dict[str, set[str]] = {
    "mesa": {
        "Mesa golden harness (manual dispatch only, not Android acceptance)",
        "Validate Mesa golden candidate",
    },
}


def _unquote_yaml_scalar(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        return value[1:-1]
    return value


def parse_workflow_job_needs(workflow_text: str, job_name: str) -> list[str]:
    """PyYAML を使わずに指定ジョブの needs リストを抽出する。"""
    lines = workflow_text.splitlines()
    in_jobs = False
    in_target_job = False
    target_indent: int | None = None
    idx = 0

    while idx < len(lines):
        line = lines[idx]
        stripped = line.strip()
        indent = len(line) - len(line.lstrip(" "))

        if not in_jobs:
            if indent == 0 and stripped == "jobs:":
                in_jobs = True
            idx += 1
            continue

        if not stripped or stripped.startswith("#"):
            idx += 1
            continue

        if indent == 0:
            break

        if not in_target_job:
            if stripped == f"{job_name}:":
                in_target_job = True
                target_indent = indent
            idx += 1
            continue

        assert target_indent is not None
        if indent <= target_indent:
            break

        if indent == target_indent + 2 and stripped.startswith("needs:"):
            rest = stripped[len("needs:"):].strip()
            if rest.startswith("[") and rest.endswith("]"):
                inner = rest[1:-1].strip()
                if not inner:
                    return []
                return [_unquote_yaml_scalar(part) for part in inner.split(",") if part.strip()]
            if rest:
                return [_unquote_yaml_scalar(rest)]
            needs_items: list[str] = []
            idx += 1
            while idx < len(lines):
                nline = lines[idx]
                nstripped = nline.strip()
                nindent = len(nline) - len(nline.lstrip(" "))
                if not nstripped or nstripped.startswith("#"):
                    idx += 1
                    continue
                if nindent <= indent:
                    break
                if nstripped.startswith("- "):
                    needs_items.append(_unquote_yaml_scalar(nstripped[2:]))
                idx += 1
            return needs_items

        idx += 1

    raise AssertionError(f"needs not found for job {job_name!r} in workflow")


def parse_workflow_job_steps(workflow_text: str, job_name: str) -> list[WorkflowStep]:
    """PyYAML を使わずに GitHub Actions ワークフローから指定ジョブの steps を抽出する。"""
    lines = workflow_text.splitlines()
    in_jobs = False
    in_target_job = False
    in_steps = False
    target_indent: int | None = None
    steps_indent: int | None = None
    step_item_indent: int | None = None

    raw_steps: list[dict[str, object]] = []
    current: dict[str, object] | None = None
    idx = 0

    while idx < len(lines):
        line = lines[idx]
        stripped = line.strip()
        indent = len(line) - len(line.lstrip(" "))

        if not in_jobs:
            if indent == 0 and stripped == "jobs:":
                in_jobs = True
            idx += 1
            continue

        if not stripped or stripped.startswith("#"):
            idx += 1
            continue

        if indent == 0:
            break

        if not in_target_job:
            if stripped == f"{job_name}:":
                in_target_job = True
                target_indent = indent
            idx += 1
            continue

        assert target_indent is not None
        if indent <= target_indent:
            break

        if not in_steps:
            if stripped == "steps:":
                in_steps = True
                steps_indent = indent
            idx += 1
            continue

        assert steps_indent is not None
        if indent <= steps_indent:
            break

        if stripped.startswith("- "):
            if step_item_indent is None:
                step_item_indent = indent
            if indent == step_item_indent:
                if current is not None:
                    raw_steps.append(current)
                current = {
                    "name": None,
                    "uses": None,
                    "shell": None,
                    "run": None,
                    "if": None,
                    "env": [],
                }
                rest = stripped[2:].strip()
                if rest:
                    key, sep, val = rest.partition(":")
                    if sep and key in ("name", "uses", "shell", "run", "if"):
                        current[key] = _unquote_yaml_scalar(val)
                idx += 1
                continue

        if current is not None and step_item_indent is not None and indent == step_item_indent + 2:
            key, sep, val = stripped.partition(":")
            if sep and key == "env" and not val.strip():
                env_pairs: list[tuple[str, str]] = []
                idx += 1
                while idx < len(lines):
                    eline = lines[idx]
                    estripped = eline.strip()
                    eindent = len(eline) - len(eline.lstrip(" "))
                    if not estripped or estripped.startswith("#"):
                        idx += 1
                        continue
                    if eindent <= indent:
                        break
                    ekey, esep, eval_raw = estripped.partition(":")
                    if esep:
                        env_pairs.append((ekey.strip(), _unquote_yaml_scalar(eval_raw)))
                    idx += 1
                current["env"] = env_pairs
                continue
            if sep and key in ("name", "uses", "shell", "run", "if"):
                val = val.strip()
                if key == "run" and val in ("|", "|-", ">", ">-"):
                    block_mode = val[0]
                    block_lines: list[str] = []
                    idx += 1
                    block_indent: int | None = None
                    while idx < len(lines):
                        bline = lines[idx]
                        bstripped = bline.strip()
                        bindent = len(bline) - len(bline.lstrip(" "))
                        if not bstripped:
                            block_lines.append("")
                            idx += 1
                            continue
                        if bindent <= indent:
                            break
                        if block_indent is None:
                            block_indent = bindent
                        block_lines.append(bline[block_indent:] if len(bline) >= block_indent else bstripped)
                        idx += 1
                    while block_lines and block_lines[-1] == "":
                        block_lines.pop()
                    if block_mode == ">":
                        current["run"] = " ".join(part.strip() for part in block_lines if part.strip())
                    else:
                        current["run"] = "\n".join(block_lines)
                    continue
                current[key] = _unquote_yaml_scalar(val)
        idx += 1

    if current is not None:
        raw_steps.append(current)

    return [
        WorkflowStep(
            name=item["name"],  # type: ignore[arg-type]
            uses=item["uses"],  # type: ignore[arg-type]
            shell=item["shell"],  # type: ignore[arg-type]
            run=item["run"],  # type: ignore[arg-type]
            if_expr=item["if"],  # type: ignore[arg-type]
            env=tuple(item["env"]),  # type: ignore[arg-type]
        )
        for item in raw_steps
    ]


def extract_job_verification_steps(workflow_text: str, job_name: str) -> list[WorkflowStep]:
    """指定ジョブから PR/push 必須の検証 run ステップを取り出し、未分類ステップがあれば例外にする。"""
    all_steps = parse_workflow_job_steps(workflow_text, job_name)
    if not all_steps:
        raise AssertionError(f"{job_name} job steps not found in workflow")
    allowed_setup = ALLOWED_SETUP_RUN_STEPS_BY_JOB.get(job_name, {})
    allowed_manual = ALLOWED_MANUAL_ONLY_STEPS_BY_JOB.get(job_name, set())
    verification_steps: list[WorkflowStep] = []
    for step in all_steps:
        if step.run is None:
            if not step.uses or not step.uses.startswith(KNOWN_NON_VERIFICATION_ACTION_PREFIXES):
                raise AssertionError(f"Unclassified non-run step in {job_name} job: {step}")
            continue
        if not step.name:
            raise AssertionError(f"Unnamed run step in {job_name} job: {step}")
        setup_markers = allowed_setup.get(step.name)
        if setup_markers is not None:
            for marker in setup_markers:
                if marker not in step.run:
                    raise AssertionError(
                        f"Setup step {step.name!r} in {job_name} no longer contains {marker!r}"
                    )
            continue
        if step.if_expr == MANUAL_DISPATCH_IF_EXPR:
            if step.name not in allowed_manual:
                raise AssertionError(
                    f"Unclassified manual-dispatch step {step.name!r} in {job_name} job"
                )
            continue
        verification_steps.append(step)
    return verification_steps


def ordered_unique_workflow_steps(
    steps: list[verify.StepSpec],
    job_name: str | None = None,
) -> list[str]:
    names: list[str] = []
    for step in steps:
        if step.workflow_step is None:
            continue
        if job_name is not None and step.workflow_job != job_name:
            continue
        if not names or names[-1] != step.workflow_step:
            names.append(step.workflow_step)
    return names


def ordered_unique_workflow_jobs(steps: list[verify.StepSpec]) -> list[str]:
    jobs: list[str] = []
    for step in steps:
        if step.workflow_job is None:
            continue
        if not jobs or jobs[-1] != step.workflow_job:
            jobs.append(step.workflow_job)
    return jobs


class FakeClock:
    def __init__(self, step: float = 0.25) -> None:
        self._now = 100.0
        self._step = step

    def __call__(self) -> float:
        current = self._now
        self._now += self._step
        return current


class VerifyBuildStepsTest(unittest.TestCase):
    def test_quick_mode_without_tests_direct_posix(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="quick",
            tests=(),
            runner="direct",
            repo_root=root,
            is_windows=False,
        )
        self.assertEqual(
            [s.name for s in steps],
            ["git-diff-check", "git-diff-check-cached", "git-diff-check-head", "gradle-quick"],
        )
        self.assertEqual(steps[0].command, ["git", "diff", "--check"])
        self.assertEqual(steps[1].command, ["git", "diff", "--cached", "--check"])
        self.assertEqual(steps[2].command, ["git", "diff", "HEAD", "--check"])
        self.assertEqual(
            steps[3].command,
            [
                "./gradlew",
                ":app:compileDebugKotlin",
                ":app:compileDebugAndroidTestKotlin",
                ":app:testDebugUnitTest",
                "--no-daemon",
            ],
        )
        self.assertFalse(steps[3].parse_vm_gradle_exit)

    def test_quick_mode_propagates_multiple_tests_patterns(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="quick",
            tests=["dev.cinematic.p0.AlphaTest", "dev.cinematic.p0.BetaTest*"],
            runner="direct",
            repo_root=root,
            is_windows=False,
        )
        self.assertEqual(
            steps[-1].command,
            [
                "./gradlew",
                ":app:compileDebugKotlin",
                ":app:compileDebugAndroidTestKotlin",
                ":app:testDebugUnitTest",
                "--tests",
                "dev.cinematic.p0.AlphaTest",
                "--tests",
                "dev.cinematic.p0.BetaTest*",
                "--no-daemon",
            ],
        )

    def test_quick_mode_rejects_empty_test_pattern(self) -> None:
        with self.assertRaises(ValueError):
            verify.build_gradle_args("quick", tests=["   "])

    def test_full_mode_steps_and_commands_direct_posix(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="full",
            tests=(),
            runner="direct",
            repo_root=root,
            is_windows=False,
            python_executable="python3",
            base_commit="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            base_tree="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        self.assertEqual(
            [s.name for s in steps],
            [
                "git-diff-check",
                "git-diff-check-cached",
                "git-diff-check-head",
                "ci-release-tests",
                "ci-gpu-golden-tests",
                "ci-gpu-instance-evidence-tests",
                "ci-preview-timing-tests",
                "ci-protected-paths-tests",
                "gradle-full",
                "ci-retired-diagnostic-tests",
                "ci-retired-diagnostic-verify",
                "ci-lwjgl-deps-debug-runtime",
                "ci-lwjgl-deps-debug-unit-test-runtime",
                "ci-lwjgl-isolation-verify",
                "ci-dng-test-runner-check",
                "ci-apk-signature-and-hash",
                "ci-product-apk-checksum",
                "ci-product-jni-isolation",
                "ci-mesa-gles-regression",
                "ci-mesa-report-contract-tests",
                "ci-mesa-required-cases",
                "ci-mesa-golden-report-check",
                "ci-mesa-golden-baseline-compare",
            ],
        )
        by_name = {s.name: s for s in steps}
        self.assertEqual(
            by_name["gradle-full"].command,
            [
                "./gradlew",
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
                "--tests",
                "dev.cinematic.p0.CaptureScreenMessagesTest",
                "--tests",
                "dev.cinematic.p0.CaptureFeedbackTest",
                "--tests",
                "dev.cinematic.p0.jpegrender.original.Original24GpuObservationGateTest",
                "--no-daemon",
            ],
        )
        self.assertEqual(
            by_name["ci-lwjgl-deps-debug-runtime"].command,
            [
                "./gradlew",
                ":app:dependencies",
                "--configuration",
                "debugRuntimeClasspath",
                "--console=plain",
                "--no-daemon",
            ],
        )
        self.assertEqual(
            by_name["ci-lwjgl-deps-debug-runtime"].stdout_log_path,
            "app/build/reports/gpuMesaIsolation/debugRuntimeClasspath.txt",
        )
        self.assertEqual(
            by_name["ci-lwjgl-deps-debug-unit-test-runtime"].command,
            [
                "./gradlew",
                ":app:dependencies",
                "--configuration",
                "debugUnitTestRuntimeClasspath",
                "--console=plain",
                "--no-daemon",
            ],
        )
        self.assertEqual(
            by_name["ci-lwjgl-deps-debug-unit-test-runtime"].stdout_log_path,
            "app/build/reports/gpuMesaIsolation/debugUnitTestRuntimeClasspath.txt",
        )
        self.assertEqual(
            by_name["ci-product-apk-checksum"].command,
            ["python3", "-B", "tools/verify/product_checks.py", "product-apk-checksum"],
        )
        self.assertEqual(
            by_name["ci-product-jni-isolation"].command,
            ["python3", "-B", "tools/verify/product_checks.py", "product-jni-isolation"],
        )
        self.assertTrue(by_name["ci-product-jni-isolation"].allow_unverified_exit)
        self.assertEqual(
            by_name["ci-mesa-gles-regression"].command,
            [
                "./gradlew",
                ":app:testDebugUnitTest",
                "-PcinematicGpuMesa=true",
                "-PcinematicGpuMesaGolden=true",
                "-PcinematicGpuMesaGoldenRunId=baseline-check",
                "-PcinematicGpuMesaGoldenBaseCommit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "-PcinematicGpuMesaGoldenBaseTree=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "--tests",
                "dev.cinematic.p0.gpu.mesa.*",
                "--no-daemon",
                "--max-workers=2",
            ],
        )
        self.assertEqual(by_name["ci-mesa-gles-regression"].env_overrides, verify.MESA_TEST_ENV)
        self.assertEqual(by_name["ci-mesa-gles-regression"].precondition, "mesa-runtime")
        self.assertEqual(
            by_name["ci-mesa-report-contract-tests"].command,
            ["python3", "-B", "-m", "unittest", "discover", "-s", "tools/gpu-diagnostic", "-v"],
        )
        self.assertIsNone(by_name["ci-mesa-report-contract-tests"].precondition)
        self.assertEqual(by_name["ci-mesa-report-contract-tests"].depends_on, ())
        self.assertEqual(
            by_name["ci-mesa-required-cases"].depends_on,
            ("ci-mesa-gles-regression",),
        )
        self.assertEqual(
            by_name["ci-mesa-golden-report-check"].depends_on,
            ("ci-mesa-gles-regression",),
        )
        self.assertEqual(
            by_name["ci-mesa-golden-baseline-compare"].depends_on,
            ("ci-mesa-gles-regression",),
        )

    def test_full_mode_covers_all_required_ci_jobs_and_steps_in_android_workflow(self) -> None:
        workflow = verify.default_repo_root() / ".github" / "workflows" / "android.yml"
        if not workflow.is_file():
            self.skipTest("android.yml is not present")
        workflow_text = workflow.read_text(encoding="utf-8")

        # 0. Verify every required job in the final 'android' gate is covered in exact order.
        required_jobs = parse_workflow_job_needs(workflow_text, "android")
        self.assertEqual(required_jobs, ["product", "product-jni-isolation", "mesa"])

        fake_commit = "1111111111111111111111111111111111111111"
        fake_tree = "2222222222222222222222222222222222222222"
        full_steps = verify.build_steps(
            mode="full",
            runner="direct",
            repo_root=verify.default_repo_root(),
            is_windows=False,
            python_executable="python3",
            base_commit=fake_commit,
            base_tree=fake_tree,
        )
        self.assertEqual(ordered_unique_workflow_jobs(full_steps), required_jobs)

        steps_by_job_and_ci_name: dict[tuple[str, str], list[verify.StepSpec]] = {}
        for step in full_steps:
            if step.workflow_job is not None and step.workflow_step is not None:
                steps_by_job_and_ci_name.setdefault(
                    (step.workflow_job, step.workflow_step), []
                ).append(step)

        # 1. Verify exact step coverage and order for EVERY required job.
        ci_steps_by_job: dict[str, list[WorkflowStep]] = {}
        for job_name in required_jobs:
            ci_steps = extract_job_verification_steps(workflow_text, job_name)
            ci_steps_by_job[job_name] = ci_steps
            expected_ci_names = [s.name for s in ci_steps]
            covered_ci_names = ordered_unique_workflow_steps(full_steps, job_name=job_name)
            self.assertEqual(
                covered_ci_names,
                expected_ci_names,
                f"Mismatch between android.yml job '{job_name}' and verify.py full steps",
            )

        self.assertGreaterEqual(len(ci_steps_by_job["product"]), 9)
        self.assertGreaterEqual(len(ci_steps_by_job["product-jni-isolation"]), 2)
        self.assertGreaterEqual(len(ci_steps_by_job["mesa"]), 4)

        # 2. Verify command/contract fidelity for EVERY step across all three jobs.
        for ci_step in ci_steps_by_job["product"]:
            assert ci_step.name is not None and ci_step.run is not None
            mapped = steps_by_job_and_ci_name[("product", ci_step.name)]
            if ci_step.name in (
                "Release notes and version history tests (no signing or publication)",
                "GPU golden tooling unit tests (no emulator)",
                "Preview timing summary unit tests",
                "Protected paths check unit tests",
            ):
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].command, ci_step.run.split())
            elif ci_step.name == "GPU instance evidence unit tests (no emulator)":
                self.assertEqual(ci_step.shell, "pwsh")
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].command[0], "pwsh")
                self.assertEqual(mapped[0].command[-1], ci_step.run.strip())
                self.assertEqual(mapped[0].precondition, "pwsh")
            elif ci_step.name == "lint・unit・debug build":
                tokens = ci_step.run.split()
                self.assertEqual(tokens[0], "./gradlew")
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].command, tokens)
                self.assertEqual(tuple(tokens[1:]), verify.FULL_GRADLE_ARGS)
            elif ci_step.name == "Retired diagnostic entry points stay absent":
                ci_lines = [line.strip() for line in ci_step.run.splitlines() if line.strip()]
                self.assertEqual(len(mapped), len(ci_lines))
                for step_spec, ci_line in zip(mapped, ci_lines):
                    self.assertEqual(step_spec.command, ci_line.split())
            elif ci_step.name == "Verify LWJGL is absent from normal APK and unit-test dependencies":
                match = re.search(r"for configuration in ([^;]+);", ci_step.run)
                self.assertIsNotNone(match, "Could not parse LWJGL configurations from android.yml")
                ci_configs = tuple(match.group(1).split())
                self.assertEqual(ci_configs, verify.LWJGL_DEPENDENCY_CONFIGURATIONS)
                self.assertEqual(ci_configs, product_checks.LWJGL_DEPENDENCY_CONFIGURATIONS)
                self.assertEqual(len(mapped), len(ci_configs) + 1)
                for cfg, dep_step in zip(ci_configs, mapped[:-1]):
                    self.assertIn(":app:dependencies", dep_step.command)
                    self.assertIn(cfg, dep_step.command)
                    self.assertEqual(
                        dep_step.stdout_log_path,
                        f"app/build/reports/gpuMesaIsolation/{cfg}.txt",
                    )
                self.assertEqual(
                    mapped[-1].command,
                    ["python3", "-B", "tools/verify/product_checks.py", "lwjgl-isolation"],
                )
                self.assertIn("org.lwjgl:", ci_step.run)
                self.assertIn("apkanalyzer", ci_step.run)
            elif ci_step.name == "DNG test runner登録を確認":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(
                    mapped[0].command,
                    ["python3", "-B", "tools/verify/product_checks.py", "dng-test-runner"],
                )
                self.assertIn(f"build-tools/{product_checks.BUILD_TOOLS_VERSION}/aapt", ci_step.run)
                self.assertIn(product_checks.ANDROID_TEST_APK_RELATIVE_PATH.as_posix(), ci_step.run)
                for runner_name in product_checks.REQUIRED_DNG_TEST_RUNNERS:
                    self.assertIn(f'"{runner_name}"', ci_step.run)
            elif ci_step.name == "APKの署名・識別子・ハッシュを記録":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(
                    mapped[0].command,
                    ["python3", "-B", "tools/verify/product_checks.py", "apk-signature-and-hash"],
                )
                self.assertIn(f"build-tools/{product_checks.BUILD_TOOLS_VERSION}/apksigner", ci_step.run)
                self.assertIn(f"build-tools/{product_checks.BUILD_TOOLS_VERSION}/aapt", ci_step.run)
                self.assertIn(product_checks.DEBUG_APK_RELATIVE_PATH.as_posix(), ci_step.run)
                self.assertIn(product_checks.DEBUG_APK_SHA256SUMS_RELATIVE_PATH.as_posix(), ci_step.run)
                self.assertIn("dev\\.cinematic\\.p0", ci_step.run)
            else:
                self.fail(f"Unhandled product verification step in android.yml: {ci_step.name}")

        for ci_step in ci_steps_by_job["product-jni-isolation"]:
            assert ci_step.name is not None and ci_step.run is not None
            mapped = steps_by_job_and_ci_name[("product-jni-isolation", ci_step.name)]
            if ci_step.name == "Verify downloaded product APK checksum":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(
                    mapped[0].command,
                    ["python3", "-B", "tools/verify/product_checks.py", "product-apk-checksum"],
                )
                self.assertIn("sha256sum -c", ci_step.run)
                self.assertIn(product_checks.DEBUG_APK_SHA256SUMS_RELATIVE_PATH.as_posix(), ci_step.run)
            elif ci_step.name == "Verify product APK JNI isolation and static OpenMP":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(
                    mapped[0].command,
                    ["python3", "-B", "tools/verify/product_checks.py", "product-jni-isolation"],
                )
                self.assertTrue(mapped[0].allow_unverified_exit)
                self.assertIn(
                    f"ndk/{product_checks.NDK_VERSION}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf",
                    ci_step.run,
                )
                abi_match = re.search(r"for abi in ([^;]+);", ci_step.run)
                self.assertIsNotNone(abi_match, "Could not parse JNI ABIs from android.yml")
                self.assertEqual(tuple(abi_match.group(1).split()), product_checks.REQUIRED_JNI_ABIS)
                self.assertIn(product_checks.JNI_LIBRARY_NAME, ci_step.run)
                self.assertIn("libomp\\.so", ci_step.run)
                self.assertIn(product_checks.REQUIRED_PRODUCT_JNI_SYMBOL, ci_step.run)
                self.assertIn(product_checks.FORBIDDEN_DIAGNOSTIC_JNI_PREFIX, ci_step.run)
            else:
                self.fail(
                    f"Unhandled product-jni-isolation verification step in android.yml: {ci_step.name}"
                )

        for ci_step in ci_steps_by_job["mesa"]:
            assert ci_step.name is not None and ci_step.run is not None
            mapped = steps_by_job_and_ci_name[("mesa", ci_step.name)]
            if ci_step.name == "Mesa GLES 3.2 shader / pixel regression (not Android acceptance)":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].env_overrides, ci_step.env)
                self.assertEqual(mapped[0].precondition, "mesa-runtime")
                # Normalize line continuations and GitHub Actions placeholders in android.yml run block.
                joined = re.sub(r"\\\n\s*", " ", ci_step.run)
                gradle_line_match = re.search(r"(\./gradlew\s+[^\n]+)", joined)
                self.assertIsNotNone(gradle_line_match, "Could not find ./gradlew command in mesa step")
                raw_cmd = (
                    gradle_line_match.group(1)
                    .replace("${{ github.sha }}", fake_commit)
                    .replace("$base_tree", fake_tree)
                )
                expected_tokens = [
                    tok.strip("'\"") for tok in raw_cmd.split()
                ]
                self.assertEqual(mapped[0].command, expected_tokens)
            elif ci_step.name == "Mesa report contract unit tests":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].command, ci_step.run.split())
                self.assertIsNone(mapped[0].precondition)
                self.assertEqual(mapped[0].depends_on, ())
            elif ci_step.name == "Mesa required cases (missing, zero, failure, or skip is a failure)":
                self.assertEqual(len(mapped), 1)
                self.assertEqual(mapped[0].command, ci_step.run.split())
                self.assertEqual(mapped[0].depends_on, ("ci-mesa-gles-regression",))
            elif ci_step.name == "Mesa golden baseline check (required gate)":
                python_lines = [
                    re.sub(r"\s*\|\|\s*status=1\s*$", "", line.strip())
                    for line in ci_step.run.splitlines()
                    if line.strip().startswith("python3 ")
                ]
                self.assertEqual(len(python_lines), 2)
                self.assertEqual(len(mapped), 2)
                for step_spec, ci_line in zip(mapped, python_lines):
                    self.assertEqual(step_spec.command, ci_line.split())
                    self.assertEqual(step_spec.depends_on, ("ci-mesa-gles-regression",))
            else:
                self.fail(f"Unhandled mesa verification step in android.yml: {ci_step.name}")

    def test_workflow_coverage_helper_detects_new_unmapped_steps_in_all_required_jobs(self) -> None:
        fake_workflow = (
            "jobs:\n"
            "  product:\n"
            "    runs-on: ubuntu-26.04\n"
            "    steps:\n"
            "      - uses: actions/checkout@v7\n"
            "      - name: Android SDK 37 and pinned native tools\n"
            "        run: sdkmanager \"platforms;android-37.0\"\n"
            "      - name: New mandatory product check\n"
            "        run: python3 -B -m unittest discover -s tools/new-check -v\n"
            "  product-jni-isolation:\n"
            "    runs-on: ubuntu-26.04\n"
            "    steps:\n"
            "      - name: Pinned APK and native inspection tools\n"
            "        run: sdkmanager \"build-tools;36.0.0\" \"ndk;29.0.14206865\"\n"
            "      - name: New mandatory JNI check\n"
            "        run: python3 -B tools/check_jni_extra.py\n"
            "  mesa:\n"
            "    runs-on: ubuntu-26.04\n"
            "    steps:\n"
            "      - name: Download Mesa packages from the pinned storage release\n"
            "        run: gh release download tag\n"
            "      - name: New mandatory Mesa check\n"
            "        run: python3 -B tools/check_mesa_extra.py\n"
            "  android:\n"
            "    needs: [product, product-jni-isolation, mesa, new-required-job]\n"
            "    runs-on: ubuntu-26.04\n"
            "    steps:\n"
            "      - name: Gate\n"
            "        run: echo ok\n"
        )
        full_steps = verify.build_steps(mode="full", runner="direct", is_windows=False)

        for job_name, expected_new_step in (
            ("product", "New mandatory product check"),
            ("product-jni-isolation", "New mandatory JNI check"),
            ("mesa", "New mandatory Mesa check"),
        ):
            extracted = extract_job_verification_steps(fake_workflow, job_name)
            self.assertEqual([s.name for s in extracted], [expected_new_step])
            self.assertNotEqual(
                ordered_unique_workflow_steps(full_steps, job_name=job_name),
                [s.name for s in extracted],
            )

        self.assertNotEqual(
            ordered_unique_workflow_jobs(full_steps),
            parse_workflow_job_needs(fake_workflow, "android"),
        )

    def test_full_mode_rejects_tests_filter(self) -> None:
        with self.assertRaises(ValueError):
            verify.build_gradle_args("full", tests=["dev.cinematic.p0.AnyTest"])

    def test_vm_runner_command_shape_for_quick_and_full(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "wt"
            root.mkdir()
            vm_script = Path(td) / "vm-gradle.sh"

            quick_steps = verify.build_steps(
                mode="quick",
                tests=["dev.cinematic.p0.FooTest"],
                runner="vm",
                repo_root=root,
                vm_gradle_path=vm_script,
            )
            gradle_step = quick_steps[-1]
            self.assertTrue(gradle_step.parse_vm_gradle_exit)
            self.assertEqual(gradle_step.vm_gradle_label, "verify-quick")
            self.assertEqual(
                gradle_step.command,
                [
                    "bash",
                    str(vm_script),
                    "verify-quick",
                    str(root.resolve()),
                    ":app:compileDebugKotlin",
                    ":app:compileDebugAndroidTestKotlin",
                    ":app:testDebugUnitTest",
                    "--tests",
                    "dev.cinematic.p0.FooTest",
                    "--no-daemon",
                ],
            )

            full_steps = verify.build_steps(
                mode="full",
                runner="vm",
                repo_root=root,
                vm_gradle_path=vm_script,
            )
            gradle_steps = [
                s for s in full_steps if s.name in (
                    "gradle-full",
                    "ci-lwjgl-deps-debug-runtime",
                    "ci-lwjgl-deps-debug-unit-test-runtime",
                    "ci-mesa-gles-regression",
                )
            ]
            self.assertEqual(len(gradle_steps), 4)
            for step in gradle_steps:
                self.assertTrue(step.parse_vm_gradle_exit)
                self.assertIsNotNone(step.vm_gradle_label)
                self.assertEqual(step.command[:2], ["bash", str(vm_script)])
                self.assertEqual(step.command[2], step.vm_gradle_label)
                self.assertEqual(step.command[3], str(root.resolve()))

    def test_direct_runner_uses_gradlew_bat_on_windows(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="full",
            runner="direct",
            repo_root=root,
            is_windows=True,
        )
        by_name = {s.name: s for s in steps}
        self.assertEqual(by_name["gradle-full"].command[0], str(root / "gradlew.bat"))
        self.assertEqual(by_name["gradle-full"].command[1:], list(verify.FULL_GRADLE_ARGS))
        self.assertEqual(by_name["ci-lwjgl-deps-debug-runtime"].command[0], str(root / "gradlew.bat"))
        self.assertEqual(
            by_name["ci-lwjgl-deps-debug-unit-test-runtime"].command[0],
            str(root / "gradlew.bat"),
        )
        self.assertEqual(by_name["ci-mesa-gles-regression"].command[0], str(root / "gradlew.bat"))


class VerifyRunnerResolutionTest(unittest.TestCase):
    def test_auto_selects_vm_when_script_is_executable(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            script = Path(td) / "vm-gradle.sh"
            script.write_text("#!/bin/bash\nexit 0\n", encoding="utf-8")
            script.chmod(script.stat().st_mode | stat.S_IXUSR)
            self.assertEqual(verify.resolve_runner("auto", vm_gradle_path=script), "vm")

    def test_auto_selects_direct_when_script_missing_or_not_executable(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            missing = Path(td) / "missing.sh"
            self.assertEqual(verify.resolve_runner("auto", vm_gradle_path=missing), "direct")

            non_exec = Path(td) / "vm-gradle.sh"
            non_exec.write_text("#!/bin/bash\nexit 0\n", encoding="utf-8")
            non_exec.chmod(0o644)
            self.assertEqual(verify.resolve_runner("auto", vm_gradle_path=non_exec), "direct")

    def test_explicit_runner_override(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            missing = Path(td) / "missing.sh"
            self.assertEqual(verify.resolve_runner("vm", vm_gradle_path=missing), "vm")
            self.assertEqual(verify.resolve_runner("direct", vm_gradle_path=missing), "direct")


class VerifyExecutionAndJsonTest(unittest.TestCase):
    def _fake_git_clean(self, cmd: list[str], cwd: Path) -> tuple[int, str, str]:
        if cmd == ["git", "rev-parse", "HEAD"]:
            return (0, "1111111111111111111111111111111111111111\n", "")
        if cmd == ["git", "rev-parse", "HEAD^{tree}"]:
            return (0, "2222222222222222222222222222222222222222\n", "")
        if cmd == ["git", "status", "--porcelain=v1", "--untracked-files=all", "-z"]:
            return (0, "", "")
        if cmd == ["git", "diff", "--binary", "--full-index", "--no-ext-diff", "HEAD"]:
            return (0, "", "")
        if cmd == ["git", "diff", "--cached", "--binary", "--full-index", "--no-ext-diff"]:
            return (0, "", "")
        return (1, "", f"unexpected git query: {cmd}")

    def test_pass_writes_report_json_with_required_keys(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                self.assertEqual(cwd, root)
                executed.append(step.name)
                return 0

            timestamps = iter(["2026-12-12T18:20:00+09:00", "2026-12-12T18:20:10+09:00"])
            payload = verify.run_verify(
                mode="quick",
                tests=["dev.cinematic.p0.SmokeTest"],
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.5),
                now_iso=lambda: next(timestamps),
            )

            self.assertEqual(
                executed,
                ["git-diff-check", "git-diff-check-cached", "git-diff-check-head", "gradle-quick"],
            )
            self.assertEqual(payload["mode"], "quick")
            self.assertEqual(payload["head"], "1111111111111111111111111111111111111111")
            self.assertEqual(payload["tree"], "2222222222222222222222222222222222222222")
            self.assertIs(payload["dirty"], False)
            self.assertIsInstance(payload["worktree_fingerprint"], str)
            self.assertRegex(str(payload["worktree_fingerprint"]), r"^sha256:[0-9a-f]{64}$")
            self.assertEqual(payload["started_at"], "2026-12-12T18:20:00+09:00")
            self.assertEqual(payload["finished_at"], "2026-12-12T18:20:10+09:00")
            datetime.fromisoformat(str(payload["started_at"]))
            datetime.fromisoformat(str(payload["finished_at"]))
            self.assertEqual(payload["result"], "pass")
            self.assertEqual(payload["unverified_steps"], [])
            self.assertNotIn("git_errors", payload)

            steps = payload["steps"]
            self.assertIsInstance(steps, list)
            self.assertEqual(len(steps), 4)
            for item in steps:
                self.assertEqual(
                    set(item.keys()),
                    {"name", "command", "exit_code", "duration_sec", "status"},
                )
                self.assertEqual(item["exit_code"], 0)
                self.assertEqual(item["duration_sec"], 0.5)
                self.assertEqual(item["status"], "pass")

            report_file = root / verify.REPORT_RELATIVE_PATH
            self.assertTrue(report_file.is_file())
            written = json.loads(report_file.read_text(encoding="utf-8"))
            self.assertEqual(written, payload)

    def test_diff_check_failure_stops_before_gradle_and_writes_json(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                executed.append(step.name)
                return 2 if step.name == "git-diff-check" else 0

            payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(executed, ["git-diff-check"])
            self.assertEqual(payload["result"], "fail")
            self.assertEqual(len(payload["steps"]), 1)
            self.assertEqual(payload["steps"][0]["exit_code"], 2)
            report_file = root / verify.REPORT_RELATIVE_PATH
            self.assertTrue(report_file.is_file())
            self.assertEqual(json.loads(report_file.read_text(encoding="utf-8"))["result"], "fail")

    def test_cached_diff_failure_stops_before_head_diff_and_gradle(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                executed.append(step.name)
                return 2 if step.name == "git-diff-check-cached" else 0

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(executed, ["git-diff-check", "git-diff-check-cached"])
            self.assertEqual(payload["result"], "fail")
            self.assertEqual(payload["steps"][-1]["name"], "git-diff-check-cached")
            self.assertEqual(payload["steps"][-1]["exit_code"], 2)

    def test_head_diff_failure_stops_before_gradle(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                executed.append(step.name)
                return 2 if step.name == "git-diff-check-head" else 0

            payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(
                executed,
                ["git-diff-check", "git-diff-check-cached", "git-diff-check-head"],
            )
            self.assertEqual(payload["result"], "fail")
            self.assertEqual(payload["steps"][-1]["name"], "git-diff-check-head")
            self.assertEqual(payload["steps"][-1]["exit_code"], 2)

    def test_full_mode_stops_on_intermediate_product_step_failure(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                executed.append(step.name)
                return 1 if step.name == "ci-retired-diagnostic-verify" else 0

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                precondition_checker=lambda step, cwd: None,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "fail")
            self.assertEqual(executed[-1], "ci-retired-diagnostic-verify")
            self.assertNotIn("ci-lwjgl-isolation-verify", executed)
            self.assertNotIn("ci-apk-signature-and-hash", executed)
            self.assertEqual(
                payload["job_results"],
                {"product": "fail", "product-jni-isolation": "not_run", "mesa": "not_run"},
            )

    def test_full_mode_all_jobs_pass_when_all_preconditions_met(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []
            seen_mesa_cmd: list[str] | None = None

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                nonlocal seen_mesa_cmd
                executed.append(step.name)
                if step.name == "ci-mesa-gles-regression":
                    seen_mesa_cmd = list(step.command)
                return 0

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                precondition_checker=lambda step, cwd: None,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "pass")
            self.assertEqual(payload["unverified_steps"], [])
            self.assertEqual(
                payload["job_results"],
                {"product": "pass", "product-jni-isolation": "pass", "mesa": "pass"},
            )
            self.assertIn("ci-product-apk-checksum", executed)
            self.assertIn("ci-product-jni-isolation", executed)
            self.assertIn("ci-mesa-gles-regression", executed)
            self.assertIn("ci-mesa-report-contract-tests", executed)
            self.assertIn("ci-mesa-required-cases", executed)
            self.assertIn("ci-mesa-golden-report-check", executed)
            self.assertIn("ci-mesa-golden-baseline-compare", executed)
            assert seen_mesa_cmd is not None
            self.assertIn(
                "-PcinematicGpuMesaGoldenBaseCommit=1111111111111111111111111111111111111111",
                seen_mesa_cmd,
            )
            self.assertIn(
                "-PcinematicGpuMesaGoldenBaseTree=2222222222222222222222222222222222222222",
                seen_mesa_cmd,
            )

    def test_full_mode_marks_mesa_unverified_when_runtime_missing_without_false_pass(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                executed.append(step.name)
                return 0

            def checker(step: verify.StepSpec, cwd: Path) -> str | None:
                if step.precondition == "mesa-runtime":
                    return "Pinned Mesa runtime not installed on host"
                return None

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                precondition_checker=checker,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "unverified")
            self.assertEqual(
                payload["job_results"],
                {"product": "pass", "product-jni-isolation": "pass", "mesa": "unverified"},
            )
            # Runnable steps including JNI isolation and Mesa report contract unit tests STILL ran.
            self.assertIn("ci-product-jni-isolation", executed)
            self.assertIn("ci-mesa-report-contract-tests", executed)
            # Mesa rendering & dependent baseline checks did NOT run.
            for skipped_name in (
                "ci-mesa-gles-regression",
                "ci-mesa-required-cases",
                "ci-mesa-golden-report-check",
                "ci-mesa-golden-baseline-compare",
            ):
                self.assertNotIn(skipped_name, executed)
            unverified_names = [item["name"] for item in payload["unverified_steps"]]
            self.assertEqual(
                unverified_names,
                [
                    "ci-mesa-gles-regression",
                    "ci-mesa-required-cases",
                    "ci-mesa-golden-report-check",
                    "ci-mesa-golden-baseline-compare",
                ],
            )
            steps_by_name = {item["name"]: item for item in payload["steps"]}
            self.assertEqual(steps_by_name["ci-mesa-gles-regression"]["status"], "unverified")
            self.assertIsNone(steps_by_name["ci-mesa-gles-regression"]["exit_code"])
            self.assertIn("Pinned Mesa runtime", steps_by_name["ci-mesa-gles-regression"]["unverified_reason"])
            self.assertEqual(steps_by_name["ci-mesa-report-contract-tests"]["status"], "pass")

    def test_full_mode_marks_jni_and_dependent_checksum_unverified_when_tools_missing(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            executed: list[str] = []

            def runner(step: verify.StepSpec, cwd: Path) -> int | verify.StepExecutionResult:
                executed.append(step.name)
                if step.name == "ci-apk-signature-and-hash":
                    return verify.StepExecutionResult(
                        exit_code=verify.EXIT_CODE_UNVERIFIED,
                        status="unverified",
                        unverified_reason="apksigner not found",
                    )
                if step.name == "ci-product-jni-isolation":
                    return verify.EXIT_CODE_UNVERIFIED
                return 0

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                precondition_checker=lambda step, cwd: None,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "unverified")
            self.assertEqual(
                payload["job_results"],
                {"product": "unverified", "product-jni-isolation": "unverified", "mesa": "pass"},
            )
            # Dependent checksum step was automatically marked unverified without running.
            self.assertNotIn("ci-product-apk-checksum", executed)
            unverified_names = [item["name"] for item in payload["unverified_steps"]]
            self.assertEqual(
                unverified_names,
                [
                    "ci-apk-signature-and-hash",
                    "ci-product-apk-checksum",
                    "ci-product-jni-isolation",
                ],
            )

    def test_full_mode_failure_overrides_earlier_unverified_step(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                return 1 if step.name == "ci-product-jni-isolation" else 0

            def checker(step: verify.StepSpec, cwd: Path) -> str | None:
                if step.precondition == "pwsh":
                    return "pwsh executable not found in PATH"
                return None

            payload = verify.run_verify(
                mode="full",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
                precondition_checker=checker,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "fail")
            self.assertEqual(
                payload["job_results"],
                {"product": "unverified", "product-jni-isolation": "fail", "mesa": "not_run"},
            )
            self.assertEqual(
                [item["name"] for item in payload["unverified_steps"]],
                ["ci-gpu-instance-evidence-tests"],
            )

    def test_main_rejects_tests_in_full_mode(self) -> None:
        with mock.patch("sys.stderr", new_callable=io.StringIO):
            with self.assertRaises(SystemExit) as ctx:
                verify.main(["full", "--tests", "dev.cinematic.p0.AnyTest"])
        self.assertEqual(ctx.exception.code, 2)

    def test_gradle_lock_timeout_exit_code_recorded(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                return 75 if step.name == "gradle-quick" else 0

            payload = verify.run_verify(
                mode="quick",
                requested_runner="vm",
                repo_root=root,
                vm_gradle_path=root / "vm-gradle.sh",
                command_runner=runner,
                git_query_runner=self._fake_git_clean,
                clock=FakeClock(0.1),
            )

            self.assertEqual(payload["result"], "fail")
            self.assertEqual(payload["steps"][-1]["name"], "gradle-quick")
            self.assertEqual(payload["steps"][-1]["exit_code"], 75)

    def test_git_metadata_failure_does_not_crash_and_records_errors(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)

            def failing_git(cmd: list[str], cwd: Path) -> tuple[int, str, str]:
                return (128, "", "fatal: not a git repository")

            payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=lambda step, cwd: 0,
                git_query_runner=failing_git,
                clock=FakeClock(0.1),
            )

            self.assertIsNone(payload["head"])
            self.assertIsNone(payload["tree"])
            self.assertIsNone(payload["dirty"])
            self.assertIsNone(payload["worktree_fingerprint"])
            self.assertIn("git_errors", payload)
            self.assertIn("head", payload["git_errors"])
            self.assertIn("tree", payload["git_errors"])
            self.assertIn("status", payload["git_errors"])
            self.assertEqual(payload["result"], "pass")

    def test_main_prints_final_verify_result_json_line_and_exit_codes(self) -> None:
        for expected_result, expected_rc in (
            ("pass", verify.EXIT_CODE_PASS),
            ("fail", verify.EXIT_CODE_FAIL),
            ("unverified", verify.EXIT_CODE_UNVERIFIED),
        ):
            fake_payload = {
                "mode": "quick",
                "head": "abc",
                "tree": "def",
                "dirty": False,
                "worktree_fingerprint": "sha256:" + ("0" * 64),
                "started_at": "2026-12-12T18:20:00+09:00",
                "finished_at": "2026-12-12T18:20:01+09:00",
                "steps": [],
                "unverified_steps": [],
                "result": expected_result,
            }
            buf = io.StringIO()
            with mock.patch.object(verify, "run_verify", return_value=fake_payload) as mocked:
                with redirect_stdout(buf):
                    rc = verify.main(["quick", "--tests", "FooTest", "--runner", "direct"])
            self.assertEqual(rc, expected_rc)
            mocked.assert_called_once_with(
                mode="quick",
                tests=["FooTest"],
                requested_runner="direct",
            )
            lines = buf.getvalue().splitlines()
            self.assertTrue(lines)
            self.assertTrue(lines[-1].startswith(verify.VERIFY_RESULT_PREFIX))
            parsed = json.loads(lines[-1][len(verify.VERIFY_RESULT_PREFIX):])
            self.assertEqual(parsed, fake_payload)

    def test_vm_gradle_exit_parsing_catches_nonzero_gradle_exit_when_wrapper_exits_zero(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            fake_vm = root / "fake-vm-gradle.sh"
            fake_vm.write_text(
                "#!/bin/bash\n"
                "echo 'START'\n"
                "echo 'GRADLE_EXIT=1'\n"
                "echo 'BUILD FAILED'\n"
                "exit 0\n",
                encoding="utf-8",
            )
            fake_vm.chmod(0o755)
            step = verify.StepSpec(
                name="gradle-quick",
                command=["bash", str(fake_vm)],
                parse_vm_gradle_exit=True,
                vm_gradle_label="verify-quick",
            )
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = verify._default_command_runner(step, root)
            self.assertEqual(rc, 1)
            self.assertIn("GRADLE_EXIT=1", buf.getvalue())

    def test_vm_gradle_exit_parsing_preserves_lock_timeout_75(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            fake_vm = root / "fake-vm-gradle.sh"
            fake_vm.write_text(
                "#!/bin/bash\n"
                "echo 'GRADLE_LOCK_TIMEOUT=1 label=verify-quick waited=2400s'\n"
                "echo 'GRADLE_EXIT=75'\n"
                "exit 75\n",
                encoding="utf-8",
            )
            fake_vm.chmod(0o755)
            step = verify.StepSpec(
                name="gradle-quick",
                command=["bash", str(fake_vm)],
                parse_vm_gradle_exit=True,
                vm_gradle_label="verify-quick",
            )
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = verify._default_command_runner(step, root)
            self.assertEqual(rc, 75)

    def test_command_runner_captures_stdout_log_in_direct_mode(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            step = verify.StepSpec(
                name="ci-lwjgl-deps-debug-runtime",
                command=[sys.executable, "-c", "print('debugRuntimeClasspath\\n--- ok')"],
                parse_vm_gradle_exit=False,
                stdout_log_path="app/build/reports/gpuMesaIsolation/debugRuntimeClasspath.txt",
            )
            rc = verify._default_command_runner(step, root)
            self.assertEqual(rc, 0)
            captured = (root / step.stdout_log_path).read_text(encoding="utf-8")
            self.assertIn("debugRuntimeClasspath", captured)
            self.assertIn("--- ok", captured)

    def test_command_runner_copies_vm_gradle_log_and_fails_when_missing(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "wt"
            root.mkdir()
            log_dir = Path(td) / "compile-trial"
            log_dir.mkdir()
            label = "verify-full-deps-debug-runtime"
            fake_vm = root / "fake-vm-gradle.sh"
            fake_vm.write_text(
                "#!/bin/bash\n"
                "echo 'GRADLE_EXIT=0'\n"
                "exit 0\n",
                encoding="utf-8",
            )
            fake_vm.chmod(0o755)
            step = verify.StepSpec(
                name="ci-lwjgl-deps-debug-runtime",
                command=["bash", str(fake_vm)],
                parse_vm_gradle_exit=True,
                stdout_log_path="app/build/reports/gpuMesaIsolation/debugRuntimeClasspath.txt",
                vm_gradle_label=label,
            )

            # Missing log file -> fail (never silently pass).
            with redirect_stdout(io.StringIO()), mock.patch("sys.stderr", new_callable=io.StringIO):
                rc_missing = verify._default_command_runner(step, root, vm_gradle_log_dir=log_dir)
            self.assertEqual(rc_missing, 1)

            # Present log file -> copied into repo report path.
            (log_dir / f"gradle-{label}.log").write_text(
                "debugRuntimeClasspath\n+--- androidx.core:core:1.0\n",
                encoding="utf-8",
            )
            with redirect_stdout(io.StringIO()):
                rc_ok = verify._default_command_runner(step, root, vm_gradle_log_dir=log_dir)
            self.assertEqual(rc_ok, 0)
            copied = (root / step.stdout_log_path).read_text(encoding="utf-8")
            self.assertIn("androidx.core:core:1.0", copied)

    def test_command_runner_parses_unverified_reason_on_exit_3(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            step = verify.StepSpec(
                name="ci-product-jni-isolation",
                command=[
                    sys.executable,
                    "-c",
                    "import sys; print('UNVERIFIED_REASON=NDK llvm-readelf missing', file=sys.stderr); sys.exit(3)",
                ],
                allow_unverified_exit=True,
            )
            with mock.patch("sys.stderr", new_callable=io.StringIO):
                result = verify._default_command_runner(step, root)
            self.assertIsInstance(result, verify.StepExecutionResult)
            assert isinstance(result, verify.StepExecutionResult)
            self.assertEqual(result.status, "unverified")
            self.assertEqual(result.exit_code, verify.EXIT_CODE_UNVERIFIED)
            self.assertEqual(result.unverified_reason, "NDK llvm-readelf missing")

    def test_command_runner_applies_env_overrides_and_cleans_paths(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            stale_dir = root / "app" / "build" / "gpuMesaGolden" / "baseline-check"
            stale_dir.mkdir(parents=True)
            (stale_dir / "old.txt").write_text("stale", encoding="utf-8")
            marker = root / "env-out.txt"
            step = verify.StepSpec(
                name="ci-mesa-gles-regression",
                command=[
                    sys.executable,
                    "-c",
                    (
                        "import os, pathlib; "
                        f"pathlib.Path({str(marker)!r}).write_text("
                        "os.environ['EGL_PLATFORM'] + '|' + os.environ['MESA_LOADER_DRIVER_OVERRIDE'], "
                        "encoding='utf-8')"
                    ),
                ],
                env_overrides=verify.MESA_TEST_ENV,
                clean_paths_before_run=("app/build/gpuMesaGolden/baseline-check",),
            )
            rc = verify._default_command_runner(step, root)
            self.assertEqual(rc, 0)
            self.assertFalse(stale_dir.exists())
            self.assertEqual(marker.read_text(encoding="utf-8"), "surfaceless|llvmpipe")


class VerifyProductChecksTest(unittest.TestCase):
    def _create_fake_sdk(self, base: Path, include_ndk: bool = True) -> Path:
        sdk = base / "sdk"
        rels = [
            Path("cmdline-tools/latest/bin/apkanalyzer"),
            Path("build-tools/36.0.0/aapt"),
            Path("build-tools/36.0.0/apksigner"),
        ]
        if include_ndk:
            rels.append(
                Path(
                    f"ndk/{product_checks.NDK_VERSION}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
                )
            )
        for rel in rels:
            target = sdk / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("#!/bin/sh\n", encoding="utf-8")
        return sdk

    def _write_apk_zip(self, path: Path, entries: dict[str, bytes]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path, "w") as zf:
            for name, data in entries.items():
                zf.writestr(name, data)

    def test_resolve_android_home_from_env_and_local_properties(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            root.mkdir()
            sdk_from_env = Path(td) / "env-sdk"
            sdk_from_env.mkdir()
            sdk_from_props = Path(td) / "props-sdk"
            sdk_from_props.mkdir()
            (root / "local.properties").write_text(
                f"sdk.dir={sdk_from_props}\n",
                encoding="utf-8",
            )

            self.assertEqual(
                product_checks.resolve_android_home(root, env={"ANDROID_HOME": str(sdk_from_env)}),
                sdk_from_env,
            )
            self.assertEqual(
                product_checks.resolve_android_home(root, env={}, home_dir=Path(td) / "no-home"),
                sdk_from_props,
            )

    def test_resolve_expected_version_code_from_env_and_gradle(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            gradle = root / "app" / "build.gradle.kts"
            gradle.parent.mkdir(parents=True, exist_ok=True)
            gradle.write_text(
                'versionCode = providers.environmentVariable("CINEMATIC_VERSION_CODE").orNull?.toInt() ?: 10\n',
                encoding="utf-8",
            )
            self.assertEqual(
                product_checks.resolve_expected_version_code(root, env={"CINEMATIC_VERSION_CODE": "42"}),
                "42",
            )
            self.assertEqual(
                product_checks.resolve_expected_version_code(root, env={}),
                "10",
            )

    def test_lwjgl_isolation_passes_and_rejects_dep_native_and_dex_leaks(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            sdk = self._create_fake_sdk(Path(td))
            report_dir = root / product_checks.GPU_MESA_ISOLATION_REPORT_DIR
            report_dir.mkdir(parents=True, exist_ok=True)
            (report_dir / "debugRuntimeClasspath.txt").write_text(
                "debugRuntimeClasspath\n+--- androidx.core:core:1.0\n",
                encoding="utf-8",
            )
            (report_dir / "debugUnitTestRuntimeClasspath.txt").write_text(
                "debugUnitTestRuntimeClasspath\n+--- junit:junit:4.13.2\n",
                encoding="utf-8",
            )
            apk = root / product_checks.DEBUG_APK_RELATIVE_PATH
            self._write_apk_zip(apk, {"classes.dex": b"dex", "lib/arm64-v8a/libcinematic_dng.so": b"so"})

            def clean_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                return (0, "P dev.cinematic.p0\n", "")

            with redirect_stdout(io.StringIO()):
                product_checks.check_lwjgl_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=clean_runner,
                    is_windows=False,
                )
            self.assertTrue((report_dir / "apk-files.txt").is_file())
            self.assertTrue((report_dir / "apk-dex-packages.txt").is_file())

            # 1. Dependency leak rejected.
            (report_dir / "debugUnitTestRuntimeClasspath.txt").write_text(
                "debugUnitTestRuntimeClasspath\n+--- org.lwjgl:lwjgl-opengles:3.3.6\n",
                encoding="utf-8",
            )
            with redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    product_checks.check_lwjgl_isolation(
                        root,
                        env={"ANDROID_HOME": str(sdk)},
                        runner=clean_runner,
                        is_windows=False,
                    )
            (report_dir / "debugUnitTestRuntimeClasspath.txt").write_text(
                "debugUnitTestRuntimeClasspath\n+--- junit:junit:4.13.2\n",
                encoding="utf-8",
            )

            # 2. Native APK file leak rejected.
            self._write_apk_zip(apk, {"lib/x86_64/liblwjgl_opengles.so": b"leak"})
            with redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    product_checks.check_lwjgl_isolation(
                        root,
                        env={"ANDROID_HOME": str(sdk)},
                        runner=clean_runner,
                        is_windows=False,
                    )
            self._write_apk_zip(apk, {"classes.dex": b"dex"})

            # 3. DEX package leak rejected.
            def leaking_dex_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                return (0, "P org.lwjgl.opengles\n", "")

            with redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    product_checks.check_lwjgl_isolation(
                        root,
                        env={"ANDROID_HOME": str(sdk)},
                        runner=leaking_dex_runner,
                        is_windows=False,
                    )

    def test_dng_test_runner_passes_and_rejects_missing_runner(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            sdk = self._create_fake_sdk(Path(td))
            apk = root / product_checks.ANDROID_TEST_APK_RELATIVE_PATH
            self._write_apk_zip(apk, {"AndroidManifest.xml": b"xml"})

            ok_xml = (
                'A: android:name="androidx.test.runner.AndroidJUnitRunner"\n'
                'A: android:name="dev.cinematic.p0.rawcapture.DngHandoffInstrumentation"\n'
            )
            with redirect_stdout(io.StringIO()):
                product_checks.check_dng_test_runner(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=lambda cmd, cwd, env: (0, ok_xml, ""),
                    is_windows=False,
                )

            missing_xml = 'A: android:name="androidx.test.runner.AndroidJUnitRunner"\n'
            with self.assertRaises(RuntimeError):
                product_checks.check_dng_test_runner(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=lambda cmd, cwd, env: (0, missing_xml, ""),
                    is_windows=False,
                )

    def test_apk_signature_and_hash_passes_writes_sha256_and_rejects_bad_version_code(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            sdk = self._create_fake_sdk(Path(td))
            apk = root / product_checks.DEBUG_APK_RELATIVE_PATH
            self._write_apk_zip(apk, {"classes.dex": b"apk-bytes"})
            expected_sha = hashlib.sha256(apk.read_bytes()).hexdigest()

            def ok_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if cmd[0].endswith("apksigner"):
                    return (0, "Verifies\n", "")
                if cmd[0].endswith("aapt"):
                    return (0, "package: name='dev.cinematic.p0' versionCode='77' versionName='0.1'\n", "")
                return (1, "", "unexpected tool")

            with redirect_stdout(io.StringIO()):
                digest = product_checks.check_apk_signature_and_hash(
                    root,
                    env={"ANDROID_HOME": str(sdk), "CINEMATIC_VERSION_CODE": "77"},
                    runner=ok_runner,
                    is_windows=False,
                )
            self.assertEqual(digest, expected_sha)
            sha_text = (root / product_checks.DEBUG_APK_SHA256SUMS_RELATIVE_PATH).read_text(encoding="utf-8")
            self.assertEqual(sha_text, f"{expected_sha}  app/build/outputs/apk/debug/app-debug.apk\n")

            with redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    product_checks.check_apk_signature_and_hash(
                        root,
                        env={"ANDROID_HOME": str(sdk), "CINEMATIC_VERSION_CODE": "99"},
                        runner=ok_runner,
                        is_windows=False,
                    )

    def test_product_apk_checksum_passes_and_rejects_mismatch_or_missing(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            apk = root / product_checks.DEBUG_APK_RELATIVE_PATH
            self._write_apk_zip(apk, {"classes.dex": b"apk-v1"})
            digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            sha_file = root / product_checks.DEBUG_APK_SHA256SUMS_RELATIVE_PATH
            sha_file.write_text(f"{digest}  app/build/outputs/apk/debug/app-debug.apk\n", encoding="utf-8")

            with redirect_stdout(io.StringIO()):
                product_checks.check_product_apk_checksum(root)

            # Tampered APK -> RuntimeError (fail).
            self._write_apk_zip(apk, {"classes.dex": b"apk-tampered"})
            with self.assertRaises(RuntimeError):
                product_checks.check_product_apk_checksum(root)

            # Missing SHA256SUMS.txt -> FileNotFoundError (fail).
            sha_file.unlink()
            with self.assertRaises(FileNotFoundError):
                product_checks.check_product_apk_checksum(root)

    def test_product_jni_isolation_passes_rejects_defects_and_marks_missing_ndk_unverified(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            sdk = self._create_fake_sdk(Path(td), include_ndk=True)
            apk = root / product_checks.DEBUG_APK_RELATIVE_PATH
            self._write_apk_zip(
                apk,
                {
                    "lib/arm64-v8a/libcinematic_dng.so": b"elf-arm64",
                    "lib/x86_64/libcinematic_dng.so": b"elf-x86_64",
                },
            )

            def ok_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if "--dyn-syms" in cmd:
                    return (0, "12: 00000000 FUNC GLOBAL DEFAULT 10 Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decode24\n", "")
                if "--dynamic" in cmd:
                    return (0, "0x00000001 (NEEDED) Shared library: [libc.so]\n", "")
                return (1, "", "unexpected args")

            with redirect_stdout(io.StringIO()):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=ok_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 1. Dynamic libomp.so dependency rejected as RuntimeError (fail).
            def libomp_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if "--dyn-syms" in cmd:
                    return (0, "Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decode24\n", "")
                return (0, "0x00000001 (NEEDED) Shared library: [libomp.so]\n", "")

            with self.assertRaises(RuntimeError):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=libomp_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 2. Missing product JNI symbol rejected as RuntimeError (fail).
            def missing_sym_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if "--dyn-syms" in cmd:
                    return (0, "some_other_symbol\n", "")
                return (0, "0x00000001 (NEEDED) Shared library: [libc.so]\n", "")

            with self.assertRaises(RuntimeError):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=missing_sym_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 3. Diagnostic JNI leak rejected as RuntimeError (fail).
            def leak_sym_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if "--dyn-syms" in cmd:
                    return (
                        0,
                        "Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decode24\n"
                        "Java_dev_cinematic_rawprobe_Probe_run\n",
                        "",
                    )
                return (0, "0x00000001 (NEEDED) Shared library: [libc.so]\n", "")

            with self.assertRaises(RuntimeError):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=leak_sym_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 4. Missing ABI .so in APK rejected as RuntimeError (fail).
            self._write_apk_zip(apk, {"lib/arm64-v8a/libcinematic_dng.so": b"elf-arm64"})
            with self.assertRaises(RuntimeError):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk)},
                    runner=ok_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 5. Missing NDK llvm-readelf raises EnvironmentUnavailableError (unverified).
            sdk_no_ndk = self._create_fake_sdk(Path(td) / "no-ndk", include_ndk=False)
            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_product_jni_isolation(
                    root,
                    env={"ANDROID_HOME": str(sdk_no_ndk)},
                    runner=ok_runner,
                    is_windows=False,
                    platform_name="linux",
                )

            # 6. Windows NDK llvm-readelf.exe path resolution.
            win_readelf = (
                sdk_no_ndk
                / "ndk"
                / product_checks.NDK_VERSION
                / "toolchains"
                / "llvm"
                / "prebuilt"
                / "windows-x86_64"
                / "bin"
                / "llvm-readelf.exe"
            )
            win_readelf.parent.mkdir(parents=True, exist_ok=True)
            win_readelf.write_text("exe", encoding="utf-8")
            self.assertEqual(
                product_checks.resolve_ndk_readelf(sdk_no_ndk, is_windows=True, platform_name="win32"),
                win_readelf,
            )

    def test_mesa_runtime_environment_check_accepts_pinned_and_rejects_unmet_conditions(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "repo"
            manifest = root / product_checks.MESA_MANIFEST_RELATIVE_PATH
            manifest.parent.mkdir(parents=True, exist_ok=True)
            manifest.write_text(
                "# test manifest\n"
                "install-count: 3\n"
                "libegl-mesa0.deb | libegl-mesa0 | 26.0.8-1ubuntu0.3 | amd64 | aaa | A | yes\n"
                "libegl1.deb | libegl1 | 1.7.0-3 | amd64 | bbb | B | yes\n"
                "libgles2.deb | libgles2 | 1.7.0-3 | amd64 | ccc | B | yes\n"
                "libegl-dev.deb | libegl-dev | 1.7.0-3 | amd64 | ddd | B | no\n",
                encoding="utf-8",
            )
            record = root / product_checks.MESA_INSTALL_RECORD_RELATIVE_PATH
            record.parent.mkdir(parents=True, exist_ok=True)
            record.write_text(
                "libegl-mesa0 class=A source=stored 26.0.8-1ubuntu0.3 install ok installed\n"
                "libegl1 class=B source=stored 1.7.0-3 install ok installed\n"
                "libgles2 class=B source=runner 1.7.0-4 install ok installed\n",
                encoding="utf-8",
            )

            def matching_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if cmd == ["dpkg", "--print-architecture"]:
                    return (0, "amd64\n", "")
                if cmd[0] == "dpkg-query":
                    return (
                        0,
                        "libegl-mesa0\tamd64\t26.0.8-1ubuntu0.3\tinstall ok installed\n"
                        "libegl1\tamd64\t1.7.0-3\tinstall ok installed\n"
                        "libgles2\tamd64\t1.7.0-4\tinstall ok installed\n",
                        "",
                    )
                if cmd[:2] == ["dpkg", "--compare-versions"]:
                    return (0 if cmd[2] >= cmd[4] else 1, "", "")
                return (1, "", "unexpected command")

            with redirect_stdout(io.StringIO()):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=matching_runner,
                    platform_name="linux",
                    which_fn=lambda tool: f"/usr/bin/{tool}",
                )

            # 1. Non-Linux host -> EnvironmentUnavailableError.
            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=matching_runner,
                    platform_name="win32",
                    which_fn=lambda tool: f"/usr/bin/{tool}",
                )

            # 2. Missing dpkg -> EnvironmentUnavailableError.
            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=matching_runner,
                    platform_name="linux",
                    which_fn=lambda tool: None,
                )

            # 3. Class A version mismatch (even if newer!) -> EnvironmentUnavailableError.
            def class_a_mismatch_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if cmd[0] == "dpkg-query":
                    return (
                        0,
                        "libegl-mesa0\tamd64\t26.0.9-1ubuntu0.1\tinstall ok installed\n"
                        "libegl1\tamd64\t1.7.0-3\tinstall ok installed\n"
                        "libgles2\tamd64\t1.7.0-4\tinstall ok installed\n",
                        "",
                    )
                return matching_runner(cmd, cwd, env)

            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=class_a_mismatch_runner,
                    platform_name="linux",
                    which_fn=lambda tool: f"/usr/bin/{tool}",
                )

            # 4. Class B older version -> EnvironmentUnavailableError.
            def class_b_older_runner(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[int, str, str]:
                if cmd[0] == "dpkg-query":
                    return (
                        0,
                        "libegl-mesa0\tamd64\t26.0.8-1ubuntu0.3\tinstall ok installed\n"
                        "libegl1\tamd64\t1.6.0-1\tinstall ok installed\n"
                        "libgles2\tamd64\t1.7.0-4\tinstall ok installed\n",
                        "",
                    )
                return matching_runner(cmd, cwd, env)

            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=class_b_older_runner,
                    platform_name="linux",
                    which_fn=lambda tool: f"/usr/bin/{tool}",
                )

            # 5. Missing mesa-install-record/dpkg-after.txt -> EnvironmentUnavailableError.
            record.unlink()
            with self.assertRaises(product_checks.EnvironmentUnavailableError):
                product_checks.check_mesa_runtime_environment(
                    root,
                    runner=matching_runner,
                    platform_name="linux",
                    which_fn=lambda tool: f"/usr/bin/{tool}",
                )

    def test_product_checks_main_maps_environment_unavailable_to_exit_3_and_failure_to_exit_1(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            err_buf = io.StringIO()
            with mock.patch("sys.stderr", err_buf):
                with mock.patch.object(
                    product_checks,
                    "check_product_jni_isolation",
                    side_effect=product_checks.EnvironmentUnavailableError("NDK missing"),
                ):
                    rc_unverified = product_checks.main(["product-jni-isolation", "--repo-root", str(root)])
            self.assertEqual(rc_unverified, product_checks.EXIT_CODE_UNVERIFIED)
            self.assertIn("UNVERIFIED_REASON=NDK missing", err_buf.getvalue())

            err_buf2 = io.StringIO()
            with mock.patch("sys.stderr", err_buf2):
                with mock.patch.object(
                    product_checks,
                    "check_product_jni_isolation",
                    side_effect=RuntimeError("libomp.so leaked"),
                ):
                    rc_fail = product_checks.main(["product-jni-isolation", "--repo-root", str(root)])
            self.assertEqual(rc_fail, 1)
            self.assertIn("error: libomp.so leaked", err_buf2.getvalue())


class VerifyRealGitIntegrationTest(unittest.TestCase):
    def _init_git_repo(self, root: Path) -> None:
        subprocess.run(["git", "init", "-q"], cwd=root, check=True)
        subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=root, check=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=root, check=True)
        (root / ".gitignore").write_text("**/build/\n", encoding="utf-8")
        (root / "sample.txt").write_text("clean line\n", encoding="utf-8")
        (root / "binary.bin").write_bytes(b"\x00\x01\x02\x03\xff")
        subprocess.run(["git", "add", ".gitignore", "sample.txt", "binary.bin"], cwd=root, check=True)
        subprocess.run(["git", "commit", "-q", "-m", "initial"], cwd=root, check=True)

    def test_real_git_diff_checks_pass_and_catch_unstaged_and_staged_whitespace(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._init_git_repo(root)

            gradle_calls = 0

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                nonlocal gradle_calls
                if step.name.startswith("gradle-"):
                    gradle_calls += 1
                    return 0
                return verify._default_command_runner(step, cwd)

            # 1. Clean repo -> passes and reaches Gradle mock.
            clean_payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
            )
            self.assertEqual(clean_payload["result"], "pass")
            self.assertEqual(gradle_calls, 1)
            self.assertIsNotNone(clean_payload["head"])
            self.assertIsNotNone(clean_payload["tree"])
            self.assertIs(clean_payload["dirty"], False)
            self.assertRegex(str(clean_payload["worktree_fingerprint"]), r"^sha256:[0-9a-f]{64}$")

            # 2. Unstaged trailing whitespace -> fails at git-diff-check, Gradle skipped.
            (root / "sample.txt").write_text("clean line\nbad trailing   \n", encoding="utf-8")
            unstaged_payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
            )
            self.assertEqual(unstaged_payload["result"], "fail")
            self.assertIs(unstaged_payload["dirty"], True)
            self.assertNotEqual(
                unstaged_payload["worktree_fingerprint"],
                clean_payload["worktree_fingerprint"],
            )
            self.assertEqual(unstaged_payload["steps"][-1]["name"], "git-diff-check")
            self.assertEqual(gradle_calls, 1)

            # 3. Staged trailing whitespace -> fails at git-diff-check-cached, Gradle skipped.
            subprocess.run(["git", "add", "sample.txt"], cwd=root, check=True)
            staged_payload = verify.run_verify(
                mode="quick",
                requested_runner="direct",
                repo_root=root,
                is_windows=False,
                command_runner=runner,
            )
            self.assertEqual(staged_payload["result"], "fail")
            self.assertIs(staged_payload["dirty"], True)
            self.assertNotEqual(
                staged_payload["worktree_fingerprint"],
                unstaged_payload["worktree_fingerprint"],
            )
            self.assertEqual(staged_payload["steps"][-1]["name"], "git-diff-check-cached")
            self.assertEqual(gradle_calls, 1)

    def test_worktree_fingerprint_distinguishes_uncommitted_states(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._init_git_repo(root)

            def runner(step: verify.StepSpec, cwd: Path) -> int:
                if step.name.startswith("gradle-"):
                    return 0
                return verify._default_command_runner(step, cwd)

            def run_quick() -> dict[str, object]:
                return verify.run_verify(
                    mode="quick",
                    requested_runner="direct",
                    repo_root=root,
                    is_windows=False,
                    command_runner=runner,
                )

            # 1. Clean baseline is deterministic.
            clean1 = run_quick()
            clean2 = run_quick()
            self.assertEqual(clean1["result"], "pass")
            self.assertIs(clean1["dirty"], False)
            self.assertEqual(clean1["worktree_fingerprint"], clean2["worktree_fingerprint"])

            # 2. Cleanly formatted unstaged edit still passes diff-check, but dirty=True and fingerprint changes.
            (root / "sample.txt").write_text("clean line\nedit one\n", encoding="utf-8")
            edit1 = run_quick()
            self.assertEqual(edit1["result"], "pass")
            self.assertEqual(edit1["head"], clean1["head"])
            self.assertEqual(edit1["tree"], clean1["tree"])
            self.assertIs(edit1["dirty"], True)
            self.assertNotEqual(edit1["worktree_fingerprint"], clean1["worktree_fingerprint"])

            # 3. Different unstaged edit -> different fingerprint even with same head/tree.
            (root / "sample.txt").write_text("clean line\nedit two\n", encoding="utf-8")
            edit2 = run_quick()
            self.assertEqual(edit2["result"], "pass")
            self.assertIs(edit2["dirty"], True)
            self.assertNotEqual(edit2["worktree_fingerprint"], edit1["worktree_fingerprint"])

            # 4. Staged edit -> distinct fingerprint from unstaged edit.
            subprocess.run(["git", "add", "sample.txt"], cwd=root, check=True)
            staged = run_quick()
            self.assertEqual(staged["result"], "pass")
            self.assertIs(staged["dirty"], True)
            self.assertNotEqual(staged["worktree_fingerprint"], edit2["worktree_fingerprint"])

            # 5. Untracked file addition & modification -> distinct fingerprints.
            untracked = root / "new_test.kt"
            untracked.write_text("class NewTest\n", encoding="utf-8")
            with_untracked1 = run_quick()
            self.assertIs(with_untracked1["dirty"], True)
            self.assertNotEqual(with_untracked1["worktree_fingerprint"], staged["worktree_fingerprint"])

            untracked.write_text("class NewTestUpdated\n", encoding="utf-8")
            with_untracked2 = run_quick()
            self.assertIs(with_untracked2["dirty"], True)
            self.assertNotEqual(
                with_untracked2["worktree_fingerprint"],
                with_untracked1["worktree_fingerprint"],
            )
            nested_untracked = root / "nested_dir" / "sub" / "NestedTest.kt"
            nested_untracked.parent.mkdir(parents=True, exist_ok=True)
            nested_untracked.write_text("class NestedTest\n", encoding="utf-8")
            with_nested1 = run_quick()
            nested_untracked.write_text("class NestedTestV2\n", encoding="utf-8")
            with_nested2 = run_quick()
            self.assertIs(with_nested1["dirty"], True)
            self.assertNotEqual(with_nested1["worktree_fingerprint"], with_untracked2["worktree_fingerprint"])
            self.assertNotEqual(with_nested2["worktree_fingerprint"], with_nested1["worktree_fingerprint"])
            nested_untracked.unlink()
            nested_untracked.parent.rmdir()
            nested_untracked.parent.parent.rmdir()
            untracked.unlink()

            # 6. Binary file modification -> distinct fingerprints.
            subprocess.run(["git", "reset", "-q", "--hard", "HEAD"], cwd=root, check=True)
            (root / "binary.bin").write_bytes(b"\x00\x01\x02\x03\xfe")
            bin1 = run_quick()
            (root / "binary.bin").write_bytes(b"\x00\x01\x02\x03\xfd")
            bin2 = run_quick()
            self.assertIs(bin1["dirty"], True)
            self.assertIs(bin2["dirty"], True)
            self.assertNotEqual(bin1["worktree_fingerprint"], clean1["worktree_fingerprint"])
            self.assertNotEqual(bin1["worktree_fingerprint"], bin2["worktree_fingerprint"])

            # 7. Tracked deletion & rename -> dirty=True and distinct from clean.
            subprocess.run(["git", "reset", "-q", "--hard", "HEAD"], cwd=root, check=True)
            (root / "sample.txt").unlink()
            deleted = run_quick()
            self.assertIs(deleted["dirty"], True)
            self.assertNotEqual(deleted["worktree_fingerprint"], clean1["worktree_fingerprint"])

            subprocess.run(["git", "reset", "-q", "--hard", "HEAD"], cwd=root, check=True)
            subprocess.run(["git", "mv", "sample.txt", "renamed.txt"], cwd=root, check=True)
            renamed = run_quick()
            self.assertIs(renamed["dirty"], True)
            self.assertNotEqual(renamed["worktree_fingerprint"], clean1["worktree_fingerprint"])

            # 8. Reverting to HEAD + ignored file under app/build/ restores clean fingerprint.
            subprocess.run(["git", "reset", "-q", "--hard", "HEAD"], cwd=root, check=True)
            ignored = root / "app" / "build" / "ignored.tmp"
            ignored.parent.mkdir(parents=True, exist_ok=True)
            ignored.write_text("ignored build output\n", encoding="utf-8")
            restored = run_quick()
            self.assertIs(restored["dirty"], False)
            self.assertEqual(restored["worktree_fingerprint"], clean1["worktree_fingerprint"])


if __name__ == "__main__":
    unittest.main()
