#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
"""Write the sample brand kit (CWBA-1501): plain colour PNG/ICO files, for tests and as a template.
Usage: make_sample_kit.py <folder> [Name]"""
import os
import struct
import sys
import zlib


def png(w, h, rgb):
    row = b"\x00" + bytes(rgb) * w
    raw = row * h

    def chunk(t, d):
        c = struct.pack(">I", len(d)) + t + d
        return c + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def ico(size, rgb):
    data = png(size, size, rgb)
    head = struct.pack("<HHH", 0, 1, 1)
    entry = struct.pack("<BBBBHHII", size % 256, size % 256, 0, 0, 1, 32, len(data), 22)
    return head + entry + data


def make(folder, name="Sample Co Integration"):
    os.makedirs(os.path.join(folder, "images"), exist_ok=True)
    with open(os.path.join(folder, "images", "splash.png"), "wb") as f:
        f.write(png(700, 500, (0, 90, 140)))
    with open(os.path.join(folder, "images", "app.ico"), "wb") as f:
        f.write(ico(32, (0, 90, 140)))
    with open(os.path.join(folder, "images", "app-small.ico"), "wb") as f:
        f.write(ico(16, (0, 90, 140)))
    with open(os.path.join(folder, "laf-overlay.properties"), "w", encoding="utf-8") as f:
        f.write("# SPDX-FileCopyrightText: 2026 CrossWalk Data\n"
                "# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary\n"
                "# Brand kit for the PDI client. Paths are relative to this file.\n"
                "splash_image=images/splash.png\n"
                "splash_icon=images/app.ico\n"
                "spoon_icon=images/app.ico\n"
                "spoon_image=images/app.ico\n"
                "spoon_image_low=images/app-small.ico\n"
                "# Product name in the window and splash titles.\n"
                "message.Spoon.Application.Name=%s\n"
                "message.SplashDialog.Title=%s\n" % (name, name))


if __name__ == "__main__":
    make(sys.argv[1], *(sys.argv[2:3]))
