"""List tag presence without exporting images, paths or device identifiers."""
import argparse
import json
from pathlib import Path

from r9_pixel import parse_gain_maps, read_profile

NAMES = dict(cm1="ColorMatrix1", cm2="ColorMatrix2", fm1="ForwardMatrix1", fm2="ForwardMatrix2",
             neutral="AsShotNeutral", white_xy="AsShotWhiteXY", look_dims="ProfileLookTableDims",
             look="ProfileLookTableData", look_encoding="ProfileLookTableEncoding",
             baseline_exposure="BaselineExposure", illum1="CalibrationIlluminant1", illum2="CalibrationIlluminant2")


def inspect(path: Path) -> dict:
    tags, blobs = read_profile(path)
    result = {name: key in tags for key, name in NAMES.items()}
    result["OpcodeList2"] = bool(blobs)
    result["GainMap"] = any(parse_gain_maps(blob) for blob in blobs)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dng", type=Path)
    print(json.dumps(inspect(parser.parse_args().dng), indent=2))
