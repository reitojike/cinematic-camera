import copy
import io
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest.mock import patch

from check_internal_version_code import (
    ASSET as LEGACY_MD_ASSET,
    validate_history,
)
from cms_metadata import (
    APK_ASSET,
    APPLICATION_ID,
    CANDIDATE_ASSET,
    METADATA_ASSET,
    METADATA_SIG_ASSET,
    build_release_metadata,
    sha256_digest,
    sha256_hex,
    sign_cms_detached,
)
from release_precheck import (
    APPROVAL_PHRASE,
    DEFAULT_APPROVER_LOGIN,
    DEFAULT_APPROVER_USER_ID,
    PostPublishIncidentError,
    PrecheckError,
    UncertainResponseError,
    main,
    prepare_draft_release,
    publish_approved_candidate,
    recover_existing_draft,
    verify_apk_inspection,
    verify_post_publish,
    verify_required_ci,
)
from test_cms_metadata import _generate_disposable_cert

REPO = "reitojike/cinematic-camera"
TAG = "v0.1.2"
SOURCE_COMMIT = "1" * 40
WORKFLOW_COMMIT = "2" * 40
ISSUE_NUMBER = 476
APPROVER_ID = DEFAULT_APPROVER_USER_ID
APPROVER_LOGIN = DEFAULT_APPROVER_LOGIN
NOTES_PROSE = "# Cinematic Camera v0.1.2\n\n正式版の変更概要です。\n".encode("utf-8")
NOTES_RAW_BLOB = (
    f"<!-- cinematic-notes-source: {SOURCE_COMMIT} -->\n".encode("utf-8") + NOTES_PROSE
)


def _legacy_marker(code, pin):
    return f"<!-- cinematic-internal-release: versionCode={code} certSha256={pin} -->"


def _make_apksigner_out(pin, signers=1):
    return (
        "Verifies\n"
        f"Number of signers: {signers}\n"
        f"Signer #1 certificate SHA-256 digest: {pin.lower()}\n"
    )


def _make_aapt_out(
    *,
    pkg=APPLICATION_ID,
    version_code=42,
    version_name=TAG,
    target_sdk="37",
    debuggable=False,
):
    lines = [
        f"package: name='{pkg}' versionCode='{version_code}' versionName='{version_name}' platformBuildVersionName='16'",
        f"targetSdkVersion:'{target_sdk}'",
    ]
    if debuggable:
        lines.append("application-debuggable")
    return "\n".join(lines) + "\n"


def _make_check_runs(commit, *, name="lint・unit・build", status="completed",
                     conclusion="success", app_slug="github-actions", run_id=7001, suite_id=8001):
    return [{
        "total_count": 1,
        "check_runs": [{
            "id": run_id,
            "name": name,
            "head_sha": commit,
            "status": status,
            "conclusion": conclusion,
            "completed_at": "2026-12-02T06:00:00Z",
            "app": {"slug": app_slug},
            "check_suite": {"id": suite_id},
        }],
    }]


def _make_comment(
    comment_id,
    body,
    *,
    user_id=APPROVER_ID,
    login=APPROVER_LOGIN,
    user_type="User",
    association="OWNER",
    issue_number=ISSUE_NUMBER,
    repo=REPO,
    created_at="2026-12-02T06:30:00Z",
    updated_at=None,
):
    return {
        "id": comment_id,
        "issue_url": f"https://api.github.com/repos/{repo}/issues/{issue_number}",
        "user": {"id": user_id, "login": login, "type": user_type},
        "author_association": association,
        "created_at": created_at,
        "updated_at": created_at if updated_at is None else updated_at,
        "body": body,
    }


class RecordingFakeGitHubApi:
    """In-memory GitHub Release/Git/Issue/CheckRuns double that records all mutations."""

    def __init__(self, *, page_size=2):
        self.page_size = page_size
        self.next_release_id = 100
        self.next_asset_id = 500
        self.releases = {}  # id -> release dict
        self.asset_bytes = {}  # asset_id -> bytes
        self.tag_refs = {}  # tag -> {"object": {"type": "commit"|"tag", "sha": ...}}
        self.tag_objects = {}  # tag_obj_sha -> {"object": {"type": "commit", "sha": ...}}
        self.comments = {}  # comment_id -> comment dict
        self.issue_comments = {}  # issue_number -> [comment dict]
        self.check_runs = {}  # commit_sha -> paginated check_runs

        # Recorded mutations
        self.create_calls = []
        self.upload_calls = []
        self.publish_calls = []
        self.delete_calls = []
        self.overwrite_calls = []

        # Failure injection hooks
        self.fail_create_after_write = False
        self.fail_create_before_write = False
        self.fail_upload_after_write = set()  # asset names
        self.fail_upload_before_write = set()
        self.fail_publish_after_write = False
        self.fail_publish_before_write = False
        self.post_publish_tamper = None  # optional callable(api, release_id)

    def add_existing_release(self, release_dict, asset_payloads=None):
        rid = release_dict["id"]
        self.releases[rid] = copy.deepcopy(release_dict)
        if rid >= self.next_release_id:
            self.next_release_id = rid + 1
        if asset_payloads:
            for aid, payload in asset_payloads.items():
                self.asset_bytes[aid] = bytes(payload)
                if aid >= self.next_asset_id:
                    self.next_asset_id = aid + 1

    def add_comment(self, comment, issue_number=ISSUE_NUMBER):
        self.comments[comment["id"]] = copy.deepcopy(comment)
        self.issue_comments.setdefault(issue_number, []).append(copy.deepcopy(comment))

    def list_releases(self):
        ordered = [copy.deepcopy(self.releases[rid]) for rid in sorted(self.releases)]
        if not ordered:
            return [[]]
        return [
            ordered[i:i + self.page_size]
            for i in range(0, len(ordered), self.page_size)
        ]

    def get_release(self, release_id):
        if release_id not in self.releases:
            raise PrecheckError(f"release {release_id} not found")
        return copy.deepcopy(self.releases[release_id])

    def get_release_by_tag(self, tag):
        for rel in self.releases.values():
            if rel["tag_name"] == tag and not rel["draft"]:
                return copy.deepcopy(rel)
        raise PrecheckError(f"published release not found for tag {tag}")

    def get_tag_ref(self, tag):
        ref = self.tag_refs.get(tag)
        return copy.deepcopy(ref) if ref is not None else None

    def get_tag_object(self, sha):
        if sha not in self.tag_objects:
            raise PrecheckError(f"tag object {sha} not found")
        return copy.deepcopy(self.tag_objects[sha])

    def download_asset(self, asset_id):
        if asset_id not in self.asset_bytes:
            raise PrecheckError(f"asset {asset_id} not found")
        return self.asset_bytes[asset_id]

    def create_draft_release(self, *, tag, title, target_commitish, body_text, prerelease=False):
        self.create_calls.append({"tag": tag, "target_commitish": target_commitish})
        if self.fail_create_before_write:
            self.fail_create_before_write = False
            raise UncertainResponseError("simulated network timeout before draft creation")
        rid = self.next_release_id
        self.next_release_id += 1
        rel = {
            "id": rid,
            "tag_name": tag,
            "target_commitish": target_commitish,
            "name": title,
            "body": body_text,
            "draft": True,
            "prerelease": prerelease,
            "assets": [],
        }
        self.releases[rid] = rel
        if self.fail_create_after_write:
            self.fail_create_after_write = False
            raise UncertainResponseError("simulated lost response after draft creation")
        return copy.deepcopy(rel)

    def upload_release_asset(self, release_id, asset_name, data_bytes):
        self.upload_calls.append({"releaseId": release_id, "name": asset_name})
        if asset_name in self.fail_upload_before_write:
            self.fail_upload_before_write.remove(asset_name)
            raise UncertainResponseError(f"simulated failure before upload of {asset_name}")
        aid = self.next_asset_id
        self.next_asset_id += 1
        raw = bytes(data_bytes)
        self.asset_bytes[aid] = raw
        asset = {
            "id": aid,
            "name": asset_name,
            "state": "uploaded",
            "size": len(raw),
            "digest": sha256_digest(raw),
        }
        self.releases[release_id]["assets"].append(asset)
        if asset_name in self.fail_upload_after_write:
            self.fail_upload_after_write.remove(asset_name)
            raise UncertainResponseError(f"simulated lost response after upload of {asset_name}")
        return copy.deepcopy(asset)

    def publish_draft_release(self, release_id):
        self.publish_calls.append({"releaseId": release_id, "patch": {"draft": False}})
        if self.fail_publish_before_write:
            self.fail_publish_before_write = False
            raise UncertainResponseError("simulated timeout before publish")
        rel = self.releases[release_id]
        rel["draft"] = False
        # GitHub creates the git tag ref when a draft release is published.
        self.tag_refs[rel["tag_name"]] = {
            "ref": f"refs/tags/{rel['tag_name']}",
            "object": {"type": "commit", "sha": rel["target_commitish"]},
        }
        if self.post_publish_tamper is not None:
            self.post_publish_tamper(self, release_id)
        if self.fail_publish_after_write:
            self.fail_publish_after_write = False
            raise UncertainResponseError("simulated lost response after publish")
        return copy.deepcopy(rel)

    def get_issue_comment(self, comment_id):
        if comment_id not in self.comments:
            raise PrecheckError(f"comment {comment_id} not found (404)")
        return copy.deepcopy(self.comments[comment_id])

    def list_issue_comments(self, issue_number):
        return [copy.deepcopy(self.issue_comments.get(issue_number, []))]

    def list_check_runs(self, commit_sha):
        return copy.deepcopy(self.check_runs.get(commit_sha.lower(), [{"total_count": 0, "check_runs": []}]))


class ReleasePrecheckEightCasesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmpdir = tempfile.TemporaryDirectory()
        cls.cert, cls.key, cls.pin = _generate_disposable_cert(
            cls._tmpdir.name, "Cinematic Synthetic Fixed Key", bits=3072
        )
        cls.alt_cert, cls.alt_key, cls.alt_pin = _generate_disposable_cert(
            cls._tmpdir.name, "Other Unpinned Key", bits=2048
        )

    @classmethod
    def tearDownClass(cls):
        cls._tmpdir.cleanup()

    def _build_local_assets(
        self,
        *,
        tag=TAG,
        source_commit=SOURCE_COMMIT,
        workflow_commit=WORKFLOW_COMMIT,
        version_code=42,
        apk_bytes=b"SYNTHETIC-APK-BYTES-V012",
        notes_bytes=NOTES_PROSE,
        cert=None,
        key=None,
        pin=None,
    ):
        cert = cert or self.cert
        key = key or self.key
        pin = pin or self.pin
        meta_bytes = build_release_metadata(
            repository=REPO,
            tag=tag,
            source_commit=source_commit,
            workflow_commit=workflow_commit,
            signing_run_id=9001,
            signing_run_attempt=1,
            version_code=version_code,
            cert_sha256=pin,
            apk_size=len(apk_bytes),
            apk_sha256=sha256_hex(apk_bytes),
            release_notes_sha256=sha256_hex(notes_bytes),
        )
        p7s_bytes = sign_cms_detached(meta_bytes, cert, key, expected_pin=pin)
        sha256sums = f"{sha256_hex(apk_bytes)}  {APK_ASSET}\n".encode("utf-8")
        signing_txt = _make_apksigner_out(pin).encode("utf-8")
        return {
            APK_ASSET: apk_bytes,
            METADATA_ASSET: meta_bytes,
            METADATA_SIG_ASSET: p7s_bytes,
            "SHA256SUMS.txt": sha256sums,
            "SIGNING.txt": signing_txt,
        }

    def _make_apk_inspector(self, *, valid_apk_bytes, version_code=42, tag=TAG,
                            override_apksigner=None, override_aapt=None):
        def _inspect(apk_bytes, *, expected_pin, expected_version_name, expected_version_code):
            sig_out = (
                override_apksigner
                if override_apksigner is not None
                else _make_apksigner_out(expected_pin)
            )
            aapt_out = (
                override_aapt
                if override_aapt is not None
                else _make_aapt_out(version_code=version_code, version_name=tag)
            )
            if apk_bytes != valid_apk_bytes and override_apksigner is None and override_aapt is None:
                # Even if an attacker swaps a different valid fixed-signed APK, outer SHA-256 fails first;
                # this inspector still validates apksigner + aapt faithfully.
                pass
            return verify_apk_inspection(
                sig_out,
                aapt_out,
                expected_pin=expected_pin,
                expected_version_name=expected_version_name,
                expected_version_code=expected_version_code,
            )

        return _inspect

    def _setup_prepared_fixture(self, *, version_code=42, add_history=True):
        api = RecordingFakeGitHubApi(page_size=2)
        api.check_runs[SOURCE_COMMIT] = _make_check_runs(SOURCE_COMMIT)

        if add_history:
            # 1) Legacy body-marker release (v0.1.0-dev.1, versionCode=15)
            api.add_existing_release({
                "id": 10,
                "tag_name": "v0.1.0-dev.1",
                "target_commitish": "3" * 40,
                "name": "v0.1.0-dev.1",
                "body": f"# Internal\n\n{_legacy_marker(15, self.pin)}\n",
                "draft": False,
                "prerelease": True,
                "assets": [{
                    "id": 501,
                    "name": APK_ASSET,
                    "state": "uploaded",
                    "size": 10,
                    "digest": "sha256:" + "d" * 64,
                }],
            }, {501: b"0123456789"})

            # 2) #479 legacy RELEASE_METADATA.md release (v0.1.0, versionCode=25)
            apk25_hash = "e" * 64
            md25 = (
                f"# Generated\n\n{_legacy_marker(25, self.pin)}\n"
                f"- versionName: `v0.1.0`; versionCode: `25`\n"
                f"{apk25_hash}  {APK_ASSET}\n"
            ).encode("utf-8")
            api.add_existing_release({
                "id": 20,
                "tag_name": "v0.1.0",
                "target_commitish": "4" * 40,
                "name": "v0.1.0",
                "body": "# Cinematic Camera v0.1.0\n\nApproved prose.\n",
                "draft": False,
                "prerelease": False,
                "assets": [
                    {"id": 502, "name": APK_ASSET, "state": "uploaded", "size": 12,
                     "digest": "sha256:" + apk25_hash},
                    {"id": 503, "name": LEGACY_MD_ASSET, "state": "uploaded", "size": len(md25),
                     "digest": sha256_digest(md25)},
                ],
            }, {502: b"0" * 12, 503: md25})

            # 3) New CMS-signed historical release (v0.1.1, versionCode=35)
            notes35 = b"# Cinematic Camera v0.1.1\n\nPrevious stable.\n"
            assets35 = self._build_local_assets(
                tag="v0.1.1", source_commit="5" * 40, version_code=35,
                apk_bytes=b"HISTORICAL-APK-35", notes_bytes=notes35,
            )
            api.add_existing_release({
                "id": 30,
                "tag_name": "v0.1.1",
                "target_commitish": "5" * 40,
                "name": "v0.1.1",
                "body": notes35.decode("utf-8"),
                "draft": False,
                "prerelease": False,
                "assets": [
                    {"id": 504, "name": APK_ASSET, "state": "uploaded",
                     "size": len(assets35[APK_ASSET]), "digest": sha256_digest(assets35[APK_ASSET])},
                    {"id": 505, "name": METADATA_ASSET, "state": "uploaded",
                     "size": len(assets35[METADATA_ASSET]), "digest": sha256_digest(assets35[METADATA_ASSET])},
                    {"id": 506, "name": METADATA_SIG_ASSET, "state": "uploaded",
                     "size": len(assets35[METADATA_SIG_ASSET]), "digest": sha256_digest(assets35[METADATA_SIG_ASSET])},
                ],
            }, {
                504: assets35[APK_ASSET],
                505: assets35[METADATA_ASSET],
                506: assets35[METADATA_SIG_ASSET],
            })

        local_assets = self._build_local_assets(version_code=version_code)
        ci_evidence = {
            "sourceCommit": SOURCE_COMMIT,
            "requiredChecks": [{
                "name": "lint・unit・build",
                "checkRunId": 7001,
                "checkSuiteId": 8001,
                "conclusion": "success",
                "completedAt": "2026-12-02T06:00:00Z",
            }],
        }
        prepared = prepare_draft_release(
            api,
            repository=REPO,
            tag=TAG,
            title=TAG,
            prerelease=False,
            source_commit=SOURCE_COMMIT,
            workflow_commit=WORKFLOW_COMMIT,
            ci_evidence=ci_evidence,
            signing_run_id=9001,
            signing_run_attempt=1,
            version_code=version_code,
            cert_sha256=self.pin,
            notes_bytes=NOTES_PROSE,
            local_assets=local_assets,
        )
        approval_body = (
            f"{APPROVAL_PHRASE}\n"
            f"tag: {TAG}\n"
            f"candidate_digest: {prepared['candidateDigest']}\n"
        )
        api.add_comment(_make_comment(99001, approval_body))
        return api, prepared, local_assets

    def _run_publish(self, api, prepared, local_assets, *, comment_id=99001,
                     is_main_ancestor=lambda _: True, inspect_apk=None,
                     legacy_release_ids=None, candidate_digest=None):
        inspector = inspect_apk or self._make_apk_inspector(
            valid_apk_bytes=local_assets[APK_ASSET],
            version_code=prepared["candidate"]["versionCode"],
        )
        return publish_approved_candidate(
            api,
            repository=REPO,
            tag=TAG,
            candidate_digest=candidate_digest or prepared["candidateDigest"],
            approval_comment_id=comment_id,
            approval_issue_number=ISSUE_NUMBER,
            approver_id=APPROVER_ID,
            approver_login=APPROVER_LOGIN,
            expected_pin=self.pin,
            is_main_ancestor=is_main_ancestor,
            inspect_apk=inspector,
            read_notes_blob=lambda wf, t: NOTES_RAW_BLOB,
            legacy_release_ids=legacy_release_ids,
        )

    def _assert_no_publish_mutation(self, api, release_id):
        self.assertEqual(api.publish_calls, [])
        self.assertEqual(api.delete_calls, [])
        self.assertEqual(api.overwrite_calls, [])
        self.assertTrue(api.releases[release_id]["draft"])
        self.assertIsNone(api.get_tag_ref(TAG))

    # Case 1: 正常・未承認
    def test_case1_happy_path_and_approval_rejections(self):
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        self.assertIsNone(api.get_tag_ref(TAG))
        self.assertTrue(api.releases[rid]["draft"])

        pub = self._run_publish(api, prepared, local_assets)
        self.assertEqual(api.publish_calls, [{"releaseId": rid, "patch": {"draft": False}}])
        self.assertFalse(api.releases[rid]["draft"])

        post = verify_post_publish(
            api,
            candidate=pub["candidate"],
            candidate_digest=prepared["candidateDigest"],
            expected_pin=self.pin,
            inspect_apk=self._make_apk_inspector(valid_apk_bytes=local_assets[APK_ASSET]),
            expected_notes_bytes=pub["expectedNotesBytes"],
        )
        self.assertEqual(post["status"], "VERIFIED")
        self.assertEqual(post["resolvedTagCommit"], SOURCE_COMMIT)

        # Rejection scenarios (missing comment, wrong author, wrong digest, edited, retracted, ambiguous, wrong issue)
        bad_cases = [
            ("missing_comment", lambda a, p: 99999),
            ("other_user", lambda a, p: (a.add_comment(_make_comment(
                99002, f"{APPROVAL_PHRASE}\n{p['candidateDigest']}",
                user_id=123456, login="otheruser", association="NONE"
            )), 99002)[1]),
            ("wrong_digest", lambda a, p: (a.add_comment(_make_comment(
                99003, f"{APPROVAL_PHRASE}\nsha256:{'f' * 64}"
            )), 99003)[1]),
            ("ambiguous_two_digests", lambda a, p: (a.add_comment(_make_comment(
                99004, f"{APPROVAL_PHRASE}\n{p['candidateDigest']}\nsha256:{'f' * 64}"
            )), 99004)[1]),
            ("missing_phrase", lambda a, p: (a.add_comment(_make_comment(
                99005, f"確認しました\n{p['candidateDigest']}"
            )), 99005)[1]),
            ("ambiguous_conditional", lambda a, p: (a.add_comment(_make_comment(
                99006, f"条件付きで{APPROVAL_PHRASE}\n{p['candidateDigest']}"
            )), 99006)[1]),
            ("edited_comment", lambda a, p: (a.add_comment(_make_comment(
                99007, f"{APPROVAL_PHRASE}\n{p['candidateDigest']}",
                created_at="2026-12-02T06:30:00Z", updated_at="2026-12-02T06:31:00Z"
            )), 99007)[1]),
            ("wrong_issue", lambda a, p: (a.add_comment(_make_comment(
                99008, f"{APPROVAL_PHRASE}\n{p['candidateDigest']}", issue_number=999
            ), issue_number=999), 99008)[1]),
            ("retracted_later", lambda a, p: (a.add_comment(_make_comment(
                99099, f"撤回します {p['candidateDigest']}"
            )), 99001)[1]),
        ]
        for name, setup_fn in bad_cases:
            with self.subTest(case=name):
                a2, p2, assets2 = self._setup_prepared_fixture()
                cid = setup_fn(a2, p2)
                with self.assertRaises(PrecheckError):
                    self._run_publish(a2, p2, assets2, comment_id=cid)
                self._assert_no_publish_mutation(a2, p2["releaseId"])

    def test_later_explicit_denial_blocks_publish_until_fresh_approval(self):
        api, prepared, local_assets = self._setup_prepared_fixture()
        digest = prepared["candidateDigest"]
        release_id = prepared["releaseId"]
        api.add_comment(_make_comment(99002, f"{digest}\n不承認です。公開しないでください。"))

        with self.assertRaisesRegex(PrecheckError, "retracted by later comment 99002"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, release_id)

        api.add_comment(_make_comment(99003, f"{APPROVAL_PHRASE}\n{digest}"))
        api.add_comment(_make_comment(99004, f"sha256:{'f' * 64}\n不承認です。"))
        self._run_publish(api, prepared, local_assets, comment_id=99003)
        self.assertEqual(api.publish_calls, [{"releaseId": release_id, "patch": {"draft": False}}])

    def test_later_explicit_denial_terms_individually_block_publish(self):
        for body in ("不承認です。", "公開しないでください。", "承認取り消し"):
            with self.subTest(body=body):
                api, prepared, local_assets = self._setup_prepared_fixture()
                if body != "承認取り消し":
                    body = f"{prepared['candidateDigest']}\n{body}"
                api.add_comment(_make_comment(99002, body))
                with self.assertRaisesRegex(PrecheckError, "retracted by later comment 99002"):
                    self._run_publish(api, prepared, local_assets)
                self._assert_no_publish_mutation(api, prepared["releaseId"])

    def test_approval_changes_during_apk_inspection_block_publish(self):
        cases = (
            ("denial", "retracted by later comment 99002"),
            ("edit", "approval comment was edited after creation"),
            ("delete", "comment 99001 not found"),
        )
        for change, error in cases:
            with self.subTest(change=change):
                api, prepared, local_assets = self._setup_prepared_fixture()
                inspector = self._make_apk_inspector(
                    valid_apk_bytes=local_assets[APK_ASSET],
                    version_code=prepared["candidate"]["versionCode"],
                )

                def inspect_with_approval_change(apk_bytes, **kwargs):
                    result = inspector(apk_bytes, **kwargs)
                    if change == "denial":
                        body = f"{prepared['candidateDigest']}\n不承認です。公開しないでください。"
                        api.add_comment(_make_comment(99002, body))
                    elif change == "edit":
                        updated_at = "2026-12-02T09:00:00Z"
                        api.comments[99001]["updated_at"] = updated_at
                        api.issue_comments[ISSUE_NUMBER][0]["updated_at"] = updated_at
                    else:
                        del api.comments[99001]
                        api.issue_comments[ISSUE_NUMBER].clear()
                    return result

                with self.assertRaisesRegex(PrecheckError, error):
                    self._run_publish(api, prepared, local_assets,
                                      inspect_apk=inspect_with_approval_change)
                self._assert_no_publish_mutation(api, prepared["releaseId"])

    # Case 2: ノート改変
    def test_case2_notes_tampering_rejected(self):
        mutations = [
            ("drop_trailing_lf", lambda body: body.rstrip("\n")),
            ("extra_trailing_lf", lambda body: body + "\n"),
            ("crlf_line_ending", lambda body: body.replace("\n", "\r\n")),
            ("single_char_edit", lambda body: body.replace("概要", "概略")),
            ("injected_hidden_marker", lambda body: body + f"{_legacy_marker(42, self.pin)}\n"),
        ]
        for name, mutate in mutations:
            with self.subTest(mutation=name):
                api, prepared, local_assets = self._setup_prepared_fixture()
                rid = prepared["releaseId"]
                api.releases[rid]["body"] = mutate(api.releases[rid]["body"])
                with self.assertRaises(PrecheckError):
                    self._run_publish(api, prepared, local_assets)
                self._assert_no_publish_mutation(api, rid)

    # Case 3: APK 差替え & 個別 APK / CMS 違反
    def test_case3_apk_swap_and_individual_violations_rejected(self):
        # 3a: Same asset name, different asset ID (re-uploaded APK)
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        for asset in api.releases[rid]["assets"]:
            if asset["name"] == APK_ASSET:
                old_id = asset["id"]
                asset["id"] = 9999
                api.asset_bytes[9999] = api.asset_bytes[old_id]
        with self.assertRaisesRegex(PrecheckError, "asset ID changed"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 3b: Same asset ID, different bytes (corrupted/swapped bytes)
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        apk_asset = next(a for a in api.releases[rid]["assets"] if a["name"] == APK_ASSET)
        api.asset_bytes[apk_asset["id"]] = b"X" * len(local_assets[APK_ASSET])
        with self.assertRaises(PrecheckError):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 3c: Different valid fixed-signed APK (different bytes & digest even if listing updated)
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        apk_asset = next(a for a in api.releases[rid]["assets"] if a["name"] == APK_ASSET)
        other_apk = b"ANOTHER-VALID-FIXED-SIGNED-APK"
        api.asset_bytes[apk_asset["id"]] = other_apk
        apk_asset["size"] = len(other_apk)
        apk_asset["digest"] = sha256_digest(other_apk)
        with self.assertRaises(PrecheckError):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 3d: Extra unexpected asset attached to Draft
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        api.upload_release_asset(rid, "EXTRA.txt", b"unexpected\n")
        with self.assertRaisesRegex(PrecheckError, "asset set mismatch"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 3e: Individual apksigner / aapt violations
        apk_violations = [
            ("two_signers", _make_apksigner_out(self.pin, signers=2), None),
            ("wrong_signer_pin", _make_apksigner_out(self.alt_pin), None),
            ("wrong_package", None, _make_aapt_out(pkg="dev.other.app")),
            ("debuggable", None, _make_aapt_out(debuggable=True)),
            ("wrong_target_sdk", None, _make_aapt_out(target_sdk="36")),
            ("wrong_version_name", None, _make_aapt_out(version_name="v0.1.3")),
            ("wrong_version_code", None, _make_aapt_out(version_code=41)),
        ]
        for name, sig_out, aapt_out in apk_violations:
            with self.subTest(apk_violation=name):
                api, prepared, local_assets = self._setup_prepared_fixture()
                rid = prepared["releaseId"]
                inspector = self._make_apk_inspector(
                    valid_apk_bytes=local_assets[APK_ASSET],
                    override_apksigner=sig_out,
                    override_aapt=aapt_out,
                )
                with self.assertRaises(PrecheckError):
                    self._run_publish(api, prepared, local_assets, inspect_apk=inspector)
                self._assert_no_publish_mutation(api, rid)

    # Case 4: 既存タグ・ソース違い
    def test_case4_existing_tag_source_and_ci_violations_rejected(self):
        # 4a: Tag already exists before prepare (even pointing to SAME commit)
        api = RecordingFakeGitHubApi()
        api.tag_refs[TAG] = {"object": {"type": "commit", "sha": SOURCE_COMMIT}}
        local_assets = self._build_local_assets()
        with self.assertRaisesRegex(PrecheckError, "tag ref already exists"):
            prepare_draft_release(
                api, repository=REPO, tag=TAG, title=TAG, prerelease=False,
                source_commit=SOURCE_COMMIT, workflow_commit=WORKFLOW_COMMIT,
                ci_evidence={"sourceCommit": SOURCE_COMMIT, "requiredChecks": [{
                    "name": "lint・unit・build", "checkRunId": 1, "checkSuiteId": 2,
                    "conclusion": "success", "completedAt": "2026-12-02T06:00:00Z",
                }]},
                signing_run_id=9001, signing_run_attempt=1, version_code=42,
                cert_sha256=self.pin, notes_bytes=NOTES_PROSE, local_assets=local_assets,
            )
        self.assertEqual(api.create_calls, [])

        # 4b: Tag created during approval wait (pointing to SAME commit -> still rejected!)
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        api.tag_refs[TAG] = {"object": {"type": "commit", "sha": SOURCE_COMMIT}}
        with self.assertRaisesRegex(PrecheckError, "tag already exists"):
            self._run_publish(api, prepared, local_assets)
        self.assertEqual(api.publish_calls, [])
        self.assertEqual(api.delete_calls, [])
        self.assertTrue(api.releases[rid]["draft"])
        self.assertEqual(api.get_tag_ref(TAG)["object"]["sha"], SOURCE_COMMIT)

        # 4c: Draft target_commitish altered
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        api.releases[rid]["target_commitish"] = "9" * 40
        with self.assertRaisesRegex(PrecheckError, "target_commitish"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 4d: sourceCommit is not an ancestor of current main
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        with self.assertRaisesRegex(PrecheckError, "ancestor"):
            self._run_publish(api, prepared, local_assets, is_main_ancestor=lambda sha: sha != SOURCE_COMMIT)
        self._assert_no_publish_mutation(api, rid)

        # 4e: Required Android CI missing / failed / pending / wrong app
        bad_ci_states = [
            ("missing", [{"total_count": 0, "check_runs": []}]),
            ("failed", _make_check_runs(SOURCE_COMMIT, conclusion="failure")),
            ("in_progress", _make_check_runs(SOURCE_COMMIT, status="in_progress", conclusion=None)),
            ("spoofed_app", _make_check_runs(SOURCE_COMMIT, app_slug="third-party-bot")),
            ("wrong_sha", _make_check_runs("9" * 40)),
        ]
        for name, runs in bad_ci_states:
            with self.subTest(ci=name):
                api, prepared, local_assets = self._setup_prepared_fixture()
                rid = prepared["releaseId"]
                api.check_runs[SOURCE_COMMIT] = runs
                with self.assertRaises(PrecheckError):
                    self._run_publish(api, prepared, local_assets)
                self._assert_no_publish_mutation(api, rid)

    # Case 5: versionCode 逆転・新旧混在・候補自身の除外
    def test_case5_version_code_history_mixed_formats_and_self_exclusion(self):
        # 5a: Mixed legacy body, #479 md, CMS-signed JSON+p7s, and candidate Draft across pages
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        # Disallowing legacy IDs that are not listed fails; allowing known legacy IDs (10, 20) passes.
        with self.assertRaises(ValueError):
            self._run_publish(api, prepared, local_assets, legacy_release_ids=[10])
        self._assert_no_publish_mutation(api, prepared["releaseId"])

        pub = self._run_publish(api, prepared, local_assets, legacy_release_ids=[10, 20])
        self.assertEqual(pub["releaseId"], prepared["releaseId"])
        self.assertEqual(len(api.publish_calls), 1)

        # 5b: Historical release has versionCode >= candidate (42)
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        api.add_existing_release({
            "id": 88,
            "tag_name": "v0.1.2-dev.1",
            "target_commitish": "6" * 40,
            "name": "v0.1.2-dev.1",
            "body": f"{_legacy_marker(42, self.pin)}\n",
            "draft": False,
            "prerelease": True,
            "assets": [{"id": 880, "name": APK_ASSET, "state": "uploaded", "size": 5,
                        "digest": sha256_digest(b"12345")}],
        }, {880: b"12345"})
        with self.assertRaisesRegex(ValueError, "exceed"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 5c: Half-pair signed metadata (missing .p7s) in history must halt
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        api.releases[30]["assets"] = [
            a for a in api.releases[30]["assets"] if a["name"] != METADATA_SIG_ASSET
        ]
        with self.assertRaisesRegex(ValueError, "incomplete signed metadata pair"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 5d: Tampered signed metadata in history must halt
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        tampered = api.asset_bytes[505].replace(b"35", b"34")
        api.asset_bytes[505] = tampered
        for asset in api.releases[30]["assets"]:
            if asset["id"] == 505:
                asset["size"] = len(tampered)
                asset["digest"] = sha256_digest(tampered)
        with self.assertRaises(ValueError):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 5e: validate_history refuses to exclude a non-matching release ID
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        with self.assertRaises(ValueError):
            validate_history(
                api.list_releases(), "42", self.pin, api.download_asset,
                repository=REPO,
                exclude_release={"releaseId": 30, "tag": "v0.1.1", "versionCode": 35,
                                 "releaseNotesSha256": "0" * 64, "apkSha256": "0" * 64},
            )

    # Case 6: 並行実行（同一タグ重複・先行公開での逆転・排他外更新検出）
    def test_case6_concurrency_conflicts_and_external_edit_rejected(self):
        # 6a: Duplicate Draft for the same tag rejects publish
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        api.add_existing_release({
            "id": 999,
            "tag_name": TAG,
            "target_commitish": SOURCE_COMMIT,
            "name": TAG,
            "body": NOTES_PROSE.decode("utf-8"),
            "draft": True,
            "prerelease": False,
            "assets": [],
        })
        with self.assertRaisesRegex(PrecheckError, "expected exactly 1 draft"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 6b: Another tag published during approval wait with higher versionCode -> rejected
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        notes43 = b"# Cinematic Camera v0.1.3\n\nRaced release.\n"
        assets43 = self._build_local_assets(
            tag="v0.1.3", source_commit="7" * 40, version_code=43,
            apk_bytes=b"RACED-APK-43", notes_bytes=notes43,
        )
        api.add_existing_release({
            "id": 430,
            "tag_name": "v0.1.3",
            "target_commitish": "7" * 40,
            "name": "v0.1.3",
            "body": notes43.decode("utf-8"),
            "draft": False,
            "prerelease": False,
            "assets": [
                {"id": 701, "name": APK_ASSET, "state": "uploaded",
                 "size": len(assets43[APK_ASSET]), "digest": sha256_digest(assets43[APK_ASSET])},
                {"id": 702, "name": METADATA_ASSET, "state": "uploaded",
                 "size": len(assets43[METADATA_ASSET]), "digest": sha256_digest(assets43[METADATA_ASSET])},
                {"id": 703, "name": METADATA_SIG_ASSET, "state": "uploaded",
                 "size": len(assets43[METADATA_SIG_ASSET]), "digest": sha256_digest(assets43[METADATA_SIG_ASSET])},
            ],
        }, {
            701: assets43[APK_ASSET],
            702: assets43[METADATA_ASSET],
            703: assets43[METADATA_SIG_ASSET],
        })
        with self.assertRaisesRegex(ValueError, "exceed"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

        # 6c: Out-of-band external Draft title edit detected right before publish
        api, prepared, local_assets = self._setup_prepared_fixture(version_code=42)
        rid = prepared["releaseId"]
        api.releases[rid]["name"] = "v0.1.2 (edited manually)"
        with self.assertRaisesRegex(PrecheckError, "title mismatch"):
            self._run_publish(api, prepared, local_assets)
        self._assert_no_publish_mutation(api, rid)

    # Case 7: 再実行・応答不明
    def test_case7_retry_and_uncertain_response_recovery(self):
        ci_evidence = {
            "sourceCommit": SOURCE_COMMIT,
            "requiredChecks": [{
                "name": "lint・unit・build",
                "checkRunId": 7001,
                "checkSuiteId": 8001,
                "conclusion": "success",
                "completedAt": "2026-12-02T06:00:00Z",
            }],
        }
        local_assets = self._build_local_assets(version_code=42)

        # 7a: Lost response on draft create + lost response on asset upload -> reuses same ID, 0 dup creates
        api = RecordingFakeGitHubApi()
        api.fail_create_after_write = True
        api.fail_upload_after_write.add(METADATA_ASSET)
        api.fail_upload_after_write.add(CANDIDATE_ASSET)
        res1 = prepare_draft_release(
            api, repository=REPO, tag=TAG, title=TAG, prerelease=False,
            source_commit=SOURCE_COMMIT, workflow_commit=WORKFLOW_COMMIT,
            ci_evidence=ci_evidence, signing_run_id=9001, signing_run_attempt=1,
            version_code=42, cert_sha256=self.pin, notes_bytes=NOTES_PROSE,
            local_assets=local_assets,
        )
        self.assertEqual(len(api.create_calls), 1)
        self.assertEqual(len(api.upload_calls), 6)  # 5 assets + candidate record, zero duplicate uploads

        # Re-running prepare_draft_release on already-complete draft reuses ID with 0 creates & 0 uploads!
        res2 = prepare_draft_release(
            api, repository=REPO, tag=TAG, title=TAG, prerelease=False,
            source_commit=SOURCE_COMMIT, workflow_commit=WORKFLOW_COMMIT,
            ci_evidence=ci_evidence, signing_run_id=9001, signing_run_attempt=1,
            version_code=42, cert_sha256=self.pin, notes_bytes=NOTES_PROSE,
            local_assets=local_assets,
        )
        self.assertEqual(res2["releaseId"], res1["releaseId"])
        self.assertEqual(res2["candidateDigest"], res1["candidateDigest"])
        self.assertEqual(len(api.create_calls), 1)
        self.assertEqual(len(api.upload_calls), 6)

        # 7b: Partial upload recovery uploads ONLY missing assets after proving existing byte identity
        api_partial = RecordingFakeGitHubApi()
        d = api_partial.create_draft_release(
            tag=TAG, title=TAG, target_commitish=SOURCE_COMMIT,
            body_text=NOTES_PROSE.decode("utf-8"), prerelease=False,
        )
        api_partial.upload_release_asset(d["id"], APK_ASSET, local_assets[APK_ASSET])
        api_partial.upload_release_asset(d["id"], "SHA256SUMS.txt", local_assets["SHA256SUMS.txt"])
        uploads_before = len(api_partial.upload_calls)
        res_partial = prepare_draft_release(
            api_partial, repository=REPO, tag=TAG, title=TAG, prerelease=False,
            source_commit=SOURCE_COMMIT, workflow_commit=WORKFLOW_COMMIT,
            ci_evidence=ci_evidence, signing_run_id=9001, signing_run_attempt=1,
            version_code=42, cert_sha256=self.pin, notes_bytes=NOTES_PROSE,
            local_assets=local_assets,
        )
        self.assertEqual(res_partial["releaseId"], d["id"])
        self.assertEqual(len(api_partial.create_calls), 1)
        # Uploaded only the 3 missing distribution assets + RELEASE_CANDIDATE.json = 4
        self.assertEqual(len(api_partial.upload_calls) - uploads_before, 4)

        # 7c: Uncertain publish response where server DID publish cleanly -> converges as success, 0 retries!
        api_pub, prepared, assets = self._setup_prepared_fixture()
        api_pub.fail_publish_after_write = True
        pub = self._run_publish(api_pub, prepared, assets)
        self.assertTrue(pub["convergedFromUncertainResponse"])
        self.assertEqual(len(api_pub.publish_calls), 1)

        # 7d: Uncertain publish response where server did NOT publish -> incident raised, 0 retries!
        api_pub2, prepared2, assets2 = self._setup_prepared_fixture()
        api_pub2.fail_publish_before_write = True
        with self.assertRaises(PostPublishIncidentError) as ctx:
            self._run_publish(api_pub2, prepared2, assets2)
        self.assertEqual(ctx.exception.incident["actionTaken"], "halted_no_auto_mutation")
        self.assertEqual(len(api_pub2.publish_calls), 1)
        self.assertEqual(api_pub2.delete_calls, [])

    def test_uncertain_later_upload_rechecks_earlier_assets(self):
        api = RecordingFakeGitHubApi()
        api.check_runs[SOURCE_COMMIT] = _make_check_runs(SOURCE_COMMIT)
        ci_evidence = verify_required_ci(api.list_check_runs(SOURCE_COMMIT), SOURCE_COMMIT)
        upload = api.upload_release_asset

        def upload_and_change_earlier_asset(release_id, name, payload):
            if name == METADATA_ASSET:
                apk = next(a for a in api.releases[release_id]["assets"] if a["name"] == APK_ASSET)
                api.asset_bytes[apk["id"]] = b"changed"
            return upload(release_id, name, payload)

        api.fail_upload_after_write.add(METADATA_ASSET)
        with patch.object(api, "upload_release_asset", side_effect=upload_and_change_earlier_asset):
            with self.assertRaisesRegex(PrecheckError, f"bytes differ from local bytes: {APK_ASSET}"):
                prepare_draft_release(
                    api, repository=REPO, tag=TAG, title=TAG, prerelease=False,
                    source_commit=SOURCE_COMMIT, workflow_commit=WORKFLOW_COMMIT,
                    ci_evidence=ci_evidence, signing_run_id=9001, signing_run_attempt=1,
                    version_code=42, cert_sha256=self.pin, notes_bytes=NOTES_PROSE,
                    local_assets=self._build_local_assets(),
                )
        self.assertEqual([call["name"] for call in api.upload_calls], [APK_ASSET, METADATA_ASSET])

    def test_recover_existing_draft_before_build(self):
        api, prepared, _ = self._setup_prepared_fixture(add_history=False)
        rid = prepared["releaseId"]
        recovery = dict(
            repository=REPO, tag=TAG, source_commit=SOURCE_COMMIT, expected_pin=self.pin,
            is_main_ancestor=lambda sha: sha in (SOURCE_COMMIT, WORKFLOW_COMMIT),
            read_notes_blob=lambda sha, tag: NOTES_RAW_BLOB,
        )
        self.assertIsNone(recover_existing_draft(api, **{**recovery, "tag": "v0.1.9"}))
        upload_count = len(api.upload_calls)
        result = recover_existing_draft(api, **recovery)
        self.assertEqual(result["candidateDigest"], prepared["candidateDigest"])
        self.assertEqual(result["releaseId"], rid)
        self.assertEqual(len(api.upload_calls), upload_count)

        draft = api.releases[rid]
        draft["assets"] = [a for a in draft["assets"] if a["name"] != CANDIDATE_ASSET]
        result = recover_existing_draft(api, **recovery)
        self.assertEqual(result["candidateDigest"], prepared["candidateDigest"])
        self.assertEqual(api.upload_calls[upload_count:], [{"releaseId": rid, "name": CANDIDATE_ASSET}])

        signing = next(a for a in draft["assets"] if a["name"] == "SIGNING.txt")
        api.asset_bytes[signing["id"]] = b"tampered"
        with self.assertRaisesRegex(PrecheckError, "size/digest mismatch: SIGNING.txt"):
            recover_existing_draft(api, **recovery)
        draft["assets"].remove(signing)
        with self.assertRaisesRegex(PrecheckError, "missing distribution assets"):
            recover_existing_draft(api, **recovery)
        self.assertEqual(len(api.upload_calls), upload_count + 1)
        self.assertEqual(len(api.create_calls), 1)
        self._assert_no_publish_mutation(api, rid)

    def test_publish_cli_rejects_downgraded_unsigned_history(self):
        api, prepared, _ = self._setup_prepared_fixture(version_code=2, add_history=False)
        old = {
            "id": 999999999, "tag_name": "v0.1.1", "draft": False,
            "body": _legacy_marker(1, self.pin), "assets": [{"name": APK_ASSET}],
        }
        api.add_existing_release(old)
        with (
            tempfile.TemporaryDirectory() as tmpdir,
            patch("release_precheck.GhApiClient", return_value=api),
            patch("release_precheck._git_is_main_ancestor", return_value=True),
            patch("release_precheck._git_read_notes_blob", return_value=NOTES_RAW_BLOB),
            patch("release_precheck.inspect_apk_bytes"),
            redirect_stderr(io.StringIO()) as stderr,
        ):
            self.assertEqual(main([
                "publish", "--repository", REPO, "--tag", TAG,
                "--candidate-digest", prepared["candidateDigest"],
                "--approval-comment-id", "99001", "--approval-issue", str(ISSUE_NUMBER),
                "--expected-pin", self.pin,
                "--verified-candidate-out", str(Path(tmpdir) / "candidate.json"),
                "--expected-notes-out", str(Path(tmpdir) / "notes.txt"),
            ]), 1)
        self.assertIn("unsigned legacy metadata not permitted", stderr.getvalue())
        self._assert_no_publish_mutation(api, prepared["releaseId"])

    def test_signed_dev_and_alpha_are_accepted_outside_legacy_allowlist(self):
        for tag in ("v0.1.3-dev.1", "v0.1.3-alpha.1"):
            with self.subTest(tag=tag):
                notes = b"# Cinematic Camera internal probe\n"
                assets = self._build_local_assets(tag=tag, notes_bytes=notes)
                api = RecordingFakeGitHubApi()
                draft = api.create_draft_release(
                    tag=tag, title=tag, target_commitish=SOURCE_COMMIT,
                    body_text=notes.decode(), prerelease=True,
                )
                for name, payload in assets.items():
                    api.upload_release_asset(draft["id"], name, payload)
                api.releases[draft["id"]]["draft"] = False
                validate_history(
                    api.list_releases(), "43", self.pin, api.download_asset,
                    repository=REPO, legacy_release_ids=(),
                )
                with self.assertRaisesRegex(ValueError, "exceed"):
                    validate_history(
                        api.list_releases(), "42", self.pin, api.download_asset,
                        repository=REPO, legacy_release_ids=(),
                    )

    # Case 8: 公開後不一致
    def test_case8_post_publish_mismatch_records_incident_and_halts(self):
        tamper_cases = [
            ("altered_body", lambda a, rid: a.releases[rid].__setitem__("body", "tampered\n")),
            ("altered_prerelease", lambda a, rid: a.releases[rid].__setitem__("prerelease", True)),
            ("altered_tag_commit", lambda a, rid: a.tag_refs[TAG]["object"].__setitem__("sha", "9" * 40)),
            ("altered_apk_bytes", lambda a, rid: a.asset_bytes.__setitem__(
                next(x["id"] for x in a.releases[rid]["assets"] if x["name"] == APK_ASSET),
                b"CORRUPTED-POST-PUBLISH-APK",
            )),
        ]
        for name, tamper_fn in tamper_cases:
            with self.subTest(post_publish_tamper=name):
                api, prepared, local_assets = self._setup_prepared_fixture()
                rid = prepared["releaseId"]
                api.post_publish_tamper = tamper_fn
                pub = self._run_publish(api, prepared, local_assets)
                self.assertEqual(len(api.publish_calls), 1)
                with self.assertRaises(PostPublishIncidentError) as ctx:
                    verify_post_publish(
                        api,
                        candidate=pub["candidate"],
                        candidate_digest=prepared["candidateDigest"],
                        expected_pin=self.pin,
                        inspect_apk=self._make_apk_inspector(valid_apk_bytes=local_assets[APK_ASSET]),
                        expected_notes_bytes=pub["expectedNotesBytes"],
                    )
                incident = ctx.exception.incident
                self.assertEqual(incident["status"], "POST_PUBLISH_MISMATCH")
                self.assertEqual(incident["releaseId"], rid)
                self.assertEqual(incident["tag"], TAG)
                self.assertEqual(incident["actionTaken"], "halted_no_auto_mutation")
                # Must NEVER auto-delete, overwrite, or republish!
                self.assertEqual(len(api.publish_calls), 1)
                self.assertEqual(api.delete_calls, [])
                self.assertEqual(api.overwrite_calls, [])

        # Also test annotated tag dereferencing succeeds when pointing to SOURCE_COMMIT
        api, prepared, local_assets = self._setup_prepared_fixture()
        rid = prepared["releaseId"]
        pub = self._run_publish(api, prepared, local_assets)
        tag_obj_sha = "f" * 40
        api.tag_refs[TAG] = {"ref": f"refs/tags/{TAG}", "object": {"type": "tag", "sha": tag_obj_sha}}
        api.tag_objects[tag_obj_sha] = {"object": {"type": "commit", "sha": SOURCE_COMMIT}}
        post = verify_post_publish(
            api,
            candidate=pub["candidate"],
            candidate_digest=prepared["candidateDigest"],
            expected_pin=self.pin,
            inspect_apk=self._make_apk_inspector(valid_apk_bytes=local_assets[APK_ASSET]),
            expected_notes_bytes=pub["expectedNotesBytes"],
        )
        self.assertEqual(post["resolvedTagCommit"], SOURCE_COMMIT)


if __name__ == "__main__":
    unittest.main()
