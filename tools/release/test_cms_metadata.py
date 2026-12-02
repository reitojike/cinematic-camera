import hashlib
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from cms_metadata import (
    APK_ASSET,
    APPLICATION_ID,
    build_release_metadata,
    cert_pem_der_sha256,
    sha256_hex,
    sign_cms_detached,
    validate_release_metadata,
    verify_cms_detached,
)


def _generate_disposable_cert(tmpdir, cn="Synthetic Release Key", bits=2048):
    key_path = Path(tmpdir) / f"{cn.replace(' ', '_')}_key.pem"
    cert_path = Path(tmpdir) / f"{cn.replace(' ', '_')}_cert.pem"
    subprocess.run(
        [
            "openssl", "req", "-x509",
            "-newkey", f"rsa:{bits}",
            "-noenc",
            "-keyout", str(key_path),
            "-out", str(cert_path),
            "-days", "30",
            "-subj", f"/CN={cn}",
        ],
        check=True,
        capture_output=True,
    )
    pin = cert_pem_der_sha256(cert_path)
    return cert_path, key_path, pin


class CmsMetadataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmpdir = tempfile.TemporaryDirectory()
        cls.cert1, cls.key1, cls.pin1 = _generate_disposable_cert(
            cls._tmpdir.name, "Synthetic Key 1", bits=3072
        )
        cls.cert2, cls.key2, cls.pin2 = _generate_disposable_cert(
            cls._tmpdir.name, "Synthetic Key 2", bits=2048
        )

    @classmethod
    def tearDownClass(cls):
        cls._tmpdir.cleanup()

    def _sample_metadata(self, **overrides):
        params = dict(
            repository="reitojike/cinematic-camera",
            tag="v0.1.2",
            source_commit="1" * 40,
            workflow_commit="2" * 40,
            signing_run_id=1001,
            signing_run_attempt=1,
            version_code=42,
            cert_sha256=self.pin1,
            apk_size=12345,
            apk_sha256="a" * 64,
            release_notes_sha256="b" * 64,
        )
        params.update(overrides)
        return build_release_metadata(**params)

    def test_pkcs12_extract_sign_and_verify_roundtrip(self):
        with tempfile.TemporaryDirectory() as td:
            p12 = Path(td) / "synthetic.p12"
            ext_key = Path(td) / "ext_key.pem"
            ext_cert = Path(td) / "ext_cert.pem"
            env = dict(os.environ, SYNTH_PASS="synthetic-only-pass")
            subprocess.run(
                [
                    "openssl", "pkcs12", "-export",
                    "-inkey", str(self.key1),
                    "-in", str(self.cert1),
                    "-out", str(p12),
                    "-name", "cinematic-internal",
                    "-passout", "env:SYNTH_PASS",
                ],
                check=True,
                env=env,
                capture_output=True,
            )
            subprocess.run(
                [
                    "openssl", "pkcs12", "-in", str(p12),
                    "-nocerts", "-noenc",
                    "-passin", "env:SYNTH_PASS",
                    "-out", str(ext_key),
                ],
                check=True,
                env=env,
                capture_output=True,
            )
            subprocess.run(
                [
                    "openssl", "pkcs12", "-in", str(p12),
                    "-nokeys", "-clcerts",
                    "-passin", "env:SYNTH_PASS",
                    "-out", str(ext_cert),
                ],
                check=True,
                env=env,
                capture_output=True,
            )
            raw = self._sample_metadata()
            sig = sign_cms_detached(raw, ext_cert, ext_key, expected_pin=self.pin1)
            verified_pin = verify_cms_detached(raw, sig, self.pin1.lower())
            self.assertEqual(verified_pin, self.pin1)

    def test_rejects_tampered_bytes_wrong_pin_multi_signer_and_embedded(self):
        raw = self._sample_metadata()
        sig = sign_cms_detached(raw, self.cert1, self.key1, expected_pin=self.pin1)

        # Single byte or CRLF tampering must fail.
        with self.assertRaises(ValueError):
            verify_cms_detached(raw.replace(b"\n", b"\r\n"), sig, self.pin1)
        with self.assertRaises(ValueError):
            verify_cms_detached(raw.replace(b"42", b"43"), sig, self.pin1)

        # Wrong pin must fail even though CMS itself is self-consistent.
        with self.assertRaises(ValueError):
            verify_cms_detached(raw, sig, self.pin2)

        # Multi-signer CMS must fail.
        with tempfile.TemporaryDirectory() as td:
            data_path = Path(td) / "meta.json"
            sig1_path = Path(td) / "s1.p7s"
            sig2_path = Path(td) / "s2.p7s"
            embedded_path = Path(td) / "emb.p7s"
            data_path.write_bytes(raw)
            sig1_path.write_bytes(sig)
            subprocess.run(
                [
                    "openssl", "cms", "-resign", "-binary",
                    "-inform", "DER", "-in", str(sig1_path),
                    "-content", str(data_path),
                    "-signer", str(self.cert2), "-inkey", str(self.key2),
                    "-md", "sha256", "-nosmimecap",
                    "-outform", "DER", "-out", str(sig2_path),
                ],
                check=True,
                capture_output=True,
            )
            with self.assertRaisesRegex(ValueError, "exactly 1"):
                verify_cms_detached(raw, sig2_path.read_bytes(), self.pin1)

            # Embedded (non-detached) CMS must fail.
            subprocess.run(
                [
                    "openssl", "cms", "-sign", "-binary", "-nodetach",
                    "-in", str(data_path),
                    "-signer", str(self.cert1), "-inkey", str(self.key1),
                    "-md", "sha256", "-nosmimecap",
                    "-outform", "DER", "-out", str(embedded_path),
                ],
                check=True,
                capture_output=True,
            )
            with self.assertRaisesRegex(ValueError, "detached"):
                verify_cms_detached(raw, embedded_path.read_bytes(), self.pin1)

    def test_metadata_schema_validation_rejects_bad_payloads(self):
        raw = self._sample_metadata()
        parsed = validate_release_metadata(
            raw,
            expected_repo="reitojike/cinematic-camera",
            expected_tag="v0.1.2",
            expected_pin=self.pin1,
        )
        self.assertEqual(parsed["applicationId"], APPLICATION_ID)
        self.assertEqual(parsed["apk"]["name"], APK_ASSET)

        # Duplicate keys
        dup = raw[:-2] + b', "versionCode": 42}\n'
        with self.assertRaisesRegex(ValueError, "duplicate"):
            validate_release_metadata(dup)

        # Unknown extra key
        extra = raw[:-2] + b', "extra": true}\n'
        with self.assertRaises(ValueError):
            validate_release_metadata(extra)

        # Missing trailing LF / CRLF
        with self.assertRaises(ValueError):
            validate_release_metadata(raw.rstrip(b"\n"))
        with self.assertRaises(ValueError):
            validate_release_metadata(raw.replace(b"\n", b"\r\n"))

        # Bool versionCode, zero versionCode, wrong schemaVersion
        for bad_raw in (
            raw.replace(b'"versionCode": 42', b'"versionCode": true'),
            raw.replace(b'"versionCode": 42', b'"versionCode": 0'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 2'),
            raw.replace(b'"versionName": "v0.1.2"', b'"versionName": "v0.1.3"'),
            raw.replace(b'"applicationId": "dev.cinematic.p0"', b'"applicationId": "dev.other.app"'),
        ):
            with self.subTest(bad_raw=bad_raw[:80]), self.assertRaises(ValueError):
                validate_release_metadata(bad_raw)

    def test_compose_notes_prose_only_cli(self):
        commit = "c" * 40
        prose = "# Cinematic Camera v0.1.2\n\n正式版ノート本文です。\n".encode("utf-8")
        raw = f"<!-- cinematic-notes-source: {commit} -->\n".encode("utf-8") + prose
        script = Path(__file__).resolve().parent / "compose_stable_release_notes.py"
        proc = subprocess.run(
            [sys.executable, str(script), "--prose-only", "v0.1.2", commit],
            input=raw,
            capture_output=True,
            check=True,
        )
        self.assertEqual(proc.stdout, prose)
        self.assertNotIn(b"cinematic-internal-release", proc.stdout)
        self.assertEqual(sha256_hex(proc.stdout), hashlib.sha256(prose).hexdigest())

    def test_cms_metadata_cli_build_sign_verify_roundtrip(self):
        script = Path(__file__).resolve().parent / "cms_metadata.py"
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            apk = td_path / APK_ASSET
            notes = td_path / "RELEASE_NOTES.md"
            meta = td_path / "RELEASE_METADATA.json"
            sig = td_path / "RELEASE_METADATA.p7s"
            apk.write_bytes(b"SYNTHETIC-APK-CLI-TEST")
            notes.write_bytes(b"# Cinematic Camera v0.1.2\n\nBody.\n")
            subprocess.run(
                [
                    sys.executable, str(script), "build",
                    "--repository", "reitojike/cinematic-camera",
                    "--tag", "v0.1.2",
                    "--source-commit", "1" * 40,
                    "--workflow-commit", "2" * 40,
                    "--signing-run-id", "1001",
                    "--signing-run-attempt", "1",
                    "--version-code", "42",
                    "--cert-sha256", self.pin1,
                    "--apk-path", str(apk),
                    "--notes-path", str(notes),
                    "--output", str(meta),
                ],
                check=True,
                capture_output=True,
            )
            subprocess.run(
                [
                    sys.executable, str(script), "sign",
                    "--input", str(meta),
                    "--cert", str(self.cert1),
                    "--key", str(self.key1),
                    "--expected-pin", self.pin1,
                    "--output", str(sig),
                ],
                check=True,
                capture_output=True,
            )
            subprocess.run(
                [
                    sys.executable, str(script), "verify",
                    "--metadata", str(meta),
                    "--signature", str(sig),
                    "--expected-pin", self.pin1,
                    "--repository", "reitojike/cinematic-camera",
                    "--tag", "v0.1.2",
                ],
                check=True,
                capture_output=True,
            )
            bad = subprocess.run(
                [
                    sys.executable, str(script), "verify",
                    "--metadata", str(meta),
                    "--signature", str(sig),
                    "--expected-pin", self.pin2,
                ],
                capture_output=True,
                check=False,
            )
            self.assertNotEqual(bad.returncode, 0)


if __name__ == "__main__":
    unittest.main()
