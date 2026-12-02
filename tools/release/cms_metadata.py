"""Build, CMS-sign, and verify RELEASE_METADATA.json and RELEASE_METADATA.p7s.

Signed metadata binds a fixed-signer APK, its integer versionCode, source and
workflow commits, signing run identity, and exact UTF-8/LF release notes hash
using a detached DER CMS signature (SHA-256) produced by the pinned release key.
"""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

METADATA_SCHEMA_VERSION = 1
METADATA_ASSET = "RELEASE_METADATA.json"
METADATA_SIG_ASSET = "RELEASE_METADATA.p7s"
CANDIDATE_ASSET = "RELEASE_CANDIDATE.json"
APK_ASSET = "cinematic-camera-internal.apk"
APPLICATION_ID = "dev.cinematic.p0"
MAX_METADATA_SIZE = 65_536
MAX_SIGNATURE_SIZE = 65_536
MAX_VERSION_CODE = 2_100_000_000

REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
RELEASE_TAG_RE = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+(-(alpha|dev)\.[1-9][0-9]*)?$")
STABLE_TAG_RE = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+$")
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
HEX64_LOWER_RE = re.compile(r"^[0-9a-f]{64}$")
HEX64_UPPER_RE = re.compile(r"^[0-9A-F]{64}$")
HEX64_ANY_RE = re.compile(r"^[0-9a-fA-F]{64}$")

METADATA_KEYS = frozenset({
    "schemaVersion",
    "repository",
    "tag",
    "sourceCommit",
    "workflowCommit",
    "signingRunId",
    "signingRunAttempt",
    "applicationId",
    "versionName",
    "versionCode",
    "certSha256",
    "apk",
    "releaseNotesSha256",
})
APK_KEYS = frozenset({"name", "size", "sha256"})


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def sha256_digest(data):
    return "sha256:" + sha256_hex(data)


def _reject_duplicate_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def parse_strict_json(raw, *, max_size=MAX_METADATA_SIZE):
    require(isinstance(raw, (bytes, bytearray)), "JSON input must be bytes")
    raw_bytes = bytes(raw)
    require(0 < len(raw_bytes) <= max_size, "JSON payload empty or oversized")
    require(b"\r" not in raw_bytes and raw_bytes.endswith(b"\n"),
            "JSON payload must use LF line endings and end with LF")
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ValueError("JSON payload is not valid UTF-8") from exc
    try:
        parsed = json.loads(text, object_pairs_hook=_reject_duplicate_keys)
    except json.JSONDecodeError as exc:
        raise ValueError(f"invalid JSON payload: {exc}") from exc
    require(isinstance(parsed, dict), "JSON root must be an object")
    return parsed


def canonical_json_bytes(obj):
    text = json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    return text.encode("utf-8")


def _require_pos_int(value, name, *, max_value=None):
    require(type(value) is int and value > 0, f"{name} must be a positive integer")
    if max_value is not None:
        require(value <= max_value, f"{name} exceeds allowed maximum")
    return value


def validate_release_metadata_object(
    data,
    *,
    expected_repo=None,
    expected_tag=None,
    expected_pin=None,
):
    require(isinstance(data, dict), "metadata must be a JSON object")
    require(set(data.keys()) == METADATA_KEYS, "unexpected or missing metadata keys")
    require(type(data["schemaVersion"]) is int
            and data["schemaVersion"] == METADATA_SCHEMA_VERSION,
            "unsupported metadata schemaVersion")

    repo = data["repository"]
    require(isinstance(repo, str) and REPO_RE.fullmatch(repo) is not None,
            "invalid repository")
    if expected_repo is not None:
        require(repo == expected_repo, "metadata repository mismatch")

    tag = data["tag"]
    require(isinstance(tag, str) and RELEASE_TAG_RE.fullmatch(tag) is not None,
            "invalid metadata tag")
    if expected_tag is not None:
        require(tag == expected_tag, "metadata tag mismatch")

    source_commit = data["sourceCommit"]
    require(isinstance(source_commit, str) and HEX40_RE.fullmatch(source_commit) is not None,
            "invalid sourceCommit")
    workflow_commit = data["workflowCommit"]
    require(isinstance(workflow_commit, str) and HEX40_RE.fullmatch(workflow_commit) is not None,
            "invalid workflowCommit")

    _require_pos_int(data["signingRunId"], "signingRunId")
    _require_pos_int(data["signingRunAttempt"], "signingRunAttempt")

    require(data["applicationId"] == APPLICATION_ID, "unexpected applicationId")
    require(data["versionName"] == tag, "metadata versionName must match tag")
    _require_pos_int(data["versionCode"], "versionCode", max_value=MAX_VERSION_CODE)

    cert_sha256 = data["certSha256"]
    require(isinstance(cert_sha256, str) and HEX64_UPPER_RE.fullmatch(cert_sha256) is not None,
            "invalid certSha256")
    if expected_pin is not None:
        require(HEX64_ANY_RE.fullmatch(expected_pin) is not None, "invalid expected pin")
        require(cert_sha256 == expected_pin.upper(), "metadata certSha256 pin mismatch")

    apk = data["apk"]
    require(isinstance(apk, dict) and set(apk.keys()) == APK_KEYS,
            "invalid apk descriptor in metadata")
    require(apk["name"] == APK_ASSET, "unexpected APK name in metadata")
    _require_pos_int(apk["size"], "apk.size")
    require(isinstance(apk["sha256"], str) and HEX64_LOWER_RE.fullmatch(apk["sha256"]) is not None,
            "invalid apk.sha256")

    notes_sha256 = data["releaseNotesSha256"]
    require(isinstance(notes_sha256, str) and HEX64_LOWER_RE.fullmatch(notes_sha256) is not None,
            "invalid releaseNotesSha256")

    return data


def validate_release_metadata(
    raw,
    *,
    expected_repo=None,
    expected_tag=None,
    expected_pin=None,
):
    parsed = parse_strict_json(raw, max_size=MAX_METADATA_SIZE)
    return validate_release_metadata_object(
        parsed,
        expected_repo=expected_repo,
        expected_tag=expected_tag,
        expected_pin=expected_pin,
    )


def build_release_metadata(
    *,
    repository,
    tag,
    source_commit,
    workflow_commit,
    signing_run_id,
    signing_run_attempt,
    version_code,
    cert_sha256,
    apk_size,
    apk_sha256,
    release_notes_sha256,
    application_id=APPLICATION_ID,
    apk_name=APK_ASSET,
):
    payload = {
        "schemaVersion": METADATA_SCHEMA_VERSION,
        "repository": repository,
        "tag": tag,
        "sourceCommit": source_commit.lower(),
        "workflowCommit": workflow_commit.lower(),
        "signingRunId": signing_run_id,
        "signingRunAttempt": signing_run_attempt,
        "applicationId": application_id,
        "versionName": tag,
        "versionCode": version_code,
        "certSha256": cert_sha256.upper(),
        "apk": {
            "name": apk_name,
            "size": apk_size,
            "sha256": apk_sha256.lower(),
        },
        "releaseNotesSha256": release_notes_sha256.lower(),
    }
    raw = canonical_json_bytes(payload)
    validate_release_metadata(
        raw,
        expected_repo=repository,
        expected_tag=tag,
        expected_pin=cert_sha256,
    )
    return raw


def cert_pem_der_sha256(cert_pem_path):
    der = subprocess.check_output(
        ["openssl", "x509", "-in", str(cert_pem_path), "-outform", "DER"],
        stderr=subprocess.PIPE,
    )
    return hashlib.sha256(der).hexdigest().upper()


def sign_cms_detached(data_bytes, cert_pem_path, key_pem_path, *, expected_pin=None):
    require(isinstance(data_bytes, (bytes, bytearray)) and len(data_bytes) > 0,
            "cannot sign empty payload")
    actual_pin = cert_pem_der_sha256(cert_pem_path)
    if expected_pin is not None:
        require(HEX64_ANY_RE.fullmatch(expected_pin) is not None, "invalid expected pin")
        require(actual_pin == expected_pin.upper(),
                "signing certificate DER SHA-256 does not match pinned certificate")

    with tempfile.TemporaryDirectory() as tmpdir:
        os.chmod(tmpdir, 0o700)
        data_path = Path(tmpdir) / "payload.bin"
        sig_path = Path(tmpdir) / "payload.p7s"
        data_path.write_bytes(bytes(data_bytes))
        result = subprocess.run(
            [
                "openssl", "cms", "-sign",
                "-binary",
                "-in", str(data_path),
                "-signer", str(cert_pem_path),
                "-inkey", str(key_pem_path),
                "-md", "sha256",
                "-nosmimecap",
                "-outform", "DER",
                "-out", str(sig_path),
            ],
            capture_output=True,
            check=False,
        )
        if result.returncode != 0:
            detail = result.stderr.decode("utf-8", errors="replace").strip()
            raise ValueError(f"CMS signing failed: {detail}")
        return sig_path.read_bytes()


def _check_cms_structure(cmsout_text):
    require("contentType: pkcs7-signedData (1.2.840.113549.1.7.2)" in cmsout_text,
            "CMS contentType is not pkcs7-signedData")
    require("eContentType: pkcs7-data (1.2.840.113549.1.7.1)" in cmsout_text,
            "CMS eContentType is not pkcs7-data")
    require("eContent: <ABSENT>" in cmsout_text,
            "CMS signature must be detached (eContent absent)")

    lines = cmsout_text.splitlines()
    signer_infos_idx = None
    signer_infos_indent = 0
    for idx, line in enumerate(lines):
        if line.strip() == "signerInfos:":
            signer_infos_idx = idx
            signer_infos_indent = len(line) - len(line.lstrip(" "))
            break
    require(signer_infos_idx is not None, "CMS missing signerInfos")

    section_lines = []
    for line in lines[signer_infos_idx + 1:]:
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip(" "))
        if indent <= signer_infos_indent:
            break
        section_lines.append((indent, line.strip()))

    # Direct signerInfo entries sit at a uniform indent > signer_infos_indent and start with "version:".
    version_indents = [indent for indent, text in section_lines if text.startswith("version:")]
    require(bool(version_indents), "CMS signerInfos has no SignerInfo entry")
    min_version_indent = min(version_indents)
    signer_count = sum(1 for indent in version_indents if indent == min_version_indent)
    require(signer_count == 1, f"CMS must have exactly 1 SignerInfo (found {signer_count})")

    digest_algs = []
    for idx, (indent, text) in enumerate(section_lines):
        if text == "digestAlgorithm:":
            for next_indent, next_text in section_lines[idx + 1:]:
                if next_indent <= indent:
                    break
                if next_text.startswith("algorithm:"):
                    digest_algs.append(next_text)
                    break
    require(digest_algs == ["algorithm: sha256 (2.16.840.1.101.3.4.2.1)"],
            f"CMS SignerInfo digestAlgorithm must be sha256 (found {digest_algs!r})")


def verify_cms_detached(data_bytes, sig_der_bytes, expected_pin):
    require(isinstance(data_bytes, (bytes, bytearray)) and 0 < len(data_bytes) <= MAX_METADATA_SIZE,
            "invalid metadata bytes for CMS verification")
    require(isinstance(sig_der_bytes, (bytes, bytearray))
            and 0 < len(sig_der_bytes) <= MAX_SIGNATURE_SIZE,
            "invalid CMS signature bytes")
    require(isinstance(expected_pin, str) and HEX64_ANY_RE.fullmatch(expected_pin) is not None,
            "invalid expected certificate pin")
    expected_upper = expected_pin.upper()

    with tempfile.TemporaryDirectory() as tmpdir:
        os.chmod(tmpdir, 0o700)
        data_path = Path(tmpdir) / "payload.bin"
        sig_path = Path(tmpdir) / "payload.p7s"
        signers_path = Path(tmpdir) / "signers.pem"
        verified_out = Path(tmpdir) / "verified.bin"
        data_path.write_bytes(bytes(data_bytes))
        sig_path.write_bytes(bytes(sig_der_bytes))

        cmsout = subprocess.run(
            ["openssl", "cms", "-cmsout", "-print", "-inform", "DER", "-in", str(sig_path)],
            capture_output=True,
            check=False,
        )
        if cmsout.returncode != 0:
            raise ValueError("failed to parse DER CMS signature")
        _check_cms_structure(cmsout.stdout.decode("utf-8", errors="replace"))

        verify = subprocess.run(
            [
                "openssl", "cms", "-verify",
                "-inform", "DER",
                "-in", str(sig_path),
                "-content", str(data_path),
                "-binary",
                "-noverify",
                "-signer", str(signers_path),
                "-out", str(verified_out),
            ],
            capture_output=True,
            check=False,
        )
        if verify.returncode != 0:
            detail = verify.stderr.decode("utf-8", errors="replace").strip()
            raise ValueError(f"CMS signature verification failed: {detail}")

        require(verified_out.read_bytes() == bytes(data_bytes),
                "CMS verified output bytes differ from metadata payload")

        signers_pem = signers_path.read_bytes()
        begin_count = signers_pem.count(b"-----BEGIN CERTIFICATE-----")
        end_count = signers_pem.count(b"-----END CERTIFICATE-----")
        require(begin_count == 1 and end_count == 1,
                f"CMS must have exactly 1 signer certificate (found {begin_count})")

        actual_pin = cert_pem_der_sha256(signers_path)
        require(actual_pin == expected_upper,
                "CMS signer certificate DER SHA-256 does not match pinned certificate")
        return actual_pin


def main(argv=None):
    parser = argparse.ArgumentParser(description="Build, sign, and verify RELEASE_METADATA.json")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_build = sub.add_parser("build")
    p_build.add_argument("--repository", required=True)
    p_build.add_argument("--tag", required=True)
    p_build.add_argument("--source-commit", required=True)
    p_build.add_argument("--workflow-commit", required=True)
    p_build.add_argument("--signing-run-id", type=int, required=True)
    p_build.add_argument("--signing-run-attempt", type=int, required=True)
    p_build.add_argument("--version-code", type=int, required=True)
    p_build.add_argument("--cert-sha256", required=True)
    p_build.add_argument("--apk-path", required=True)
    p_build.add_argument("--notes-path", required=True)
    p_build.add_argument("--output", required=True)

    p_sign = sub.add_parser("sign")
    p_sign.add_argument("--input", required=True)
    p_sign.add_argument("--cert", required=True)
    p_sign.add_argument("--key", required=True)
    p_sign.add_argument("--expected-pin", required=True)
    p_sign.add_argument("--output", required=True)

    p_verify = sub.add_parser("verify")
    p_verify.add_argument("--metadata", required=True)
    p_verify.add_argument("--signature", required=True)
    p_verify.add_argument("--expected-pin", required=True)
    p_verify.add_argument("--repository", default=None)
    p_verify.add_argument("--tag", default=None)

    args = parser.parse_args(argv)
    try:
        if args.cmd == "build":
            apk_bytes = Path(args.apk_path).read_bytes()
            notes_bytes = Path(args.notes_path).read_bytes()
            raw = build_release_metadata(
                repository=args.repository,
                tag=args.tag,
                source_commit=args.source_commit,
                workflow_commit=args.workflow_commit,
                signing_run_id=args.signing_run_id,
                signing_run_attempt=args.signing_run_attempt,
                version_code=args.version_code,
                cert_sha256=args.cert_sha256,
                apk_size=len(apk_bytes),
                apk_sha256=sha256_hex(apk_bytes),
                release_notes_sha256=sha256_hex(notes_bytes),
            )
            Path(args.output).write_bytes(raw)
        elif args.cmd == "sign":
            raw = Path(args.input).read_bytes()
            sig = sign_cms_detached(raw, args.cert, args.key, expected_pin=args.expected_pin)
            Path(args.output).write_bytes(sig)
        elif args.cmd == "verify":
            raw = Path(args.metadata).read_bytes()
            sig = Path(args.signature).read_bytes()
            verify_cms_detached(raw, sig, args.expected_pin)
            validate_release_metadata(
                raw,
                expected_repo=args.repository,
                expected_tag=args.tag,
                expected_pin=args.expected_pin,
            )
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        print(f"Metadata operation failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
