"""Check published and draft fixed-signer release history before signing or publishing.

New-format releases carry RELEASE_METADATA.json and its detached DER CMS
signature RELEASE_METADATA.p7s signed by the pinned fixed-signer key.
Pre-migration legacy releases without either signed metadata asset continue to
be verified via #479's RELEASE_METADATA.md asset and/or body marker checks.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

from cms_metadata import (
    CANDIDATE_ASSET,
    MAX_METADATA_SIZE,
    MAX_SIGNATURE_SIZE,
    METADATA_ASSET,
    METADATA_SIG_ASSET,
    sha256_digest,
    sha256_hex,
    validate_release_metadata,
    verify_cms_detached,
)

APK = "cinematic-camera-internal.apk"
ASSET = "RELEASE_METADATA.md"
PREFIX = "<!-- cinematic-internal-release:"
MARKER = re.compile(
    rf"^{re.escape(PREFIX)} versionCode=([1-9][0-9]{{0,9}}) "
    r"certSha256=([0-9a-fA-F]{64}) -->$", re.MULTILINE
)
MAX_CODE = 2_100_000_000

# Fixed pre-CMS inventory of cinematic-camera's published fixed-signer releases.
# RELEASE_METADATA.md is used by v0.1.0; the other entries use the body marker.
LEGACY_RELEASE_IDS = frozenset({
    433879875,  # v0.0.27-dev.1
    434539432,  # v0.0.28-dev.1
    434631607,  # v0.0.29-dev.1
    434857269,  # v0.0.30-dev.1
    435051127,  # v0.0.31-dev.1
    435113499,  # v0.0.32-dev.1
    435802324,  # v0.0.33-dev.1
    436818365,  # v0.0.34-dev.1
    437581422,  # v0.0.35-dev.1
    437643103,  # v0.0.36-dev.1
    438291993,  # v0.0.37-dev.1
    438616749,  # v0.0.38-dev.1
    438705819,  # v0.0.39-dev.1
    440218158,  # v0.0.40-dev.1
    442851899,  # v0.1.0-dev.1
    443666277,  # v0.1.0-dev.2
    444335440,  # v0.1.0-dev.3
    444801793,  # v0.1.0-dev.4
    445098680,  # v0.1.0-dev.5
    445353643,  # v0.1.0-dev.6
    445835267,  # v0.1.0-dev.7
    446549074,  # v0.1.0-dev.8
    447801154,  # v0.1.0-dev.9
    450684268,  # v0.1.0-dev.10
    450722390,  # v0.1.0
    452609228,  # v0.1.1
    454643767,  # v0.1.2
    455229285,  # v0.1.3
    460101245,  # v0.1.4
    463657568,  # v0.1.5
})


def require(ok, message):
    if not ok:
        raise ValueError(message)


def marker(content, pin, optional=False):
    count = content.count(PREFIX)
    if not count and optional:
        return None
    matches = MARKER.findall(content.replace("\r\n", "\n"))
    require(count == len(matches) == 1, "missing, invalid or duplicate metadata marker")
    code, cert = matches[0]
    require(cert.upper() == pin, "unexpected historical signer")
    require(int(code) <= MAX_CODE, "historical versionCode outside Android range")
    return int(code)


def _download_verified_asset(asset, download, *, max_size, label):
    require(type(asset["id"]) is int and asset["id"] > 0, f"invalid {label} asset ID")
    require(asset["state"] == "uploaded", f"{label} asset is not uploaded")
    require(type(asset["size"]) is int and 0 < asset["size"] <= max_size,
            f"invalid {label} asset size")
    content = download(asset["id"])
    require(isinstance(content, (bytes, bytearray)), f"unreadable {label} asset bytes")
    content_bytes = bytes(content)
    digest = sha256_digest(content_bytes)
    require(len(content_bytes) == asset["size"] and digest == asset["digest"],
            f"{label} asset bytes differ from GitHub listing")
    return content_bytes


def asset_metadata(release, asset, apk, pin, download):
    require(apk is not None, "metadata asset without fixed-signer APK")
    content_bytes = _download_verified_asset(
        asset, download, max_size=MAX_METADATA_SIZE, label="metadata"
    )
    content = content_bytes.decode("utf-8").replace("\r\n", "\n")
    code = marker(content, pin)
    version = re.findall(r"^- versionName: `([^`]+)`; versionCode: `([0-9]+)`$", content, re.M)
    require(version == [(release["tag_name"], str(code))], "metadata version/tag mismatch")
    hashes = re.findall(r"^([0-9a-f]{64})  cinematic-camera-internal\.apk$", content, re.M)
    require(len(hashes) == 1 and apk["state"] == "uploaded"
            and apk["digest"] == "sha256:" + hashes[0], "metadata/APK digest mismatch")
    return code


def signed_asset_metadata(
    release,
    meta_asset,
    sig_asset,
    apk,
    body,
    pin,
    download,
    *,
    repository=None,
    verify_cms=None,
):
    require(apk is not None, "signed metadata without fixed-signer APK")
    meta_bytes = _download_verified_asset(
        meta_asset, download, max_size=MAX_METADATA_SIZE, label="signed metadata"
    )
    sig_bytes = _download_verified_asset(
        sig_asset, download, max_size=MAX_SIGNATURE_SIZE, label="CMS signature"
    )
    verifier = verify_cms if verify_cms is not None else verify_cms_detached
    verified_pin = verifier(meta_bytes, sig_bytes, pin)
    require(isinstance(verified_pin, str) and verified_pin.upper() == pin,
            "CMS verifier signer pin mismatch")

    meta = validate_release_metadata(
        meta_bytes,
        expected_repo=repository,
        expected_tag=release["tag_name"],
        expected_pin=pin,
    )
    require(apk["state"] == "uploaded", "APK asset is not uploaded")
    require(apk["name"] == meta["apk"]["name"], "signed metadata APK name mismatch")
    if "size" in apk:
        require(apk["size"] == meta["apk"]["size"], "signed metadata APK size mismatch")
    require(apk["digest"] == "sha256:" + meta["apk"]["sha256"],
            "signed metadata/APK digest mismatch")

    body_sha256 = sha256_hex(body.encode("utf-8"))
    require(body_sha256 == meta["releaseNotesSha256"],
            "signed metadata/release body digest mismatch")
    return meta, meta_bytes, sig_bytes


def _verify_excluded_candidate(release, signed_meta, meta_bytes, sig_bytes, exclude_release):
    require(release.get("draft") is True, "excluded candidate must still be a draft")
    require(signed_meta is not None, "excluded candidate must carry verified signed metadata")
    require(release["tag_name"] == exclude_release["tag"], "excluded candidate tag mismatch")
    require(signed_meta["versionCode"] == exclude_release["versionCode"],
            "excluded candidate versionCode mismatch")
    require(signed_meta["releaseNotesSha256"] == exclude_release["releaseNotesSha256"],
            "excluded candidate notes digest mismatch")
    require(signed_meta["apk"]["sha256"] == exclude_release["apkSha256"],
            "excluded candidate APK digest mismatch")
    if "metadataSha256" in exclude_release:
        require(sha256_hex(meta_bytes) == exclude_release["metadataSha256"],
                "excluded candidate metadata digest mismatch")
    if "signatureSha256" in exclude_release:
        require(sha256_hex(sig_bytes) == exclude_release["signatureSha256"],
                "excluded candidate signature digest mismatch")


def validate_history(
    pages,
    candidate,
    pin,
    download,
    *,
    repository=None,
    exclude_release=None,
    legacy_release_ids=None,
    verify_cms=None,
    target_tag=None,
):
    require(isinstance(pages, list) and bool(pages), "missing release listing")
    require(isinstance(candidate, str) and re.fullmatch(r"[1-9][0-9]{0,9}", candidate)
            and int(candidate) <= MAX_CODE, "invalid candidate versionCode")
    require(re.fullmatch(r"[0-9a-fA-F]{64}", pin), "invalid signer pin")
    pin = pin.upper()
    excluded_id = None
    if exclude_release is not None:
        require(isinstance(exclude_release, dict)
                and type(exclude_release.get("releaseId")) is int
                and exclude_release["releaseId"] > 0,
                "invalid exclude_release specification")
        excluded_id = exclude_release["releaseId"]
    legacy_set = set(legacy_release_ids) if legacy_release_ids is not None else None

    codes, release_ids = set(), set()
    excluded_seen = False
    for page in pages:
        require(isinstance(page, list), "invalid release listing page")
        for release in page:
            release_id = release["id"]
            require(type(release_id) is int and release_id > 0 and release_id not in release_ids,
                    "invalid or duplicate release ID")
            release_ids.add(release_id)
            body = release["body"] if release["body"] is not None else ""
            assets = release["assets"]
            require(isinstance(assets, list), "invalid release asset listing")

            if target_tag is not None and release.get("tag_name") == target_tag:
                if excluded_id is None or release_id != excluded_id:
                    raise ValueError(
                        f"Release ID {release_id}: duplicate release/draft exists for tag {target_tag}"
                    )

            apks = [a for a in assets if a["name"] == APK]
            legacy_meta = [a for a in assets if a["name"] == ASSET]
            signed_meta_assets = [a for a in assets if a["name"] == METADATA_ASSET]
            signed_sig_assets = [a for a in assets if a["name"] == METADATA_SIG_ASSET]
            candidate_assets = [a for a in assets if a["name"] == CANDIDATE_ASSET]

            is_known_legacy = legacy_set is not None and release_id in legacy_set
            is_excluded = excluded_id is not None and release_id == excluded_id
            if not (
                apks
                or legacy_meta
                or signed_meta_assets
                or signed_sig_assets
                or candidate_assets
                or PREFIX in body
                or is_known_legacy
                or is_excluded
            ):
                continue

            try:
                require(
                    len(apks) <= 1
                    and len(legacy_meta) <= 1
                    and len(signed_meta_assets) <= 1
                    and len(signed_sig_assets) <= 1
                    and len(candidate_assets) <= 1,
                    "duplicate release asset",
                )
                has_json = bool(signed_meta_assets)
                has_p7s = bool(signed_sig_assets)
                require(has_json == has_p7s, "incomplete signed metadata pair")

                signed_meta = None
                meta_bytes = None
                sig_bytes = None
                if has_json and has_p7s:
                    signed_meta, meta_bytes, sig_bytes = signed_asset_metadata(
                        release,
                        signed_meta_assets[0],
                        signed_sig_assets[0],
                        apks[0] if apks else None,
                        body,
                        pin,
                        download,
                        repository=repository,
                        verify_cms=verify_cms,
                    )
                    code = signed_meta["versionCode"]
                    body_code = marker(body, pin, optional=True)
                    legacy_code = (
                        asset_metadata(
                            release,
                            legacy_meta[0],
                            apks[0] if apks else None,
                            pin,
                            download,
                        )
                        if legacy_meta
                        else None
                    )
                    require(body_code is None or body_code == code,
                            "signed metadata/body marker versionCode mismatch")
                    require(legacy_code is None or legacy_code == code,
                            "signed metadata/legacy asset versionCode mismatch")
                else:
                    require(not candidate_assets,
                            "candidate record present without signed metadata pair")
                    if legacy_set is not None:
                        require(release_id in legacy_set,
                                "unsigned legacy metadata not permitted for this release")
                    body_code = marker(body, pin, optional=bool(legacy_meta))
                    asset_code = (
                        asset_metadata(
                            release,
                            legacy_meta[0],
                            apks[0] if apks else None,
                            pin,
                            download,
                        )
                        if legacy_meta
                        else None
                    )
                    require(body_code is None or asset_code is None or body_code == asset_code,
                            "body/asset versionCode mismatch")
                    code = asset_code if asset_code is not None else body_code

                if is_excluded:
                    _verify_excluded_candidate(
                        release, signed_meta, meta_bytes, sig_bytes, exclude_release
                    )
                    excluded_seen = True
                    continue

                require(code not in codes, "duplicate historical versionCode")
                codes.add(code)
            except (ValueError, KeyError, TypeError) as exc:
                raise ValueError(f"Release ID {release_id}: {exc}") from exc

    if excluded_id is not None:
        require(excluded_seen, f"excluded candidate Release ID {excluded_id} not found in listing")
    require(int(candidate) > max(codes, default=0),
            "candidate versionCode must exceed all historical releases; start a new run")


def main(argv=None):
    parser = argparse.ArgumentParser(description="Validate internal release versionCode history")
    parser.add_argument("releases_json", help="Path to slurped GitHub releases JSON")
    parser.add_argument("--exclude-release-json", default=None,
                        help="JSON file describing the approved candidate release to exclude")
    parser.add_argument("--target-tag", default=None,
                        help="Tag name being prepared/published (reject duplicate drafts/releases)")
    args = parser.parse_args(argv)

    repo = os.environ["GITHUB_REPOSITORY"]

    def download(asset_id):
        # Construct the authenticated endpoint from local repo + validated numeric ID.
        return subprocess.check_output([
            "gh", "api", "--allow-escape-sequences",
            "-H", "Accept: application/octet-stream",
            f"repos/{repo}/releases/assets/{asset_id}",
        ])

    try:
        exclude_release = None
        if args.exclude_release_json:
            exclude_release = json.loads(Path(args.exclude_release_json).read_text(encoding="utf-8"))
        with open(args.releases_json, encoding="utf-8") as file:
            validate_history(
                json.load(file),
                os.environ["RELEASE_VERSION_CODE"],
                os.environ["EXPECTED_CERT_SHA256"],
                download,
                repository=repo,
                exclude_release=exclude_release,
                legacy_release_ids=LEGACY_RELEASE_IDS,
                target_tag=args.target_tag,
            )
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as exc:
        print(f"Internal release version check failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
