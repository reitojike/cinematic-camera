"""Synthetic PC reference vectors. CFA and post-demosaic RGB are separate probes."""
import json
from pathlib import Path
import struct

import numpy as np

import r9_pixel as px

OUTPUT = Path(__file__).with_name("android_profile_v1.json")
ATOL = 2e-6  # Pass/fail absolute threshold for PC float results, rtol=0. CFA integers are exact.


def gain_blob():
    body = struct.pack(">10I4dI4f", 0, 0, 2, 2, 0, 1, 1, 1, 2, 2, .5, .5, 0., 0., 1, 1., 2., 1.5, .5)
    return struct.pack(">5I", 1, 9, 0x01030000, 0, len(body)) + body


def vectors():
    common = dict(cm1=np.eye(3).flatten().tolist(), cm2=np.diag([.9, 1., 1.1]).flatten().tolist(),
                  fm1=[.7, .2, .0642, .2, .75, .05, .01, .1, .7151],
                  fm2=[.6, .3, .0642, .3, .65, .05, .02, .2, .6051], illum1=[17], illum2=[21])
    cases = []
    for full in (False, True):
        tags = dict(common, baseline_exposure=[.5 if full else 0.])
        if full:
            tags.update(white_xy=[.36, .37], look_dims=[1, 2, 2], look_encoding=[1],
                        look=[0., 1., 1., 5., .9, 1., 0., 1., 1., -4., 1.1, .8])
        else:
            tags.update(neutral=[.9, 1., .8])
        blobs = [gain_blob()] if full else []
        maps = px.validate_profile(tags, blobs)
        cfa = np.full((2, 2), 120, dtype=np.uint16)
        px.apply_gain_maps(cfa, maps, 20, 1023)
        neutral, weight = px.neutral_from_white_xy(tags)
        camera = [[[.25, .1, .05], [.12, .2, .35]]]
        rgb = px.camera_to_srgb(np.array(camera), tags, weight)
        cases.append(dict(tags=tags, opcode_hex=[b.hex() for b in blobs], camera=camera,
                          cfa_input=[[120]*2]*2, black=20, white=1023,
                          expected=dict(cfa=cfa.tolist(), neutral=neutral.tolist(), weight=weight, rgb=rgb.tolist())))
    return dict(version=1, atol=ATOL, cases=cases)


if __name__ == "__main__":
    OUTPUT.write_text(json.dumps(vectors(), indent=2, allow_nan=False) + "\n", encoding="utf-8")
