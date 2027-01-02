#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
"""Check a PDI client brand kit (CWBA-1501). Usage: validate_kit.py <kit folder>

A kit is a folder with laf-overlay.properties and the images it names, relative to the file.
Exit code 0 = usable (warnings are printed), 1 = problems (printed one per line).
Standard library only.
"""
import os
import struct
import sys

IMAGE_KEYS = {
    "splash_image": "png",
    "splash_icon": "icon",
    "spoon_icon": "icon",
    "spoon_image": "icon",
    "spoon_image_low": "icon",
    "spoon_image_high": "png",
    "Logo_image": "image",
    "Logo_sml_image": "image",
    "Logo_lrg_image": "image",
    "Credits_image": "image",
    "CorpLogo_image": "image",
    "CorpSwirl_image": "image",
}
SPLASH_SIZE = (700, 500)
MAX_IMAGE = 512 * 1024
MAX_KIT = 5 * 1024 * 1024
MAX_FILES = 50
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


def read_properties(path):
    props = {}
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line[0] in "#!":
                continue
            for sep in ("=", ":"):
                if sep in line:
                    k, v = line.split(sep, 1)
                    props[k.strip()] = v.strip()
                    break
    return props


def png_size(data):
    if data[:8] != PNG_MAGIC or data[12:16] != b"IHDR":
        return None
    return struct.unpack(">II", data[16:24])


def check(kit):
    problems, warnings = [], []
    overlay = os.path.join(kit, "laf-overlay.properties")
    if not os.path.isfile(overlay):
        return ["laf-overlay.properties is missing"], warnings
    files = [os.path.join(d, f) for d, _, fs in os.walk(kit) for f in fs]
    if len(files) > MAX_FILES:
        problems.append("more than %d files in the kit" % MAX_FILES)
    if sum(os.path.getsize(f) for f in files) > MAX_KIT:
        problems.append("the kit is larger than 5 MB")
    root = os.path.realpath(kit)
    props = read_properties(overlay)
    if not props:
        warnings.append("the overlay has no entries: the default look is used")
    for key, value in props.items():
        if key.startswith("message."):
            if not value:
                problems.append("%s is empty" % key)
            continue
        if key not in IMAGE_KEYS:
            warnings.append("%s is not a kit setting and will still be read, but is not supported" % key)
            continue
        path = os.path.realpath(os.path.join(kit, value))
        if os.path.isabs(value) or ":" in value or not path.startswith(root + os.sep):
            problems.append("%s: the path must be inside the kit and relative (%s)" % (key, value))
            continue
        if not os.path.isfile(path):
            problems.append("%s: %s does not exist" % (key, value))
            continue
        if os.path.getsize(path) > MAX_IMAGE:
            problems.append("%s: %s is larger than 512 KB" % (key, value))
            continue
        with open(path, "rb") as f:
            data = f.read()
        ext = value.lower().rsplit(".", 1)[-1]
        if ext == "png":
            size = png_size(data)
            if size is None:
                problems.append("%s: %s is not a PNG file" % (key, value))
            elif key == "splash_image" and size != SPLASH_SIZE:
                problems.append("%s: the splash must be %dx%d, this is %dx%d" % ((key,) + SPLASH_SIZE + size))
        elif ext == "ico":
            if data[:4] != b"\x00\x00\x01\x00":
                problems.append("%s: %s is not an ICO file" % (key, value))
            if key == "splash_image":
                problems.append("%s: the splash must be a PNG" % key)
        elif ext in ("svg", "icns", "jpg", "jpeg", "gif"):
            if key == "splash_image":
                problems.append("%s: the splash must be a PNG" % key)
        else:
            problems.append("%s: %s is not a picture type the client reads" % (key, value))
    return problems, warnings


def main(argv):
    if len(argv) != 2:
        print(__doc__)
        return 2
    problems, warnings = check(argv[1])
    for w in warnings:
        print("warning:", w)
    for p in problems:
        print("problem:", p)
    print("kit OK" if not problems else "kit has %d problem(s)" % len(problems))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
