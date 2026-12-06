"""Pre-publish verification, idempotent draft preparation, and post-publish checks.

Implements the Issue #476 three-stage release separation for stable vX.Y.Z tags:
1. Prepare: validate required CI, build/verify candidate record, create/recover
   Draft Release and attach signed metadata + verification assets.
2. Publish (pre-check + un-draft): verify owner approval comment, CI, main
   ancestry, unused tag, Draft body/assets, CMS signature, real APK via
   apksigner/aapt, and full versionCode history; then un-draft by numeric
   Release ID only.
3. Post-publish verification: re-fetch the published Release by ID and tag,
   re-verify body, assets, CMS signature, real APK, and tag ref commit SHA.
   On mismatch, record an incident and halt without deleting/overwriting.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.parse
from pathlib import Path

from check_internal_version_code import LEGACY_RELEASE_IDS, validate_history
from check_internal_version_code import PREFIX as LEGACY_MARKER_PREFIX
from cms_metadata import (
    APK_ASSET,
    APPLICATION_ID,
    CANDIDATE_ASSET,
    HEX40_RE,
    HEX64_ANY_RE,
    HEX64_LOWER_RE,
    HEX64_UPPER_RE,
    MAX_METADATA_SIZE,
    MAX_VERSION_CODE,
    METADATA_ASSET,
    METADATA_SIG_ASSET,
    REPO_RE,
    STABLE_TAG_RE,
    canonical_json_bytes,
    parse_strict_json,
    sha256_digest,
    sha256_hex,
    validate_release_metadata,
    verify_cms_detached,
)
from compose_stable_release_notes import approved_prose

CANDIDATE_SCHEMA_VERSION = 1
ALLOWED_STABLE_ASSETS = (
    APK_ASSET,
    METADATA_ASSET,
    METADATA_SIG_ASSET,
    "SHA256SUMS.txt",
    "SIGNING.txt",
)
REQUIRED_CHECKS_DEFAULT = ("lint・unit・build",)
APPROVAL_PHRASE = "この候補の公開を承認"
DEFAULT_PINNED_CERT_SHA256 = (
    "2E84FE61E2D9E71CD35F8D3235BE7F606E622B89F29EDCD9925E4BDA6BCE193C"
)
DEFAULT_APPROVER_USER_ID = 54256093
DEFAULT_APPROVER_LOGIN = "reitojike"
DEFAULT_TARGET_SDK = "37"
DEFAULT_BUILD_TOOLS = "36.0.0"

SHA256_DIGEST_RE = re.compile(r"sha256:[0-9a-f]{64}")
TAG_MENTION_RE = re.compile(r"\bv[0-9]+\.[0-9]+\.[0-9]+(?:-(?:alpha|dev)\.[1-9][0-9]*)?\b")

DISALLOWED_APPROVAL_TERMS = (
    "撤回",
    "取消",
    "取り消し",
    "不承認",
    "却下",
    "保留",
    "仮承認",
    "条件付き",
    "中止",
    "見送り",
    "未承認",
    "承認しない",
    "公開しない",
    "差し止め",
    "revoke",
    "withdraw",
    "cancel",
    "reject",
    "hold",
    "not approve",
    "do not publish",
)
RETRACTION_TERMS = (
    "撤回",
    "取消",
    "取り消し",
    "不承認",
    "却下",
    "承認しない",
    "公開しない",
    "中止",
    "停止",
    "差し止め",
    "revoke",
    "withdraw",
    "cancel",
    "reject",
    "not approve",
    "do not publish",
    "halt",
)
# These phrases explicitly retract the approval even without a candidate identifier.
APPROVAL_RETRACTION_PHRASES = ("承認撤回", "承認取消", "承認取り消し")

CANDIDATE_KEYS = frozenset({
    "schemaVersion",
    "repository",
    "releaseId",
    "tag",
    "title",
    "prerelease",
    "targetCommitish",
    "sourceCommit",
    "workflowCommit",
    "ciEvidence",
    "signingRunId",
    "signingRunAttempt",
    "applicationId",
    "versionName",
    "versionCode",
    "certSha256",
    "releaseNotesSha256",
    "assets",
})
CANDIDATE_ASSET_KEYS = frozenset({"name", "id", "size", "sha256"})


class PrecheckError(ValueError):
    """Raised when pre-publish or prepare verification fails safely."""


class UncertainResponseError(RuntimeError):
    """Raised when a mutating GitHub API call ended with an unknown outcome."""


class PostPublishIncidentError(RuntimeError):
    """Raised when post-publish verification detects a mismatch."""

    def __init__(self, message, *, incident):
        super().__init__(message)
        self.incident = incident


def require(ok, message):
    if not ok:
        raise PrecheckError(message)


def _require_pos_int(value, label, *, max_value=None):
    require(type(value) is int and value > 0, f"{label} must be a positive integer")
    if max_value is not None:
        require(value <= max_value, f"{label} exceeds allowed maximum")
    return value


def _flatten_pages(pages):
    require(isinstance(pages, list), "expected paginated list")
    items = []
    for page in pages:
        require(isinstance(page, list), "expected list page")
        items.extend(page)
    return items


def verify_required_ci(check_runs_payload, source_commit, required_checks=REQUIRED_CHECKS_DEFAULT):
    require(isinstance(source_commit, str) and HEX40_RE.fullmatch(source_commit.lower()) is not None,
            "invalid source commit SHA for CI check")
    commit_lower = source_commit.lower()
    require(bool(required_checks), "required_checks must not be empty")

    if isinstance(check_runs_payload, dict):
        raw_pages = [check_runs_payload]
    elif isinstance(check_runs_payload, list):
        raw_pages = check_runs_payload
    else:
        raise PrecheckError("invalid check-runs response shape")

    all_runs = []
    for page in raw_pages:
        require(isinstance(page, dict) and isinstance(page.get("check_runs"), list),
                "invalid check-runs page")
        all_runs.extend(page["check_runs"])

    evidence_runs = []
    for check_name in required_checks:
        matching = [
            run for run in all_runs
            if isinstance(run, dict)
            and run.get("name") == check_name
            and isinstance(run.get("head_sha"), str)
            and run["head_sha"].lower() == commit_lower
            and isinstance(run.get("app"), dict)
            and run["app"].get("slug") == "github-actions"
            and type(run.get("id")) is int
            and run["id"] > 0
        ]
        require(bool(matching), f"required Android CI check missing: {check_name}")
        latest = max(matching, key=lambda r: r["id"])
        require(latest.get("status") == "completed",
                f"required Android CI check not completed: {check_name}")
        require(latest.get("conclusion") == "success",
                f"required Android CI check did not succeed: {check_name} ({latest.get('conclusion')})")
        suite = latest.get("check_suite") or {}
        suite_id = suite.get("id")
        require(type(suite_id) is int and suite_id > 0,
                f"required Android CI check missing valid check_suite.id: {check_name}")
        completed_at = latest.get("completed_at")
        require(isinstance(completed_at, str) and bool(completed_at),
                f"required Android CI check missing completed_at: {check_name}")
        evidence_runs.append({
            "name": check_name,
            "checkRunId": latest["id"],
            "checkSuiteId": suite_id,
            "conclusion": "success",
            "completedAt": completed_at,
        })

    return {
        "sourceCommit": commit_lower,
        "requiredChecks": evidence_runs,
    }


def verify_apk_inspection(
    apksigner_output,
    aapt_badging_output,
    *,
    expected_pin,
    expected_version_name,
    expected_version_code,
    expected_application_id=APPLICATION_ID,
    expected_target_sdk=DEFAULT_TARGET_SDK,
):
    require(isinstance(expected_pin, str) and HEX64_ANY_RE.fullmatch(expected_pin) is not None,
            "invalid expected pin")
    require(type(expected_version_code) is int and 0 < expected_version_code <= MAX_VERSION_CODE,
            "invalid expected versionCode")

    signer_lines = apksigner_output.replace("\r\n", "\n").splitlines()
    require("Number of signers: 1" in signer_lines,
            "APK must have exactly 1 signer")
    cert_matches = [
        line.split(": ", 1)[1].strip().upper()
        for line in signer_lines
        if line.startswith("Signer #1 certificate SHA-256 digest: ")
    ]
    require(len(cert_matches) == 1 and cert_matches[0] == expected_pin.upper(),
            "APK signer certificate SHA-256 does not match pinned certificate")

    badging_lines = aapt_badging_output.replace("\r\n", "\n").splitlines()
    pkg_pattern = re.compile(
        rf"^package: name='{re.escape(expected_application_id)}' "
        rf"versionCode='{expected_version_code}' "
        rf"versionName='{re.escape(expected_version_name)}'(?: |$)"
    )
    require(any(pkg_pattern.search(line) for line in badging_lines),
            "APK package/versionCode/versionName mismatch")
    require(f"targetSdkVersion:'{expected_target_sdk}'" in badging_lines,
            f"APK targetSdkVersion must be {expected_target_sdk}")
    require(not any(line.startswith("application-debuggable") for line in badging_lines),
            "release APK must not be debuggable")
    return cert_matches[0]


def inspect_apk_bytes(
    apk_bytes,
    *,
    android_home,
    expected_pin,
    expected_version_name,
    expected_version_code,
    build_tools_version=DEFAULT_BUILD_TOOLS,
):
    require(isinstance(apk_bytes, (bytes, bytearray)) and len(apk_bytes) > 0,
            "empty APK bytes")
    require(bool(android_home), "ANDROID_HOME is required to inspect APK")
    tools_dir = Path(android_home) / "build-tools" / build_tools_version
    apksigner = tools_dir / "apksigner"
    aapt = tools_dir / "aapt"
    require(apksigner.is_file() and aapt.is_file(),
            f"Android build-tools {build_tools_version} not found under ANDROID_HOME")

    with tempfile.TemporaryDirectory() as tmpdir:
        apk_path = Path(tmpdir) / APK_ASSET
        apk_path.write_bytes(bytes(apk_bytes))
        sig_proc = subprocess.run(
            [str(apksigner), "verify", "--verbose", "--print-certs", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        require(sig_proc.returncode == 0,
                f"apksigner verification failed: {sig_proc.stderr.strip()}")
        aapt_proc = subprocess.run(
            [str(aapt), "dump", "badging", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        require(aapt_proc.returncode == 0,
                f"aapt dump badging failed: {aapt_proc.stderr.strip()}")
    return verify_apk_inspection(
        sig_proc.stdout,
        aapt_proc.stdout,
        expected_pin=expected_pin,
        expected_version_name=expected_version_name,
        expected_version_code=expected_version_code,
    )


def build_candidate_record(
    *,
    repository,
    release_id,
    tag,
    title,
    prerelease,
    source_commit,
    workflow_commit,
    ci_evidence,
    signing_run_id,
    signing_run_attempt,
    version_code,
    cert_sha256,
    release_notes_sha256,
    assets,
):
    sorted_assets = sorted(
        (
            {
                "name": item["name"],
                "id": item["id"],
                "size": item["size"],
                "sha256": item["sha256"].lower(),
            }
            for item in assets
        ),
        key=lambda item: item["name"],
    )
    payload = {
        "schemaVersion": CANDIDATE_SCHEMA_VERSION,
        "repository": repository,
        "releaseId": release_id,
        "tag": tag,
        "title": title,
        "prerelease": prerelease,
        "targetCommitish": source_commit.lower(),
        "sourceCommit": source_commit.lower(),
        "workflowCommit": workflow_commit.lower(),
        "ciEvidence": ci_evidence,
        "signingRunId": signing_run_id,
        "signingRunAttempt": signing_run_attempt,
        "applicationId": APPLICATION_ID,
        "versionName": tag,
        "versionCode": version_code,
        "certSha256": cert_sha256.upper(),
        "releaseNotesSha256": release_notes_sha256.lower(),
        "assets": sorted_assets,
    }
    raw = canonical_json_bytes(payload)
    digest = sha256_digest(raw)
    validate_candidate_record(
        raw,
        expected_digest=digest,
        expected_repo=repository,
        expected_tag=tag,
        expected_pin=cert_sha256,
    )
    return raw, digest


def validate_candidate_record(
    raw,
    *,
    expected_digest=None,
    expected_repo=None,
    expected_tag=None,
    expected_pin=None,
):
    try:
        parsed = parse_strict_json(raw, max_size=MAX_METADATA_SIZE)
    except ValueError as exc:
        raise PrecheckError(f"invalid candidate record JSON: {exc}") from exc

    if expected_digest is not None:
        require(SHA256_DIGEST_RE.fullmatch(expected_digest) is not None,
                "invalid expected candidate_digest format")
        actual_digest = sha256_digest(bytes(raw))
        require(actual_digest == expected_digest, "candidate record digest mismatch")

    require(set(parsed.keys()) == CANDIDATE_KEYS, "unexpected or missing candidate record keys")
    require(type(parsed["schemaVersion"]) is int
            and parsed["schemaVersion"] == CANDIDATE_SCHEMA_VERSION,
            "unsupported candidate schemaVersion")
    require(isinstance(parsed["repository"], str)
            and REPO_RE.fullmatch(parsed["repository"]) is not None,
            "invalid candidate repository")
    if expected_repo is not None:
        require(parsed["repository"] == expected_repo, "candidate repository mismatch")

    _require_pos_int(parsed["releaseId"], "releaseId")
    require(isinstance(parsed["tag"], str) and STABLE_TAG_RE.fullmatch(parsed["tag"]) is not None,
            "candidate tag must be a stable vX.Y.Z tag")
    if expected_tag is not None:
        require(parsed["tag"] == expected_tag, "candidate tag mismatch")

    require(parsed["title"] == parsed["tag"], "candidate title must match tag")
    require(parsed["prerelease"] is False, "stable candidate must have prerelease=false")
    require(isinstance(parsed["sourceCommit"], str)
            and HEX40_RE.fullmatch(parsed["sourceCommit"]) is not None,
            "invalid candidate sourceCommit")
    require(parsed["targetCommitish"] == parsed["sourceCommit"],
            "candidate targetCommitish must match sourceCommit")
    require(isinstance(parsed["workflowCommit"], str)
            and HEX40_RE.fullmatch(parsed["workflowCommit"]) is not None,
            "invalid candidate workflowCommit")

    ci_ev = parsed["ciEvidence"]
    require(isinstance(ci_ev, dict)
            and ci_ev.get("sourceCommit") == parsed["sourceCommit"]
            and isinstance(ci_ev.get("requiredChecks"), list)
            and bool(ci_ev["requiredChecks"]),
            "invalid candidate ciEvidence")
    for chk in ci_ev["requiredChecks"]:
        require(isinstance(chk, dict)
                and isinstance(chk.get("name"), str) and bool(chk["name"])
                and type(chk.get("checkRunId")) is int and chk["checkRunId"] > 0
                and type(chk.get("checkSuiteId")) is int and chk["checkSuiteId"] > 0
                and chk.get("conclusion") == "success"
                and isinstance(chk.get("completedAt"), str) and bool(chk["completedAt"]),
                "invalid ciEvidence check entry")

    _require_pos_int(parsed["signingRunId"], "signingRunId")
    _require_pos_int(parsed["signingRunAttempt"], "signingRunAttempt")
    require(parsed["applicationId"] == APPLICATION_ID, "unexpected candidate applicationId")
    require(parsed["versionName"] == parsed["tag"], "candidate versionName must match tag")
    _require_pos_int(parsed["versionCode"], "versionCode", max_value=MAX_VERSION_CODE)
    require(isinstance(parsed["certSha256"], str)
            and HEX64_UPPER_RE.fullmatch(parsed["certSha256"]) is not None,
            "invalid candidate certSha256")
    if expected_pin is not None:
        require(HEX64_ANY_RE.fullmatch(expected_pin) is not None, "invalid expected pin")
        require(parsed["certSha256"] == expected_pin.upper(), "candidate certSha256 pin mismatch")
    require(isinstance(parsed["releaseNotesSha256"], str)
            and HEX64_LOWER_RE.fullmatch(parsed["releaseNotesSha256"]) is not None,
            "invalid candidate releaseNotesSha256")

    assets = parsed["assets"]
    require(isinstance(assets, list) and len(assets) == len(ALLOWED_STABLE_ASSETS),
            "candidate must list exact allowed distribution assets")
    seen_names = set()
    seen_ids = set()
    for item in assets:
        require(isinstance(item, dict) and set(item.keys()) == CANDIDATE_ASSET_KEYS,
                "invalid asset entry in candidate record")
        require(isinstance(item["name"], str) and item["name"] not in seen_names,
                "duplicate or invalid asset name in candidate record")
        seen_names.add(item["name"])
        _require_pos_int(item["id"], f"asset.id ({item['name']})")
        require(item["id"] not in seen_ids, "duplicate asset ID in candidate record")
        seen_ids.add(item["id"])
        _require_pos_int(item["size"], f"asset.size ({item['name']})")
        require(isinstance(item["sha256"], str)
                and HEX64_LOWER_RE.fullmatch(item["sha256"]) is not None,
                f"invalid asset.sha256 ({item['name']})")
    require(seen_names == set(ALLOWED_STABLE_ASSETS),
            "candidate asset names do not match allowed set")
    return parsed


def verify_approval_comment(
    comment,
    *,
    expected_repo,
    expected_issue_number,
    expected_approver_id,
    expected_approver_login,
    expected_candidate_digest,
    expected_tag,
    subsequent_comments=(),
):
    require(isinstance(comment, dict), "approval comment missing or invalid")
    comment_id = _require_pos_int(comment.get("id"), "approval comment id")
    _require_pos_int(expected_issue_number, "expected_issue_number")
    _require_pos_int(expected_approver_id, "expected_approver_id")
    require(SHA256_DIGEST_RE.fullmatch(expected_candidate_digest) is not None,
            "invalid candidate_digest format")

    issue_url = comment.get("issue_url")
    expected_suffix = f"/repos/{expected_repo}/issues/{expected_issue_number}"
    require(isinstance(issue_url, str) and issue_url.endswith(expected_suffix),
            "approval comment does not belong to target repository/issue")

    user = comment.get("user")
    require(isinstance(user, dict), "approval comment missing user")
    require(type(user.get("id")) is int and user["id"] == expected_approver_id,
            "approval comment author ID does not match confirmed owner")
    require(user.get("login") == expected_approver_login,
            "approval comment author login does not match confirmed owner")
    require(user.get("type") == "User",
            "approval comment author must be a human User account")
    require(comment.get("author_association") == "OWNER",
            "approval comment author must have OWNER association")

    created_at = comment.get("created_at")
    updated_at = comment.get("updated_at")
    require(isinstance(created_at, str) and bool(created_at)
            and isinstance(updated_at, str) and bool(updated_at),
            "approval comment missing timestamps")
    require(created_at == updated_at,
            "approval comment was edited after creation; a new unedited approval comment is required")

    body = comment.get("body")
    require(isinstance(body, str) and bool(body.strip()), "approval comment body is empty")
    require(APPROVAL_PHRASE in body,
            f"approval comment missing required phrase: {APPROVAL_PHRASE}")
    require(expected_candidate_digest in body,
            "approval comment does not contain expected candidate digest")

    found_digests = set(SHA256_DIGEST_RE.findall(body))
    require(found_digests == {expected_candidate_digest},
            "approval comment references ambiguous or different candidate digests")

    mentioned_tags = set(TAG_MENTION_RE.findall(body))
    if mentioned_tags:
        require(mentioned_tags == {expected_tag},
                f"approval comment references unexpected tag(s): {sorted(mentioned_tags)}")

    body_lower = body.casefold()
    for term in DISALLOWED_APPROVAL_TERMS:
        require(term.casefold() not in body_lower,
                f"approval comment contains ambiguous or negative term: {term}")

    for later in subsequent_comments:
        if not isinstance(later, dict):
            continue
        later_id = later.get("id")
        if type(later_id) is not int or later_id <= comment_id:
            continue
        later_user = later.get("user") or {}
        if later_user.get("id") != expected_approver_id:
            continue
        later_body = later.get("body") or ""
        later_lower = later_body.casefold()
        has_retraction = any(term.casefold() in later_lower for term in RETRACTION_TERMS)
        if not has_retraction:
            continue
        references_target = (
            expected_candidate_digest in later_body
            or expected_tag in later_body
            or str(comment_id) in later_body
            or any(phrase in later_body for phrase in APPROVAL_RETRACTION_PHRASES)
        )
        require(not references_target,
                f"approval comment {comment_id} was retracted by later comment {later_id}")

    return {
        "commentId": comment_id,
        "issueNumber": expected_issue_number,
        "approverId": expected_approver_id,
        "approverLogin": expected_approver_login,
        "createdAt": created_at,
    }


def _verify_sha256sums(sha256sums_bytes, expected_apk_sha256):
    expected_line = f"{expected_apk_sha256.lower()}  {APK_ASSET}\n".encode("utf-8")
    require(sha256sums_bytes == expected_line, "SHA256SUMS.txt does not match APK SHA-256")


def _verify_draft_assets_match_local(draft, local_assets, download_asset):
    existing_by_name = {}
    for asset in draft.get("assets", []):
        name = asset.get("name")
        require(isinstance(name, str) and name not in existing_by_name,
                f"duplicate asset on draft: {name}")
        existing_by_name[name] = asset

    allowed_with_candidate = set(local_assets.keys()) | {CANDIDATE_ASSET}
    for name in existing_by_name:
        require(name in allowed_with_candidate, f"unexpected asset on draft: {name}")

    verified = {}
    for name, expected_bytes in local_assets.items():
        if name not in existing_by_name:
            continue
        asset = existing_by_name[name]
        require(asset.get("state") == "uploaded", f"partial/non-uploaded asset on draft: {name}")
        _require_pos_int(asset.get("id"), f"asset.id ({name})")
        require(asset.get("size") == len(expected_bytes),
                f"existing draft asset size mismatch: {name}")
        expected_digest = sha256_digest(expected_bytes)
        if "digest" in asset and asset["digest"] is not None:
            require(asset["digest"] == expected_digest,
                    f"existing draft asset digest mismatch: {name}")
        downloaded = download_asset(asset["id"])
        require(bytes(downloaded) == expected_bytes,
                f"existing draft asset bytes differ from local bytes: {name}")
        verified[name] = asset
    return existing_by_name, verified


def _verify_existing_draft_identity(draft, *, tag, title, prerelease, source_commit, notes_bytes):
    require(draft.get("draft") is True,
            f"existing release for {tag} is already published; refusing to reuse")
    require(draft.get("tag_name") == tag, "existing draft tag mismatch")
    require(draft.get("name") == title, "existing draft title mismatch")
    require(draft.get("prerelease") is prerelease, "existing draft prerelease flag mismatch")
    require((draft.get("target_commitish") or "").lower() == source_commit.lower(),
            "existing draft target_commitish mismatch")
    draft_body = (draft.get("body") or "").encode("utf-8")
    require(draft_body == notes_bytes, "existing draft body differs from approved release notes")


def prepare_draft_release(
    api,
    *,
    repository,
    tag,
    title,
    prerelease,
    source_commit,
    workflow_commit,
    ci_evidence,
    signing_run_id,
    signing_run_attempt,
    version_code,
    cert_sha256,
    notes_bytes,
    local_assets,
    existing_release_id=None,
    verify_cms=verify_cms_detached,
):
    require(STABLE_TAG_RE.fullmatch(tag) is not None, "prepare_draft_release is for stable tags only")
    require(prerelease is False, "stable draft must have prerelease=false")
    require(title == tag, "stable draft title must match tag")
    require(set(local_assets.keys()) == set(ALLOWED_STABLE_ASSETS),
            "local_assets must contain exact allowed distribution assets")
    require(isinstance(notes_bytes, (bytes, bytearray)) and len(notes_bytes) > 0,
            "notes_bytes must be non-empty")
    notes_bytes = bytes(notes_bytes)
    require(LEGACY_MARKER_PREFIX.encode("utf-8") not in notes_bytes,
            "stable release notes must not contain legacy hidden marker")

    # Verify local signed metadata and SHA256SUMS before making any GitHub writes.
    verify_cms(local_assets[METADATA_ASSET], local_assets[METADATA_SIG_ASSET], cert_sha256)
    meta = validate_release_metadata(
        local_assets[METADATA_ASSET],
        expected_repo=repository,
        expected_tag=tag,
        expected_pin=cert_sha256,
    )
    require(meta["sourceCommit"] == source_commit.lower(), "metadata sourceCommit mismatch")
    require(meta["workflowCommit"] == workflow_commit.lower(), "metadata workflowCommit mismatch")
    require(meta["versionCode"] == version_code, "metadata versionCode mismatch")
    require(meta["signingRunId"] == signing_run_id
            and meta["signingRunAttempt"] == signing_run_attempt,
            "metadata signing run identity mismatch")
    require(meta["releaseNotesSha256"] == sha256_hex(notes_bytes),
            "metadata releaseNotesSha256 mismatch")
    apk_bytes = local_assets[APK_ASSET]
    require(meta["apk"]["size"] == len(apk_bytes)
            and meta["apk"]["sha256"] == sha256_hex(apk_bytes),
            "metadata APK size/sha256 mismatch")
    _verify_sha256sums(local_assets["SHA256SUMS.txt"], meta["apk"]["sha256"])

    require(api.get_tag_ref(tag) is None, f"tag ref already exists: {tag}")

    def find_tag_releases():
        all_releases = _flatten_pages(api.list_releases())
        return [r for r in all_releases if r.get("tag_name") == tag]

    matching = find_tag_releases()
    require(len(matching) <= 1, f"multiple existing releases/drafts found for tag {tag}")

    if existing_release_id is not None:
        require(len(matching) == 1 and matching[0].get("id") == existing_release_id,
                "existing draft changed during recovery")

    if len(matching) == 1:
        draft = matching[0]
        _verify_existing_draft_identity(
            draft,
            tag=tag,
            title=title,
            prerelease=prerelease,
            source_commit=source_commit,
            notes_bytes=notes_bytes,
        )
        release_id = _require_pos_int(draft.get("id"), "draft release id")
    else:
        try:
            draft = api.create_draft_release(
                tag=tag,
                title=title,
                target_commitish=source_commit.lower(),
                body_text=notes_bytes.decode("utf-8"),
                prerelease=prerelease,
            )
            release_id = _require_pos_int(draft.get("id"), "created draft release id")
        except UncertainResponseError:
            require(api.get_tag_ref(tag) is None,
                    f"tag ref appeared during uncertain draft creation: {tag}")
            recovered = find_tag_releases()
            require(len(recovered) == 1,
                    "cannot recover draft after uncertain create response; manual inspection required")
            draft = recovered[0]
            _verify_existing_draft_identity(
                draft,
                tag=tag,
                title=title,
                prerelease=prerelease,
                source_commit=source_commit,
                notes_bytes=notes_bytes,
            )
            release_id = _require_pos_int(draft.get("id"), "recovered draft release id")

    # Verify existing assets and upload only missing distribution assets.
    draft = api.get_release(release_id)
    _verify_existing_draft_identity(
        draft,
        tag=tag,
        title=title,
        prerelease=prerelease,
        source_commit=source_commit,
        notes_bytes=notes_bytes,
    )
    _, verified_existing = _verify_draft_assets_match_local(draft, local_assets, api.download_asset)

    if existing_release_id is not None:
        require(set(verified_existing) == set(ALLOWED_STABLE_ASSETS),
                "existing draft is missing distribution assets; recovery stopped")

    for name in ALLOWED_STABLE_ASSETS:
        if name in verified_existing:
            continue
        payload = local_assets[name]
        try:
            api.upload_release_asset(release_id, name, payload)
        except UncertainResponseError:
            draft = api.get_release(release_id)
            _, rechecked = _verify_draft_assets_match_local(
                draft, local_assets, api.download_asset
            )
            if name not in rechecked:
                raise PrecheckError(
                    f"asset upload response was uncertain and {name} was not confirmed on draft {release_id}"
                )

    # Re-fetch draft to obtain confirmed numeric asset IDs for all 5 distribution assets.
    draft = api.get_release(release_id)
    _verify_existing_draft_identity(
        draft,
        tag=tag,
        title=title,
        prerelease=prerelease,
        source_commit=source_commit,
        notes_bytes=notes_bytes,
    )
    existing_by_name, verified_assets = _verify_draft_assets_match_local(
        draft, local_assets, api.download_asset
    )
    require(set(verified_assets.keys()) == set(ALLOWED_STABLE_ASSETS),
            "not all distribution assets were confirmed on draft")

    bound_assets = [
        {
            "name": name,
            "id": verified_assets[name]["id"],
            "size": len(local_assets[name]),
            "sha256": sha256_hex(local_assets[name]),
        }
        for name in ALLOWED_STABLE_ASSETS
    ]
    candidate_bytes, candidate_digest = build_candidate_record(
        repository=repository,
        release_id=release_id,
        tag=tag,
        title=title,
        prerelease=prerelease,
        source_commit=source_commit,
        workflow_commit=workflow_commit,
        ci_evidence=ci_evidence,
        signing_run_id=signing_run_id,
        signing_run_attempt=signing_run_attempt,
        version_code=version_code,
        cert_sha256=cert_sha256,
        release_notes_sha256=sha256_hex(notes_bytes),
        assets=bound_assets,
    )

    if CANDIDATE_ASSET in existing_by_name:
        cand_asset = existing_by_name[CANDIDATE_ASSET]
        require(cand_asset.get("state") == "uploaded",
                "existing candidate record asset is not uploaded")
        _require_pos_int(cand_asset.get("id"), "candidate asset id")
        require(cand_asset.get("size") == len(candidate_bytes)
                and cand_asset.get("digest", candidate_digest) in (None, candidate_digest),
                "existing candidate record size or digest mismatch")
        downloaded_cand = bytes(api.download_asset(cand_asset["id"]))
        require(downloaded_cand == candidate_bytes,
                "existing RELEASE_CANDIDATE.json differs from expected candidate record")
    else:
        try:
            api.upload_release_asset(release_id, CANDIDATE_ASSET, candidate_bytes)
        except UncertainResponseError:
            draft = api.get_release(release_id)
            cand_matches = [a for a in draft.get("assets", []) if a.get("name") == CANDIDATE_ASSET]
            require(len(cand_matches) == 1 and cand_matches[0].get("state") == "uploaded",
                    "uncertain candidate record upload could not be confirmed")
            downloaded_cand = bytes(api.download_asset(cand_matches[0]["id"]))
            require(downloaded_cand == candidate_bytes,
                    "recovered candidate record bytes differ from expected")

    candidate_obj = validate_candidate_record(
        candidate_bytes,
        expected_digest=candidate_digest,
        expected_repo=repository,
        expected_tag=tag,
        expected_pin=cert_sha256,
    )
    return {
        "releaseId": release_id,
        "candidateDigest": candidate_digest,
        "candidateBytes": candidate_bytes,
        "candidate": candidate_obj,
    }


def recover_existing_draft(
    api, *, repository, tag, source_commit, expected_pin, is_main_ancestor, read_notes_blob,
):
    """Recover from the original distribution assets already uploaded to the Draft."""
    pages = api.list_releases()
    matching = [r for r in _flatten_pages(pages) if r.get("tag_name") == tag]
    if not matching:
        return None
    require(len(matching) == 1, f"multiple existing releases/drafts found for tag {tag}")
    require(STABLE_TAG_RE.fullmatch(tag) is not None and matching[0].get("draft") is True,
            f"existing release for {tag} is not a recoverable stable draft")
    require(api.get_tag_ref(tag) is None, f"tag ref already exists: {tag}")
    release_id = _require_pos_int(matching[0].get("id"), "draft release id")
    draft = api.get_release(release_id)
    by_name = {}
    for asset in draft["assets"]:
        name = asset["name"]
        require(name in (*ALLOWED_STABLE_ASSETS, CANDIDATE_ASSET) and name not in by_name,
                f"unexpected or duplicate asset on draft: {name}")
        by_name[name] = asset
    missing = set(ALLOWED_STABLE_ASSETS) - by_name.keys()
    require(not missing, f"existing draft is missing distribution assets; recovery stopped: {sorted(missing)}")

    payloads = {}
    for name, asset in by_name.items():
        require(asset.get("state") == "uploaded", f"partial/non-uploaded asset on draft: {name}")
        asset_id = _require_pos_int(asset.get("id"), f"asset.id ({name})")
        raw = bytes(api.download_asset(asset_id))
        require(len(raw) == asset.get("size") and sha256_digest(raw) == asset.get("digest"),
                f"downloaded draft asset size/digest mismatch: {name}")
        payloads[name] = raw

    metadata = payloads[METADATA_ASSET]
    signature = payloads[METADATA_SIG_ASSET]
    meta = validate_release_metadata(
        metadata, expected_repo=repository, expected_tag=tag, expected_pin=expected_pin,
    )
    require(meta["sourceCommit"] == source_commit.lower(), "existing draft sourceCommit mismatch")
    exclude = {
        "releaseId": release_id,
        "tag": tag,
        "versionCode": meta["versionCode"],
        "releaseNotesSha256": meta["releaseNotesSha256"],
        "apkSha256": meta["apk"]["sha256"],
        "metadataSha256": sha256_hex(metadata),
        "signatureSha256": sha256_hex(signature),
    }
    validate_history(
        pages, str(meta["versionCode"]), expected_pin, api.download_asset,
        repository=repository, exclude_release=exclude, legacy_release_ids=LEGACY_RELEASE_IDS,
        target_tag=tag,
    )
    workflow_commit = meta["workflowCommit"]
    require(is_main_ancestor(source_commit), "existing draft sourceCommit is not on main")
    require(is_main_ancestor(workflow_commit), "existing draft workflowCommit is not on main")
    notes_bytes = approved_prose(read_notes_blob(workflow_commit, tag), tag, source_commit)
    ci_evidence = verify_required_ci(api.list_check_runs(source_commit), source_commit)
    if CANDIDATE_ASSET in payloads:
        candidate_raw = payloads.pop(CANDIDATE_ASSET)
        candidate = validate_candidate_record(
            candidate_raw, expected_digest=sha256_digest(candidate_raw),
            expected_repo=repository, expected_tag=tag, expected_pin=expected_pin,
        )
        # Preserve the original evidence and digest after independently rechecking current CI.
        ci_evidence = candidate["ciEvidence"]

    return prepare_draft_release(
        api, repository=repository, tag=tag, title=tag, prerelease=False,
        source_commit=source_commit, workflow_commit=workflow_commit, ci_evidence=ci_evidence,
        signing_run_id=meta["signingRunId"], signing_run_attempt=meta["signingRunAttempt"],
        version_code=meta["versionCode"], cert_sha256=expected_pin,
        notes_bytes=notes_bytes, local_assets=payloads, existing_release_id=release_id,
    )


def _verify_release_payload_against_candidate(
    release,
    candidate,
    *,
    candidate_digest,
    expected_pin,
    download_asset,
    inspect_apk,
    expected_notes_bytes=None,
    verify_cms=verify_cms_detached,
    expect_draft=True,
):
    require(release.get("id") == candidate["releaseId"], "release ID mismatch")
    require(release.get("draft") is expect_draft,
            f"expected draft={expect_draft}, got {release.get('draft')}")
    require(release.get("prerelease") is False, "stable release must have prerelease=false")
    require(release.get("tag_name") == candidate["tag"], "release tag_name mismatch")
    require(release.get("name") == candidate["title"], "release title mismatch")
    if expect_draft:
        require((release.get("target_commitish") or "").lower() == candidate["sourceCommit"],
                "draft target_commitish does not match candidate sourceCommit")

    body_bytes = (release.get("body") if release.get("body") is not None else "").encode("utf-8")
    require(LEGACY_MARKER_PREFIX.encode("utf-8") not in body_bytes,
            "stable release body must not contain legacy hidden marker")
    require(sha256_hex(body_bytes) == candidate["releaseNotesSha256"],
            "release body SHA-256 mismatch (including trailing newline)")
    if expected_notes_bytes is not None:
        require(body_bytes == expected_notes_bytes,
                "release body bytes differ from approved release-notes file")

    assets = release.get("assets")
    require(isinstance(assets, list), "invalid release assets list")
    by_name = {}
    for asset in assets:
        name = asset.get("name")
        require(isinstance(name, str) and name not in by_name,
                f"duplicate or invalid asset name: {name}")
        by_name[name] = asset

    expected_names = set(ALLOWED_STABLE_ASSETS) | {CANDIDATE_ASSET}
    require(set(by_name.keys()) == expected_names,
            f"release asset set mismatch: {sorted(by_name.keys())}")

    # Re-download and verify RELEASE_CANDIDATE.json
    cand_asset = by_name[CANDIDATE_ASSET]
    require(cand_asset.get("state") == "uploaded", "candidate asset not uploaded")
    _require_pos_int(cand_asset.get("id"), "candidate asset id")
    cand_bytes = bytes(download_asset(cand_asset["id"]))
    require(len(cand_bytes) == cand_asset.get("size"), "candidate asset size mismatch")
    if "digest" in cand_asset and cand_asset["digest"] is not None:
        require(cand_asset["digest"] == sha256_digest(cand_bytes),
                "candidate asset digest mismatch")
    require(sha256_digest(cand_bytes) == candidate_digest,
            "re-downloaded candidate record digest mismatch")

    # Re-download and verify all 5 bound distribution assets
    downloaded = {}
    for bound in candidate["assets"]:
        name = bound["name"]
        asset = by_name[name]
        require(asset.get("id") == bound["id"],
                f"asset ID changed for {name} (expected {bound['id']}, got {asset.get('id')})")
        require(asset.get("state") == "uploaded", f"asset not uploaded: {name}")
        require(asset.get("size") == bound["size"], f"asset size mismatch: {name}")
        if "digest" in asset and asset["digest"] is not None:
            require(asset["digest"] == "sha256:" + bound["sha256"],
                    f"GitHub asset digest mismatch: {name}")
        raw = bytes(download_asset(asset["id"]))
        require(len(raw) == bound["size"], f"downloaded size mismatch: {name}")
        require(sha256_hex(raw) == bound["sha256"], f"downloaded bytes SHA-256 mismatch: {name}")
        downloaded[name] = raw

    # Verify CMS detached signature and RELEASE_METADATA.json
    verified_pin = verify_cms(
        downloaded[METADATA_ASSET], downloaded[METADATA_SIG_ASSET], expected_pin
    )
    require(isinstance(verified_pin, str) and verified_pin.upper() == expected_pin.upper(),
            "CMS verified signer pin mismatch")
    meta = validate_release_metadata(
        downloaded[METADATA_ASSET],
        expected_repo=candidate["repository"],
        expected_tag=candidate["tag"],
        expected_pin=expected_pin,
    )
    apk_bound = next(a for a in candidate["assets"] if a["name"] == APK_ASSET)
    require(meta["sourceCommit"] == candidate["sourceCommit"], "metadata/candidate sourceCommit mismatch")
    require(meta["workflowCommit"] == candidate["workflowCommit"], "metadata/candidate workflowCommit mismatch")
    require(meta["signingRunId"] == candidate["signingRunId"], "metadata/candidate signingRunId mismatch")
    require(meta["signingRunAttempt"] == candidate["signingRunAttempt"],
            "metadata/candidate signingRunAttempt mismatch")
    require(meta["applicationId"] == candidate["applicationId"], "metadata/candidate applicationId mismatch")
    require(meta["versionName"] == candidate["versionName"], "metadata/candidate versionName mismatch")
    require(meta["versionCode"] == candidate["versionCode"], "metadata/candidate versionCode mismatch")
    require(meta["certSha256"] == candidate["certSha256"], "metadata/candidate certSha256 mismatch")
    require(meta["releaseNotesSha256"] == candidate["releaseNotesSha256"],
            "metadata/candidate releaseNotesSha256 mismatch")
    require(meta["apk"]["name"] == apk_bound["name"]
            and meta["apk"]["size"] == apk_bound["size"]
            and meta["apk"]["sha256"] == apk_bound["sha256"],
            "metadata/candidate APK descriptor mismatch")

    _verify_sha256sums(downloaded["SHA256SUMS.txt"], apk_bound["sha256"])

    # Independently inspect real downloaded APK bytes via apksigner + aapt
    inspect_apk(
        downloaded[APK_ASSET],
        expected_pin=expected_pin,
        expected_version_name=candidate["tag"],
        expected_version_code=candidate["versionCode"],
    )
    return downloaded, meta


def resolve_tag_commit_sha(api, tag):
    ref = api.get_tag_ref(tag)
    require(isinstance(ref, dict) and isinstance(ref.get("object"), dict),
            f"published tag ref missing: {tag}")
    obj = ref["object"]
    obj_type = obj.get("type")
    obj_sha = obj.get("sha")
    require(isinstance(obj_sha, str) and HEX40_RE.fullmatch(obj_sha.lower()) is not None,
            f"invalid tag ref object SHA for {tag}")
    if obj_type == "commit":
        return obj_sha.lower()
    if obj_type == "tag":
        tag_obj = api.get_tag_object(obj_sha)
        require(isinstance(tag_obj, dict) and isinstance(tag_obj.get("object"), dict)
                and tag_obj["object"].get("type") == "commit",
                f"annotated tag {tag} does not dereference to a commit")
        commit_sha = tag_obj["object"].get("sha")
        require(isinstance(commit_sha, str) and HEX40_RE.fullmatch(commit_sha.lower()) is not None,
                f"invalid annotated tag target commit SHA for {tag}")
        return commit_sha.lower()
    raise PrecheckError(f"unsupported tag ref object type: {obj_type}")


def verify_post_publish(
    api,
    *,
    candidate,
    candidate_digest,
    expected_pin,
    inspect_apk,
    expected_notes_bytes=None,
    verify_cms=verify_cms_detached,
):
    release_id = candidate["releaseId"]
    tag = candidate["tag"]
    try:
        by_id = api.get_release(release_id)
        by_tag = api.get_release_by_tag(tag)
        require(isinstance(by_id, dict) and isinstance(by_tag, dict),
                "post-publish release lookup returned invalid payload")
        require(by_id.get("id") == release_id and by_tag.get("id") == release_id,
                f"post-publish release ID mismatch between ID lookup ({by_id.get('id')}) "
                f"and tag lookup ({by_tag.get('id')})")
        _verify_release_payload_against_candidate(
            by_tag,
            candidate,
            candidate_digest=candidate_digest,
            expected_pin=expected_pin,
            download_asset=api.download_asset,
            inspect_apk=inspect_apk,
            expected_notes_bytes=expected_notes_bytes,
            verify_cms=verify_cms,
            expect_draft=False,
        )
        resolved_sha = resolve_tag_commit_sha(api, tag)
        require(resolved_sha == candidate["sourceCommit"],
                f"published tag {tag} points to {resolved_sha}, expected {candidate['sourceCommit']}")
    except Exception as exc:
        incident = {
            "status": "POST_PUBLISH_MISMATCH",
            "repository": candidate["repository"],
            "releaseId": release_id,
            "tag": tag,
            "candidateDigest": candidate_digest,
            "expectedSourceCommit": candidate["sourceCommit"],
            "reason": str(exc),
            "actionTaken": "halted_no_auto_mutation",
        }
        raise PostPublishIncidentError(
            f"Post-publish verification failed (incident recorded; no automatic delete/overwrite): {exc}",
            incident=incident,
        ) from exc

    return {
        "status": "VERIFIED",
        "releaseId": release_id,
        "tag": tag,
        "candidateDigest": candidate_digest,
        "resolvedTagCommit": candidate["sourceCommit"],
    }


def publish_approved_candidate(
    api,
    *,
    repository,
    tag,
    candidate_digest,
    approval_comment_id,
    approval_issue_number,
    approver_id,
    approver_login,
    expected_pin,
    is_main_ancestor,
    inspect_apk,
    read_notes_blob=None,
    verify_cms=verify_cms_detached,
    legacy_release_ids=None,
    required_checks=REQUIRED_CHECKS_DEFAULT,
):
    require(REPO_RE.fullmatch(repository) is not None, "invalid repository")
    require(STABLE_TAG_RE.fullmatch(tag) is not None, "publish is for stable vX.Y.Z tags only")
    require(SHA256_DIGEST_RE.fullmatch(candidate_digest) is not None,
            "invalid candidate_digest format")
    _require_pos_int(approval_comment_id, "approval_comment_id")
    _require_pos_int(approval_issue_number, "approval_issue_number")
    require(HEX64_ANY_RE.fullmatch(expected_pin) is not None, "invalid expected pin")

    # 1. Tag must not exist yet (even if pointing to the same commit).
    require(api.get_tag_ref(tag) is None, f"tag already exists before publish: {tag}")

    # 2. Fetch all releases (all pages including drafts) and locate unique draft candidate.
    pages = api.list_releases()
    all_releases = _flatten_pages(pages)
    matching = [r for r in all_releases if r.get("tag_name") == tag]
    require(len(matching) == 1,
            f"expected exactly 1 draft release for {tag}, found {len(matching)}")
    draft = matching[0]
    require(draft.get("draft") is True, f"release for {tag} is not a draft")
    release_id = _require_pos_int(draft.get("id"), "draft release id")

    cand_assets = [a for a in draft.get("assets", []) if a.get("name") == CANDIDATE_ASSET]
    require(len(cand_assets) == 1, "draft missing unique RELEASE_CANDIDATE.json asset")
    cand_asset = cand_assets[0]
    require(cand_asset.get("state") == "uploaded", "RELEASE_CANDIDATE.json is not uploaded")
    _require_pos_int(cand_asset.get("id"), "candidate asset id")
    cand_raw = bytes(api.download_asset(cand_asset["id"]))
    require(len(cand_raw) == cand_asset.get("size"), "candidate asset size mismatch")
    if "digest" in cand_asset and cand_asset["digest"] is not None:
        require(cand_asset["digest"] == sha256_digest(cand_raw),
                "candidate asset listing digest mismatch")

    candidate = validate_candidate_record(
        cand_raw,
        expected_digest=candidate_digest,
        expected_repo=repository,
        expected_tag=tag,
        expected_pin=expected_pin,
    )
    require(candidate["releaseId"] == release_id,
            "candidate record releaseId does not match draft ID")

    # 3. Verify owner approval comment on target Issue (including edit/retraction checks).
    def verify_current_approval():
        issue_comments = _flatten_pages(api.list_issue_comments(approval_issue_number))
        comment = api.get_issue_comment(approval_comment_id)
        return verify_approval_comment(
            comment,
            expected_repo=repository,
            expected_issue_number=approval_issue_number,
            expected_approver_id=approver_id,
            expected_approver_login=approver_login,
            expected_candidate_digest=candidate_digest,
            expected_tag=tag,
            subsequent_comments=issue_comments,
        )

    verify_current_approval()

    # 4. Verify sourceCommit & workflowCommit ancestry on current main and live Android CI.
    require(is_main_ancestor(candidate["sourceCommit"]) is True,
            f"sourceCommit {candidate['sourceCommit']} is not an ancestor of current main")
    require(is_main_ancestor(candidate["workflowCommit"]) is True,
            f"workflowCommit {candidate['workflowCommit']} is not an ancestor of current main")
    live_ci = verify_required_ci(
        api.list_check_runs(candidate["sourceCommit"]),
        candidate["sourceCommit"],
        required_checks=required_checks,
    )
    candidate_check_names = {c["name"] for c in candidate["ciEvidence"]["requiredChecks"]}
    require(set(required_checks).issubset(candidate_check_names),
            "candidate ciEvidence does not cover all required Android CI checks")

    # 5. Re-validate approved release notes from workflowCommit if reader is provided.
    expected_notes_bytes = None
    if read_notes_blob is not None:
        raw_notes_blob = read_notes_blob(candidate["workflowCommit"], tag)
        expected_notes_bytes = approved_prose(raw_notes_blob, tag, candidate["sourceCommit"])

    # 6-8. Re-fetch Draft by ID and re-verify body, exact assets, CMS signature, metadata, and real APK.
    fresh_draft = api.get_release(release_id)
    downloaded, _meta = _verify_release_payload_against_candidate(
        fresh_draft,
        candidate,
        candidate_digest=candidate_digest,
        expected_pin=expected_pin,
        download_asset=api.download_asset,
        inspect_apk=inspect_apk,
        expected_notes_bytes=expected_notes_bytes,
        verify_cms=verify_cms,
        expect_draft=True,
    )

    # 9. Re-verify versionCode history across all pages & drafts, excluding ONLY this verified candidate.
    apk_bound = next(a for a in candidate["assets"] if a["name"] == APK_ASSET)
    meta_bound = next(a for a in candidate["assets"] if a["name"] == METADATA_ASSET)
    sig_bound = next(a for a in candidate["assets"] if a["name"] == METADATA_SIG_ASSET)
    exclude_spec = {
        "releaseId": release_id,
        "tag": tag,
        "versionCode": candidate["versionCode"],
        "releaseNotesSha256": candidate["releaseNotesSha256"],
        "apkSha256": apk_bound["sha256"],
        "metadataSha256": meta_bound["sha256"],
        "signatureSha256": sig_bound["sha256"],
    }
    fresh_pages = api.list_releases()
    validate_history(
        fresh_pages,
        str(candidate["versionCode"]),
        expected_pin,
        api.download_asset,
        repository=repository,
        exclude_release=exclude_spec,
        legacy_release_ids=legacy_release_ids,
        verify_cms=verify_cms,
        target_tag=tag,
    )

    # 10. Recheck the tag and owner approval, then un-draft ONLY by numeric Release ID.
    require(api.get_tag_ref(tag) is None, f"tag appeared during pre-publish checks: {tag}")
    converged = False
    approval_info = verify_current_approval()
    try:
        api.publish_draft_release(release_id)
    except UncertainResponseError:
        # Never retry publish blindly; check whether the exact published state converged.
        verify_post_publish(
            api,
            candidate=candidate,
            candidate_digest=candidate_digest,
            expected_pin=expected_pin,
            inspect_apk=inspect_apk,
            expected_notes_bytes=expected_notes_bytes,
            verify_cms=verify_cms,
        )
        converged = True

    return {
        "releaseId": release_id,
        "tag": tag,
        "candidateDigest": candidate_digest,
        "candidate": candidate,
        "approval": approval_info,
        "liveCi": live_ci,
        "expectedNotesBytes": expected_notes_bytes,
        "convergedFromUncertainResponse": converged,
    }


class GhApiClient:
    """GitHub REST API client backed by the gh CLI."""

    def __init__(self, repository):
        require(REPO_RE.fullmatch(repository) is not None, "invalid repository")
        self.repository = repository

    def _run_gh(self, args, *, input_bytes=None, mutating=False):
        proc = subprocess.run(
            ["gh", *args],
            input=input_bytes,
            capture_output=True,
            check=False,
        )
        if proc.returncode != 0:
            stderr = proc.stderr.decode("utf-8", errors="replace").strip()
            if mutating and not any(code in stderr for code in ("HTTP 400", "HTTP 401", "HTTP 403", "HTTP 404", "HTTP 422")):
                raise UncertainResponseError(f"uncertain gh response: {stderr}")
            raise PrecheckError(f"gh command failed: {stderr}")
        return proc.stdout

    def list_releases(self):
        out = self._run_gh([
            "api", "--paginate", "--slurp",
            f"repos/{self.repository}/releases?per_page=100",
        ])
        return json.loads(out.decode("utf-8"))

    def get_release(self, release_id):
        _require_pos_int(release_id, "release_id")
        out = self._run_gh(["api", f"repos/{self.repository}/releases/{release_id}"])
        return json.loads(out.decode("utf-8"))

    def get_release_by_tag(self, tag):
        encoded = urllib.parse.quote(tag, safe="")
        out = self._run_gh(["api", f"repos/{self.repository}/releases/tags/{encoded}"])
        return json.loads(out.decode("utf-8"))

    def get_tag_ref(self, tag):
        encoded = urllib.parse.quote(tag, safe="")
        proc = subprocess.run(
            ["gh", "api", f"repos/{self.repository}/git/ref/tags/{encoded}"],
            capture_output=True,
            check=False,
        )
        if proc.returncode == 0:
            return json.loads(proc.stdout.decode("utf-8"))
        stderr = proc.stderr.decode("utf-8", errors="replace")
        if "HTTP 404" in stderr or "Not Found" in stderr:
            return None
        raise PrecheckError(f"failed to query tag ref {tag}: {stderr.strip()}")

    def get_tag_object(self, sha):
        require(HEX40_RE.fullmatch(sha.lower()) is not None, "invalid tag object SHA")
        out = self._run_gh(["api", f"repos/{self.repository}/git/tags/{sha.lower()}"])
        return json.loads(out.decode("utf-8"))

    def download_asset(self, asset_id):
        _require_pos_int(asset_id, "asset_id")
        return self._run_gh([
            "api", "--allow-escape-sequences",
            "-H", "Accept: application/octet-stream",
            f"repos/{self.repository}/releases/assets/{asset_id}",
        ])

    def create_draft_release(self, *, tag, title, target_commitish, body_text, prerelease=False):
        payload = json.dumps({
            "tag_name": tag,
            "target_commitish": target_commitish,
            "name": title,
            "body": body_text,
            "draft": True,
            "prerelease": prerelease,
        }).encode("utf-8")
        out = self._run_gh(
            ["api", "-X", "POST", f"repos/{self.repository}/releases", "--input", "-"],
            input_bytes=payload,
            mutating=True,
        )
        try:
            return json.loads(out.decode("utf-8"))
        except json.JSONDecodeError as exc:
            raise UncertainResponseError("invalid JSON from create_draft_release") from exc

    def upload_release_asset(self, release_id, asset_name, data_bytes):
        _require_pos_int(release_id, "release_id")
        encoded = urllib.parse.quote(asset_name, safe="")
        url = f"https://uploads.github.com/repos/{self.repository}/releases/{release_id}/assets?name={encoded}"
        with tempfile.TemporaryDirectory() as tmpdir:
            path = Path(tmpdir) / "asset.bin"
            path.write_bytes(bytes(data_bytes))
            out = self._run_gh(
                [
                    "api", "-X", "POST",
                    "-H", "Content-Type: application/octet-stream",
                    "--input", str(path),
                    url,
                ],
                mutating=True,
            )
        try:
            return json.loads(out.decode("utf-8"))
        except json.JSONDecodeError as exc:
            raise UncertainResponseError("invalid JSON from upload_release_asset") from exc

    def publish_draft_release(self, release_id):
        _require_pos_int(release_id, "release_id")
        payload = json.dumps({"draft": False}).encode("utf-8")
        out = self._run_gh(
            [
                "api", "-X", "PATCH",
                f"repos/{self.repository}/releases/{release_id}",
                "--input", "-",
            ],
            input_bytes=payload,
            mutating=True,
        )
        try:
            return json.loads(out.decode("utf-8"))
        except json.JSONDecodeError as exc:
            raise UncertainResponseError("invalid JSON from publish_draft_release") from exc

    def get_issue_comment(self, comment_id):
        _require_pos_int(comment_id, "comment_id")
        out = self._run_gh(["api", f"repos/{self.repository}/issues/comments/{comment_id}"])
        return json.loads(out.decode("utf-8"))

    def list_issue_comments(self, issue_number):
        _require_pos_int(issue_number, "issue_number")
        out = self._run_gh([
            "api", "--paginate", "--slurp",
            f"repos/{self.repository}/issues/{issue_number}/comments?per_page=100",
        ])
        return json.loads(out.decode("utf-8"))

    def list_check_runs(self, commit_sha):
        require(HEX40_RE.fullmatch(commit_sha.lower()) is not None, "invalid commit_sha")
        out = self._run_gh([
            "api", "--paginate", "--slurp",
            f"repos/{self.repository}/commits/{commit_sha.lower()}/check-runs?per_page=100",
        ])
        return json.loads(out.decode("utf-8"))


def _git_is_main_ancestor(commit_sha, *, repo_dir="."):
    if not HEX40_RE.fullmatch(commit_sha.lower()):
        return False
    check = subprocess.run(
        ["git", "merge-base", "--is-ancestor", commit_sha.lower(), "origin/main"],
        cwd=repo_dir,
        capture_output=True,
        check=False,
    )
    return check.returncode == 0


def _git_read_notes_blob(workflow_commit, tag, *, repo_dir="."):
    require(HEX40_RE.fullmatch(workflow_commit.lower()) is not None, "invalid workflow_commit")
    require(STABLE_TAG_RE.fullmatch(tag) is not None, "invalid stable tag")
    proc = subprocess.run(
        ["git", "show", f"{workflow_commit.lower()}:release-notes/{tag}.md"],
        cwd=repo_dir,
        capture_output=True,
        check=False,
    )
    require(proc.returncode == 0,
            f"failed to read release-notes/{tag}.md from workflow commit {workflow_commit}")
    return proc.stdout


def _format_candidate_summary(result):
    cand = result["candidate"]
    apk = next(a for a in cand["assets"] if a["name"] == APK_ASSET)
    checks = ", ".join(
        f"{c['name']} (run {c['checkRunId']}, {c['conclusion']})"
        for c in cand["ciEvidence"]["requiredChecks"]
    )
    return (
        f"## 正式リリース候補（承認待ち Draft）\n\n"
        f"- repository: `{cand['repository']}`\n"
        f"- Draft Release ID: `{cand['releaseId']}`\n"
        f"- tag: `{cand['tag']}`\n"
        f"- sourceCommit: `{cand['sourceCommit']}`\n"
        f"- workflowCommit: `{cand['workflowCommit']}`\n"
        f"- versionCode: `{cand['versionCode']}` / versionName: `{cand['versionName']}`\n"
        f"- APK SHA-256: `{apk['sha256']}` (asset ID `{apk['id']}`, {apk['size']} bytes)\n"
        f"- releaseNotesSha256: `{cand['releaseNotesSha256']}`\n"
        f"- CI evidence: {checks}\n"
        f"- **candidate_digest**: `{result['candidateDigest']}`\n\n"
        f"### 本人承認コメント形式（対象 Issue 上に編集なしで投稿）\n\n"
        f"```text\n"
        f"{APPROVAL_PHRASE}\n"
        f"tag: {cand['tag']}\n"
        f"candidate_digest: {result['candidateDigest']}\n"
        f"```\n"
    )


def main(argv=None):
    parser = argparse.ArgumentParser(description="Release precheck and publication helper")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_ci = sub.add_parser("verify-ci")
    p_ci.add_argument("--repository", required=True)
    p_ci.add_argument("--source-commit", required=True)
    p_ci.add_argument("--output", required=True)

    p_prep = sub.add_parser("prepare-draft")
    p_prep.add_argument("--repository", required=True)
    p_prep.add_argument("--tag", required=True)
    p_prep.add_argument("--source-commit", required=True)
    p_prep.add_argument("--workflow-commit", required=True)
    p_prep.add_argument("--ci-evidence-json", required=True)
    p_prep.add_argument("--signing-run-id", type=int, required=True)
    p_prep.add_argument("--signing-run-attempt", type=int, required=True)
    p_prep.add_argument("--version-code", type=int, required=True)
    p_prep.add_argument("--cert-sha256", required=True)
    p_prep.add_argument("--notes-file", required=True)
    p_prep.add_argument("--assets-dir", required=True)
    p_prep.add_argument("--candidate-output", required=True)
    p_prep.add_argument("--summary-output", default=None)

    p_recover = sub.add_parser("recover-draft")
    p_recover.add_argument("--repository", required=True)
    p_recover.add_argument("--tag", required=True)
    p_recover.add_argument("--source-commit", required=True)
    p_recover.add_argument("--expected-pin", required=True)
    p_recover.add_argument("--repo-dir", default=".")
    p_recover.add_argument("--github-output", required=True)
    p_recover.add_argument("--summary-output", required=True)

    p_pub = sub.add_parser("publish")
    p_pub.add_argument("--repository", required=True)
    p_pub.add_argument("--tag", required=True)
    p_pub.add_argument("--candidate-digest", required=True)
    p_pub.add_argument("--approval-comment-id", type=int, required=True)
    p_pub.add_argument("--approval-issue", type=int, required=True)
    p_pub.add_argument("--approver-id", type=int, default=DEFAULT_APPROVER_USER_ID)
    p_pub.add_argument("--approver-login", default=DEFAULT_APPROVER_LOGIN)
    p_pub.add_argument("--expected-pin", required=True)
    p_pub.add_argument("--repo-dir", default=".")
    p_pub.add_argument("--verified-candidate-out", required=True)
    p_pub.add_argument("--expected-notes-out", required=True)
    p_pub.add_argument("--incident-out", default=None)

    p_post = sub.add_parser("verify-published")
    p_post.add_argument("--repository", required=True)
    p_post.add_argument("--verified-candidate-json", required=True)
    p_post.add_argument("--candidate-digest", required=True)
    p_post.add_argument("--expected-pin", required=True)
    p_post.add_argument("--expected-notes-file", default=None)
    p_post.add_argument("--incident-out", required=True)
    p_post.add_argument("--summary-output", default=None)

    args = parser.parse_args(argv)
    try:
        if args.cmd == "verify-ci":
            api = GhApiClient(args.repository)
            evidence = verify_required_ci(api.list_check_runs(args.source_commit), args.source_commit)
            Path(args.output).write_bytes(canonical_json_bytes(evidence))
        elif args.cmd == "prepare-draft":
            api = GhApiClient(args.repository)
            ci_evidence = json.loads(Path(args.ci_evidence_json).read_text(encoding="utf-8"))
            notes_bytes = Path(args.notes_file).read_bytes()
            assets_dir = Path(args.assets_dir)
            local_assets = {name: (assets_dir / name).read_bytes() for name in ALLOWED_STABLE_ASSETS}
            result = prepare_draft_release(
                api,
                repository=args.repository,
                tag=args.tag,
                title=args.tag,
                prerelease=False,
                source_commit=args.source_commit,
                workflow_commit=args.workflow_commit,
                ci_evidence=ci_evidence,
                signing_run_id=args.signing_run_id,
                signing_run_attempt=args.signing_run_attempt,
                version_code=args.version_code,
                cert_sha256=args.cert_sha256,
                notes_bytes=notes_bytes,
                local_assets=local_assets,
            )
            Path(args.candidate_output).write_bytes(result["candidateBytes"])
            summary = _format_candidate_summary(result)
            if args.summary_output:
                with open(args.summary_output, "a", encoding="utf-8") as fh:
                    fh.write(summary)
            print(f"Prepared Draft Release ID={result['releaseId']} digest={result['candidateDigest']}")
        elif args.cmd == "recover-draft":
            result = recover_existing_draft(
                GhApiClient(args.repository), repository=args.repository, tag=args.tag,
                source_commit=args.source_commit, expected_pin=args.expected_pin,
                is_main_ancestor=lambda sha: _git_is_main_ancestor(sha, repo_dir=args.repo_dir),
                read_notes_blob=lambda wf_sha, t: _git_read_notes_blob(wf_sha, t, repo_dir=args.repo_dir),
            )
            if result is not None:
                with open(args.summary_output, "a", encoding="utf-8") as fh:
                    fh.write(_format_candidate_summary(result))
            with open(args.github_output, "a", encoding="utf-8") as fh:
                fh.write(f"recovered={'true' if result is not None else 'false'}\n")
        elif args.cmd == "publish":
            api = GhApiClient(args.repository)
            android_home = os.environ.get("ANDROID_HOME", "")

            def _inspect(apk_bytes, *, expected_pin, expected_version_name, expected_version_code):
                return inspect_apk_bytes(
                    apk_bytes,
                    android_home=android_home,
                    expected_pin=expected_pin,
                    expected_version_name=expected_version_name,
                    expected_version_code=expected_version_code,
                )

            result = publish_approved_candidate(
                api,
                repository=args.repository,
                tag=args.tag,
                candidate_digest=args.candidate_digest,
                approval_comment_id=args.approval_comment_id,
                approval_issue_number=args.approval_issue,
                approver_id=args.approver_id,
                approver_login=args.approver_login,
                expected_pin=args.expected_pin,
                is_main_ancestor=lambda sha: _git_is_main_ancestor(sha, repo_dir=args.repo_dir),
                inspect_apk=_inspect,
                legacy_release_ids=LEGACY_RELEASE_IDS,
                read_notes_blob=lambda wf_sha, t: _git_read_notes_blob(wf_sha, t, repo_dir=args.repo_dir),
            )
            Path(args.verified_candidate_out).write_bytes(canonical_json_bytes(result["candidate"]))
            if result["expectedNotesBytes"] is not None:
                Path(args.expected_notes_out).write_bytes(result["expectedNotesBytes"])
            print(f"Published Release ID={result['releaseId']} tag={result['tag']}")
        elif args.cmd == "verify-published":
            api = GhApiClient(args.repository)
            android_home = os.environ.get("ANDROID_HOME", "")
            candidate = json.loads(Path(args.verified_candidate_json).read_text(encoding="utf-8"))
            expected_notes = (
                Path(args.expected_notes_file).read_bytes()
                if args.expected_notes_file and Path(args.expected_notes_file).is_file()
                else None
            )

            def _inspect(apk_bytes, *, expected_pin, expected_version_name, expected_version_code):
                return inspect_apk_bytes(
                    apk_bytes,
                    android_home=android_home,
                    expected_pin=expected_pin,
                    expected_version_name=expected_version_name,
                    expected_version_code=expected_version_code,
                )

            verified = verify_post_publish(
                api,
                candidate=candidate,
                candidate_digest=args.candidate_digest,
                expected_pin=args.expected_pin,
                inspect_apk=_inspect,
                expected_notes_bytes=expected_notes,
            )
            if args.summary_output:
                with open(args.summary_output, "a", encoding="utf-8") as fh:
                    fh.write(
                        f"## 公開後照合: 一致\n\n"
                        f"- Release ID: `{verified['releaseId']}`\n"
                        f"- tag: `{verified['tag']}` -> `{verified['resolvedTagCommit']}`\n"
                        f"- candidate_digest: `{verified['candidateDigest']}`\n"
                    )
            print(f"Post-publish verification passed: Release ID={verified['releaseId']}")
    except PostPublishIncidentError as exc:
        if getattr(args, "incident_out", None):
            Path(args.incident_out).write_bytes(canonical_json_bytes(exc.incident))
        if getattr(args, "summary_output", None):
            with open(args.summary_output, "a", encoding="utf-8") as fh:
                fh.write(
                    f"## 公開後照合: 不一致（事故記録・自動変更なし）\n\n"
                    f"- Release ID: `{exc.incident['releaseId']}`\n"
                    f"- tag: `{exc.incident['tag']}`\n"
                    f"- reason: `{exc.incident['reason']}`\n"
                    f"- actionTaken: `{exc.incident['actionTaken']}`\n"
                )
        print(f"POST-PUBLISH INCIDENT: {exc}", file=sys.stderr)
        return 2
    except (PrecheckError, UncertainResponseError, ValueError, KeyError, TypeError,
            OSError, subprocess.CalledProcessError) as exc:
        print(f"Release precheck failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
