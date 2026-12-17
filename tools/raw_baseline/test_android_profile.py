"""Regression checks against the committed synthetic PC oracle."""
import json
from pathlib import Path
import struct
import tempfile
import unittest

import numpy as np

import export_android_profile as export
from inspect_dng_profile import inspect
import r9_pixel as px


class ProfileTests(unittest.TestCase):
    def test_reference(self):
        frozen = json.loads(export.OUTPUT.read_text(encoding="utf-8"))
        actual = export.vectors()
        self.assertEqual(frozen["version"], actual["version"])
        self.assertEqual(frozen["atol"], export.ATOL)
        for case, reference in zip(actual["cases"], frozen["cases"], strict=True):
            result, expected = case.pop("expected"), reference.pop("expected")
            self.assertEqual(case, reference)
            self.assertEqual(result["cfa"], expected["cfa"])
            for key in ("weight", "neutral", "rgb"):
                np.testing.assert_allclose(result[key], expected[key], atol=export.ATOL, rtol=0)

    def test_required_tags(self):
        basic, full = export.vectors()["cases"]
        for key in basic["tags"]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                px.validate_profile({k: v for k, v in basic["tags"].items() if k != key}, [])
        with self.assertRaises(ValueError):
            px.validate_profile(dict(full["tags"], neutral=[1]*3), [])
        for key in ("look", "look_dims"):
            with self.assertRaises(ValueError):
                px.validate_profile({k: v for k, v in full["tags"].items() if k != key}, [])

    def test_distinct_calibration_illuminants(self):
        tags = export.vectors()["cases"][0]["tags"]
        px.validate_profile(tags, [])
        with self.assertRaisesRegex(ValueError, "distinct color temperatures"):
            px.validate_profile(dict(tags, illum2=tags["illum1"]), [])

    def test_optional_corrections(self):
        tags = export.vectors()["cases"][0]["tags"]
        for option in ("require_gain", "require_look"):
            with self.assertRaises(ValueError):
                px.validate_profile(tags, [], **{option: True})
        with self.assertRaises(ValueError):
            px.validate_profile(tags, [export.gain_blob()[:-1]])
        with self.assertRaises(ValueError):
            px.validate_profile(dict(tags, look_encoding=[1]), [])

    def test_tiff_inventory(self):
        # IFD0 with CFA, CalibrationIlluminant1 and optional OpcodeList2.
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "synthetic.dng"
            for blob in (b"", struct.pack(">I", 0), export.gain_blob()):
                data = struct.pack("<2sHIH", b"II", 42, 8, 2 + bool(blob))
                data += struct.pack("<HHII", 262, 3, 1, 32803)
                data += struct.pack("<HHII", 50778, 3, 1, 17)
                if blob:
                    data += struct.pack("<HHII", 51009, 7, len(blob), 50 if len(blob) > 4 else 0)
                path.write_bytes(data + bytes(4) + blob)
                inventory = inspect(path)
                self.assertTrue(inventory["CalibrationIlluminant1"])
                self.assertFalse(inventory["ForwardMatrix1"])
                self.assertEqual(inventory["OpcodeList2"], bool(blob))
                self.assertEqual(inventory["GainMap"], len(blob) > 4)
