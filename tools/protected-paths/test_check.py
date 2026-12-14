"""保護パス検査の単体テスト（標準ライブラリの unittest のみ）。"""

from __future__ import annotations

import io
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check  # noqa: E402

DEFINITION = check.load_definition(check.DEFAULT_DEFINITION)
OWNER = "reitojike"
REPO = "reitojike/cinematic-camera"


def file_entry(filename, status="modified", patch="@@ -1,1 +1,1 @@\n-old\n+new", previous=None, sha="b" * 40):
    entry = {"filename": filename, "status": status, "sha": sha}
    if patch is not None:
        entry["patch"] = patch
    if previous is not None:
        entry["previous_filename"] = previous
    return entry


def pr_meta(files, head_repo=REPO, base_repo=REPO, head_sha="1" * 40):
    return {
        "changed_files": len(files),
        "head": {"sha": head_sha, "repo": {"full_name": head_repo}},
        "base": {"sha": "2" * 40, "repo": {"full_name": base_repo}},
    }


def comment(body, login=OWNER, user_type="User", url="https://example.invalid/c/1"):
    return {"body": body, "user": {"login": login, "type": user_type}, "html_url": url}


class DefinitionFileTest(unittest.TestCase):
    def test_repository_definition_parses_and_lists_issue_patterns(self):
        for pattern in (
            ".github/workflows/**",
            ".github/protected-paths.txt",
            "tools/protected-paths/**",
            "**/build.gradle.kts",
            "settings.gradle.kts",
            "gradle/libs.versions.toml",
            "gradle.properties",
            "gradle/wrapper/**",
            "gradlew",
            "gradlew.bat",
            "**/lint.xml",
            "**/lint-baseline.xml",
            "AGENTS.md",
            ".specify/memory/constitution.md",
            "tools/atd-ci/verify.py",
        ):
            self.assertIn(pattern, DEFINITION.protected)
        self.assertEqual(DEFINITION.test_paths, ("**/src/test/**", "**/src/androidTest/**"))
        self.assertTrue(DEFINITION.disable_markers)

    def test_unknown_section_is_rejected(self):
        with self.assertRaises(ValueError):
            check.parse_definition("[protected]\na\n[nope]\nb\n")

    def test_pattern_outside_section_is_rejected(self):
        with self.assertRaises(ValueError):
            check.parse_definition("a\n[protected]\nb\n")

    def test_empty_protected_is_rejected(self):
        with self.assertRaises(ValueError):
            check.parse_definition("[test-paths]\n**/src/test/**\n")

    def test_invalid_marker_regex_is_rejected(self):
        with self.assertRaises(ValueError):
            check.parse_definition("[protected]\na\n[disable-markers]\n(unclosed\n")


class GlobTest(unittest.TestCase):
    def test_glob_semantics(self):
        cases = [
            (".github/workflows/**", ".github/workflows/android.yml", True),
            (".github/workflows/**", ".github/workflows/sub/x.yml", True),
            (".github/workflows/**", ".github/workflows", False),
            ("**/build.gradle.kts", "build.gradle.kts", True),
            ("**/build.gradle.kts", "app/build.gradle.kts", True),
            ("**/build.gradle.kts", "app/build.gradle.kts.bak", False),
            ("AGENTS.md", "AGENTS.md", True),
            ("AGENTS.md", "docs/AGENTS.md", False),
            ("gradlew", "gradlew.bat", False),
            ("**/*.md", "README.md", True),
            ("**/*.md", "docs/a/b.md", True),
            ("**/res/values*/strings.xml", "app/src/main/res/values/strings.xml", True),
            ("**/res/values*/strings.xml", "app/src/main/res/values-ja/strings.xml", True),
            ("**/res/values*/strings.xml", "app/src/main/res/values/colors.xml", False),
            ("**/src/test/**", "app/src/test/java/A.kt", True),
            ("**/src/test/**", "app/src/testGpuMesa/java/A.kt", False),
            ("docs/**", "docs/x/y.md", True),
            ("docs/**", "notdocs/y.md", False),
            ("a?c", "abc", True),
            ("a?c", "a/c", False),
        ]
        for pattern, path, expected in cases:
            with self.subTest(pattern=pattern, path=path):
                self.assertEqual(check.path_matches(path, [pattern]) is not None, expected)


class ProtectedMatchTest(unittest.TestCase):
    def test_protected_paths_are_detected(self):
        for path in (
            ".github/workflows/android.yml",
            ".github/workflows/new-workflow.yml",
            ".github/protected-paths.txt",
            "tools/protected-paths/check.py",
            "tools/protected-paths/test_check.py",
            "build.gradle.kts",
            "app/build.gradle.kts",
            "settings.gradle.kts",
            "gradle.properties",
            "gradle/wrapper/gradle-wrapper.properties",
            "gradlew",
            "gradlew.bat",
            "AGENTS.md",
            ".specify/memory/constitution.md",
            "tools/atd-ci/verify.py",
            "tools/diagnostic-retirement/verify_retired.py",
        ):
            with self.subTest(path=path):
                self.assertTrue(check.find_protected([file_entry(path)], DEFINITION))

    def test_paths_absent_from_current_tree_are_still_protected(self):
        for path in ("gradle/libs.versions.toml", "app/lint.xml", "app/lint-baseline.xml", "lint.xml"):
            with self.subTest(path=path):
                self.assertTrue(check.find_protected([file_entry(path, status="added")], DEFINITION))

    def test_unlisted_paths_are_not_protected(self):
        for path in (
            "app/src/main/java/dev/cinematic/p0/Foo.kt",
            "docs/OPERATIONS.md",
            "docs/AGENTS.md",
            "tools/verify/verify.py",
            "tools/atd-ci/test_verify.py",
            "tools/release/release_precheck.py",
            ".github/other.txt",
        ):
            with self.subTest(path=path):
                self.assertFalse(check.find_protected([file_entry(path)], DEFINITION))

    def test_rename_away_from_protected_path_is_detected(self):
        moved = file_entry("old/android.yml", status="renamed", previous=".github/workflows/android.yml")
        findings = check.find_protected([moved], DEFINITION)
        self.assertEqual(len(findings), 1)
        self.assertEqual(findings[0].filename, ".github/workflows/android.yml")

    def test_deleting_protected_file_is_detected(self):
        self.assertTrue(check.find_protected([file_entry("gradlew.bat", status="removed")], DEFINITION))


class TestTamperingTest(unittest.TestCase):
    def test_test_file_deletion_is_detected(self):
        for path in ("app/src/test/java/dev/A.kt", "app/src/androidTest/java/dev/B.kt"):
            with self.subTest(path=path):
                findings = check.find_test_tampering(
                    [file_entry(path, status="removed", patch="@@ -1,2 +0,0 @@\n-a\n-b")], DEFINITION
                )
                self.assertEqual([f.reason for f in findings], ["テストファイルの削除"])

    def test_test_file_deletion_without_patch_is_detected(self):
        findings = check.find_test_tampering(
            [file_entry("app/src/test/resources/fixture.bin", status="removed", patch=None)], DEFINITION
        )
        self.assertEqual(len(findings), 1)

    def test_non_test_deletion_is_not_detected(self):
        findings = check.find_test_tampering([file_entry("app/src/main/java/A.kt", status="removed")], DEFINITION)
        self.assertEqual(findings, [])

    def test_moving_test_out_of_test_paths_is_detected(self):
        moved = file_entry("app/src/main/java/A.kt", status="renamed", previous="app/src/test/java/A.kt", patch=None)
        findings = check.find_test_tampering([moved], DEFINITION)
        self.assertTrue(any("移動" in f.reason for f in findings))

    def test_moving_within_test_paths_is_not_detected(self):
        moved = file_entry(
            "app/src/test/java/B.kt", status="renamed", previous="app/src/test/java/A.kt", patch="@@ -1 +1 @@\n-x\n+y"
        )
        self.assertEqual(check.find_test_tampering([moved], DEFINITION), [])

    def test_disable_markers_in_added_lines_are_detected(self):
        lines = [
            "    @Ignore",
            '    @Ignore("flaky")',
            "    @Disabled",
            '    @DisabledIfEnvironmentVariable(named = "CI", matches = "true")',
            "    @SdkSuppress(minSdkVersion = 40)",
            "        Assume.assumeTrue(false)",
            "        assumeTrue(isDevice)",
            "        Assumptions.assumeFalse(ci)",
            "    @unittest.skip('later')",
            "    @unittest.skipIf(True, 'x')",
            "        self.skipTest('x')",
            "        raise unittest.SkipTest('x')",
            "@pytest.mark.skip(reason='x')",
            "    pytest.skip('x')",
        ]
        for line in lines:
            with self.subTest(line=line):
                patch = "@@ -1,1 +1,2 @@\n context\n+" + line
                findings = check.find_test_tampering([file_entry("app/src/test/java/A.kt", patch=patch)], DEFINITION)
                self.assertEqual(len(findings), 1, findings)
                self.assertIn("無効化", findings[0].reason)

    def test_disable_marker_outside_test_paths_is_detected(self):
        patch = "@@ -1 +1,2 @@\n x\n+    @unittest.skip('x')"
        findings = check.find_test_tampering([file_entry("tools/release/test_notes.py", patch=patch)], DEFINITION)
        self.assertEqual(len(findings), 1)

    def test_disable_marker_in_removed_or_context_lines_is_ignored(self):
        patch = "@@ -1,3 +1,2 @@\n context @Ignore\n-    @Ignore\n+    @Test"
        self.assertEqual(check.find_test_tampering([file_entry("app/src/test/java/A.kt", patch=patch)], DEFINITION), [])

    def test_unrelated_annotations_are_not_detected(self):
        for line in ('@Suppress("UNUSED_PARAMETER")', "@Test", "val ignored = 1", "fun disabledState() = Unit"):
            with self.subTest(line=line):
                patch = "@@ -1 +1,2 @@\n x\n+" + line
                self.assertEqual(
                    check.find_test_tampering([file_entry("app/src/test/java/A.kt", patch=patch)], DEFINITION), []
                )

    def test_documents_are_not_scanned_for_markers(self):
        patch = "@@ -1 +1,2 @@\n x\n+テストは `@Ignore` で無効化しない"
        for path in ("docs/OPERATIONS.md", "README.md"):
            with self.subTest(path=path):
                self.assertEqual(check.find_test_tampering([file_entry(path, patch=patch)], DEFINITION), [])

    def test_test_file_without_patch_is_flagged(self):
        findings = check.find_test_tampering([file_entry("app/src/test/java/A.kt", patch=None)], DEFINITION)
        self.assertEqual(len(findings), 1)
        self.assertIn("確認できない", findings[0].reason)

    def test_adding_a_test_is_not_tampering(self):
        patch = "@@ -0,0 +1,2 @@\n+@Test\n+fun a() = Unit"
        self.assertEqual(
            check.find_test_tampering([file_entry("app/src/test/java/N.kt", status="added", patch=patch)], DEFINITION),
            [],
        )


class DiffHashTest(unittest.TestCase):
    def test_hash_ignores_hunk_line_numbers_order_and_blob_sha(self):
        a = [
            file_entry("b.kt", patch="@@ -10,2 +10,2 @@\n ctx\n-x\n+y", sha="1" * 40),
            file_entry("a.kt", patch="@@ -1 +1 @@\n-p\n+q", sha="2" * 40),
        ]
        b = [
            file_entry("a.kt", patch="@@ -5 +5 @@\n-p\n+q", sha="3" * 40),
            file_entry("b.kt", patch="@@ -40,2 +40,2 @@\n other ctx\n-x\n+y", sha="4" * 40),
        ]
        self.assertEqual(check.compute_diff_hash(a), check.compute_diff_hash(b))

    def test_hash_changes_when_content_changes(self):
        base = [file_entry("a.kt", patch="@@ -1 +1 @@\n-p\n+q")]
        changed = [file_entry("a.kt", patch="@@ -1 +1 @@\n-p\n+r")]
        extra = base + [file_entry("b.kt")]
        renamed = [file_entry("c.kt", status="renamed", previous="a.kt", patch="@@ -1 +1 @@\n-p\n+q")]
        h = check.compute_diff_hash(base)
        self.assertNotEqual(h, check.compute_diff_hash(changed))
        self.assertNotEqual(h, check.compute_diff_hash(extra))
        self.assertNotEqual(h, check.compute_diff_hash(renamed))

    def test_hash_uses_blob_sha_when_patch_is_missing(self):
        one = [file_entry("img.png", patch=None, sha="1" * 40)]
        two = [file_entry("img.png", patch=None, sha="2" * 40)]
        self.assertNotEqual(check.compute_diff_hash(one), check.compute_diff_hash(two))

    def test_hash_is_hex_sha256(self):
        self.assertRegex(check.compute_diff_hash([file_entry("a")]), r"^[0-9a-f]{64}$")


class ApprovalTest(unittest.TestCase):
    def setUp(self):
        self.files = [file_entry(".github/workflows/android.yml")]
        self.hash = check.compute_diff_hash(self.files)

    def run_eval(self, comments, **pr_kwargs):
        return check.evaluate(pr_meta(self.files, **pr_kwargs), self.files, comments, DEFINITION, OWNER)

    def test_protected_change_without_approval_fails(self):
        result = self.run_eval([])
        self.assertFalse(result.success)
        self.assertTrue(result.needs_approval)
        self.assertIn(f"protected-path-approval: {self.hash}", check.render_summary(result, OWNER))

    def test_owner_approval_for_current_diff_passes(self):
        result = self.run_eval([comment(f"確認しました。\nprotected-path-approval: {self.hash}\n")])
        self.assertTrue(result.success)
        self.assertTrue(result.approval.found)

    def test_approval_from_other_account_is_ignored(self):
        result = self.run_eval(
            [
                comment(f"protected-path-approval: {self.hash}", login="someone-else"),
                comment(f"protected-path-approval: {self.hash}", login=OWNER, user_type="Bot"),
            ]
        )
        self.assertFalse(result.success)
        self.assertEqual(result.approval.ignored_other_accounts, 2)

    def test_approval_for_old_diff_is_ignored(self):
        result = self.run_eval([comment("protected-path-approval: " + "0" * 64)])
        self.assertFalse(result.success)
        self.assertEqual(result.approval.stale_count, 1)

    def test_approval_must_be_its_own_line(self):
        result = self.run_eval([comment(f"例: protected-path-approval: {self.hash} を貼る")])
        self.assertFalse(result.success)

    def test_approval_survives_rebase_with_identical_diff(self):
        rebased = [file_entry(".github/workflows/android.yml", patch="@@ -90,1 +90,1 @@\n-old\n+new", sha="9" * 40)]
        pr = pr_meta(rebased, head_sha="f" * 40)
        result = check.evaluate(pr, rebased, [comment(f"protected-path-approval: {self.hash}")], DEFINITION, OWNER)
        self.assertTrue(result.success)

    def test_fork_pull_request_cannot_be_approved(self):
        result = self.run_eval([comment(f"protected-path-approval: {self.hash}")], head_repo="other/cinematic-camera")
        self.assertFalse(result.success)
        self.assertTrue(result.errors)

    def test_test_tampering_requires_approval(self):
        files = [file_entry("app/src/test/java/A.kt", status="removed", patch="@@ -1 +0,0 @@\n-a")]
        h = check.compute_diff_hash(files)
        failing = check.evaluate(pr_meta(files), files, [], DEFINITION, OWNER)
        self.assertFalse(failing.success)
        self.assertFalse(failing.protected)
        passing = check.evaluate(pr_meta(files), files, [comment(f"protected-path-approval: {h}")], DEFINITION, OWNER)
        self.assertTrue(passing.success)

    def test_unprotected_change_passes_without_approval(self):
        files = [file_entry("app/src/main/java/A.kt")]
        result = check.evaluate(pr_meta(files), files, [], DEFINITION, OWNER)
        self.assertTrue(result.success)
        self.assertIsNone(result.approval)

    def test_incomplete_file_list_fails(self):
        files = [file_entry("app/src/main/java/A.kt")]
        pr = pr_meta(files)
        pr["changed_files"] = 5
        result = check.evaluate(pr, files, [], DEFINITION, OWNER)
        self.assertFalse(result.success)
        self.assertTrue(result.errors)


class LowRiskTest(unittest.TestCase):
    def classify(self, files):
        protected = check.find_protected(files, DEFINITION)
        tampering = check.find_test_tampering(files, DEFINITION)
        return check.classify_low_risk(files, DEFINITION, protected, tampering)

    def test_docs_only_is_low_risk(self):
        result = self.classify([file_entry("docs/OPERATIONS.md"), file_entry("specs/README.md")])
        self.assertTrue(result.low_risk)
        self.assertEqual(result.categories, ("文書",))

    def test_strings_only_is_low_risk(self):
        result = self.classify(
            [file_entry("app/src/main/res/values/strings.xml"), file_entry("app/src/main/res/values-ja/strings.xml")]
        )
        self.assertTrue(result.low_risk)
        self.assertEqual(result.categories, ("文言リソース",))

    def test_test_addition_only_is_low_risk(self):
        result = self.classify(
            [file_entry("app/src/test/java/N.kt", status="added", patch="@@ -0,0 +1 @@\n+@Test fun a() = Unit")]
        )
        self.assertTrue(result.low_risk)
        self.assertEqual(result.categories, ("テストの追加",))

    def test_modified_test_is_not_low_risk(self):
        self.assertFalse(self.classify([file_entry("app/src/test/java/A.kt")]).low_risk)

    def test_protected_file_disables_low_risk(self):
        result = self.classify([file_entry("docs/OPERATIONS.md"), file_entry("AGENTS.md")])
        self.assertFalse(result.low_risk)
        self.assertIn("保護対象", result.note)

    def test_test_tampering_disables_low_risk(self):
        patch = "@@ -0,0 +1 @@\n+@Ignore @Test fun a() = Unit"
        result = self.classify([file_entry("app/src/test/java/N.kt", status="added", patch=patch)])
        self.assertFalse(result.low_risk)

    def test_product_code_manifest_and_gradle_are_not_low_risk(self):
        for path in (
            "app/src/main/java/dev/cinematic/p0/camera/Pipeline.kt",
            "app/src/main/AndroidManifest.xml",
            "app/src/main/res/values/colors.xml",
        ):
            with self.subTest(path=path):
                self.assertFalse(self.classify([file_entry(path)]).low_risk)

    def test_rename_from_non_doc_into_docs_is_not_low_risk(self):
        moved = file_entry("docs/notes.md", status="renamed", previous="app/src/main/java/A.kt")
        self.assertFalse(self.classify([moved]).low_risk)

    def test_low_risk_does_not_change_success(self):
        files = [file_entry("docs/OPERATIONS.md")]
        result = check.evaluate(pr_meta(files), files, [], DEFINITION, OWNER)
        self.assertTrue(result.success)
        self.assertTrue(result.low_risk.low_risk)
        self.assertIn("参考情報", check.render_summary(result, OWNER))


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
        return False


class FetchTest(unittest.TestCase):
    """GitHub API の取得経路（ネットワークは使わず偽の応答で確認する）。"""

    def make_client(self, routes, calls):
        def opener(request, timeout):
            calls.append(request.full_url)
            self.assertEqual(request.get_method(), "GET")
            self.assertTrue(request.full_url.startswith("https://api.github.com/"))
            path = request.full_url[len("https://api.github.com") :]
            key = path.split("?", 1)[0]
            query = path.split("?", 1)[1] if "?" in path else ""
            value = routes[key]
            if callable(value):
                value = value(query)
            return FakeResponse(json.dumps(value).encode("utf-8"))

        return check.GitHubClient("dummy-token", opener=opener)

    def test_fetch_paginates_files_and_comments(self):
        files = [file_entry(f"docs/f{i}.md") for i in range(150)] + [file_entry("gradlew")]
        h = check.compute_diff_hash(files)
        pr = pr_meta(files)

        def paged(items):
            def page(query):
                num = int(dict(p.split("=") for p in query.split("&"))["page"])
                return items[(num - 1) * 100 : num * 100]

            return page

        routes = {
            f"/repos/{REPO}/pulls/7": pr,
            f"/repos/{REPO}/pulls/7/files": paged(files),
            f"/repos/{REPO}/issues/7/comments": paged([comment(f"protected-path-approval: {h}")]),
        }
        calls: list[str] = []
        result = check.fetch_and_evaluate(self.make_client(routes, calls), REPO, 7, OWNER, DEFINITION)
        self.assertTrue(result.success, result.errors)
        self.assertEqual(sum("/files?" in c for c in calls), 2)

    def test_head_moving_during_fetch_fails(self):
        files = [file_entry("docs/a.md")]
        first = pr_meta(files, head_sha="1" * 40)
        second = pr_meta(files, head_sha="2" * 40)
        responses = [first, second]
        routes = {
            f"/repos/{REPO}/pulls/7": lambda q: responses.pop(0),
            f"/repos/{REPO}/pulls/7/files": lambda q: files,
            f"/repos/{REPO}/issues/7/comments": lambda q: [],
        }
        result = check.fetch_and_evaluate(self.make_client(routes, []), REPO, 7, OWNER, DEFINITION)
        self.assertFalse(result.success)


class WorkflowSafetyTest(unittest.TestCase):
    """検査ワークフローが base 側のコードだけを実行する形になっていることを確認する。"""

    WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "protected-paths.yml"

    def setUp(self):
        self.text = self.WORKFLOW.read_text(encoding="utf-8")

    def test_triggered_by_pull_request_target_only(self):
        self.assertRegex(self.text, r"(?m)^on:\n  pull_request_target:")
        self.assertNotRegex(self.text, r"(?m)^  (pull_request|push|issue_comment|workflow_run):")

    def test_head_code_is_never_checked_out(self):
        self.assertNotIn("github.event.pull_request.head", self.text)
        self.assertNotIn("github.head_ref", self.text)
        self.assertNotRegex(self.text, r"(?m)^\s*ref:")
        self.assertIn("persist-credentials: false", self.text)

    def test_permissions_are_read_only(self):
        self.assertRegex(self.text, r"(?m)^permissions: \{\}$")
        for line in self.text.splitlines():
            if line.strip().endswith(": write"):
                self.fail(f"書き込み権限がある: {line}")


if __name__ == "__main__":
    unittest.main()
