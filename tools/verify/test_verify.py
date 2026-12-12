"""tools/verify/verify.py の単体テスト（Gradle 実走なし）。"""

from __future__ import annotations

from contextlib import redirect_stdout
from datetime import datetime
import io
import json
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest import mock

import verify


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

    def test_full_mode_matches_ci_product_step(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="full",
            tests=(),
            runner="direct",
            repo_root=root,
            is_windows=False,
        )
        self.assertEqual(steps[-1].name, "gradle-full")
        self.assertEqual(
            steps[-1].command,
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
                "--no-daemon",
            ],
        )

    def test_full_mode_matches_android_workflow_file(self) -> None:
        workflow = verify.default_repo_root() / ".github" / "workflows" / "android.yml"
        if not workflow.is_file():
            self.skipTest("android.yml is not present")
        lines = workflow.read_text(encoding="utf-8").splitlines()
        block_lines: list[str] = []
        in_step = False
        run_indent: int | None = None
        for line in lines:
            if not in_step:
                if line.strip() == "- name: lint・unit・debug build":
                    in_step = True
                continue
            if run_indent is None:
                if line.strip().startswith("run:"):
                    run_indent = len(line) - len(line.lstrip(" "))
                continue
            if not line.strip():
                break
            indent = len(line) - len(line.lstrip(" "))
            if indent <= run_indent:
                break
            block_lines.append(line.strip())
        self.assertTrue(block_lines, "Could not locate 'lint・unit・debug build' run block in android.yml")
        tokens = " ".join(block_lines).split()
        self.assertEqual(tokens[0], "./gradlew")
        self.assertEqual(tuple(tokens[1:]), verify.FULL_GRADLE_ARGS)

    def test_full_mode_rejects_tests_filter(self) -> None:
        with self.assertRaises(ValueError):
            verify.build_gradle_args("full", tests=["dev.cinematic.p0.AnyTest"])

    def test_vm_runner_command_shape(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td) / "wt"
            root.mkdir()
            vm_script = Path(td) / "vm-gradle.sh"
            steps = verify.build_steps(
                mode="quick",
                tests=["dev.cinematic.p0.FooTest"],
                runner="vm",
                repo_root=root,
                vm_gradle_path=vm_script,
            )
            gradle_step = steps[-1]
            self.assertTrue(gradle_step.parse_vm_gradle_exit)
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

    def test_direct_runner_uses_gradlew_bat_on_windows(self) -> None:
        root = Path("/tmp/fake-wt")
        steps = verify.build_steps(
            mode="full",
            runner="direct",
            repo_root=root,
            is_windows=True,
        )
        self.assertEqual(steps[-1].command[0], str(root / "gradlew.bat"))
        self.assertEqual(steps[-1].command[1:], list(verify.FULL_GRADLE_ARGS))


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
    def _fake_git_ok(self, cmd: list[str], cwd: Path) -> tuple[int, str, str]:
        if cmd == ["git", "rev-parse", "HEAD"]:
            return (0, "1111111111111111111111111111111111111111\n", "")
        if cmd == ["git", "rev-parse", "HEAD^{tree}"]:
            return (0, "2222222222222222222222222222222222222222\n", "")
        return (1, "", "unexpected git query")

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
                git_query_runner=self._fake_git_ok,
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
            self.assertEqual(payload["started_at"], "2026-12-12T18:20:00+09:00")
            self.assertEqual(payload["finished_at"], "2026-12-12T18:20:10+09:00")
            datetime.fromisoformat(str(payload["started_at"]))
            datetime.fromisoformat(str(payload["finished_at"]))
            self.assertEqual(payload["result"], "pass")
            self.assertNotIn("git_errors", payload)

            steps = payload["steps"]
            self.assertIsInstance(steps, list)
            self.assertEqual(len(steps), 4)
            for item in steps:
                self.assertEqual(set(item.keys()), {"name", "command", "exit_code", "duration_sec"})
                self.assertEqual(item["exit_code"], 0)
                self.assertEqual(item["duration_sec"], 0.5)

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
                git_query_runner=self._fake_git_ok,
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
                git_query_runner=self._fake_git_ok,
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
                git_query_runner=self._fake_git_ok,
                clock=FakeClock(0.1),
            )

            self.assertEqual(
                executed,
                ["git-diff-check", "git-diff-check-cached", "git-diff-check-head"],
            )
            self.assertEqual(payload["result"], "fail")
            self.assertEqual(payload["steps"][-1]["name"], "git-diff-check-head")
            self.assertEqual(payload["steps"][-1]["exit_code"], 2)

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
                git_query_runner=self._fake_git_ok,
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
            self.assertIn("git_errors", payload)
            self.assertIn("head", payload["git_errors"])
            self.assertIn("tree", payload["git_errors"])
            self.assertEqual(payload["result"], "pass")

    def test_main_prints_final_verify_result_json_line_and_exit_codes(self) -> None:
        for expected_result, expected_rc in (("pass", 0), ("fail", 1)):
            fake_payload = {
                "mode": "quick",
                "head": "abc",
                "tree": "def",
                "started_at": "2026-12-12T18:20:00+09:00",
                "finished_at": "2026-12-12T18:20:01+09:00",
                "steps": [],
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
            )
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = verify._default_command_runner(step, root)
            self.assertEqual(rc, 75)


class VerifyRealGitDiffIntegrationTest(unittest.TestCase):
    def _init_git_repo(self, root: Path) -> None:
        subprocess.run(["git", "init", "-q"], cwd=root, check=True)
        subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=root, check=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=root, check=True)
        (root / "sample.txt").write_text("clean line\n", encoding="utf-8")
        subprocess.run(["git", "add", "sample.txt"], cwd=root, check=True)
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
            self.assertEqual(staged_payload["steps"][-1]["name"], "git-diff-check-cached")
            self.assertEqual(gradle_calls, 1)


if __name__ == "__main__":
    unittest.main()
