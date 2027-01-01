"""Writes the Stage 5C1 share copy fixture for ShareCopyTest.

Reads share_base.jpg (4000x3000, flat synthetic shapes with a 400x400 red
square at the top left of the stored pixels, made with .NET System.Drawing;
the command is in tests/fixtures/exif/README.md) and base.jpg (the 64x32
thumbnail source) from the directory given as the argument, and writes
share_4000x3000.jpg beside them: the same JPEG with a hand-built APP1 Exif
segment after SOI carrying Make, Model, Orientation 6, DateTime, a GPS IFD
with a made-up position, and an IFD1 with base.jpg as the thumbnail. The copy
the app makes must carry none of it. Synthetic data; nothing here is a secret.
"""
import struct
import sys
from pathlib import Path

ASCII, SHORT, LONG, RATIONAL = 2, 3, 4, 5


def ifd(entries, next_ifd, data_start):
    """entries: list of (tag, type, count, value bytes). Values longer than 4
    bytes go after the IFD; data_start is the TIFF offset of that area."""
    out = struct.pack("<H", len(entries))
    extra = b""
    for tag, typ, count, value in entries:
        if len(value) <= 4:
            out += struct.pack("<HHI", tag, typ, count) + value.ljust(4, b"\x00")
        else:
            out += struct.pack("<HHII", tag, typ, count, data_start + len(extra))
            extra += value
            if len(extra) % 2:
                extra += b"\x00"
    out += struct.pack("<I", next_ifd)
    return out, extra


def rational(n, d=1):
    return struct.pack("<II", n, d)


def exif_segment(thumb: bytes) -> bytes:
    header = b"II" + struct.pack("<HI", 42, 8)
    # IFD0: Make, Model, Orientation, DateTime, GPS IFD pointer (filled below).
    ifd0_entries = [
        (0x010F, ASCII, 0, b"PV Synthetic\x00"),
        (0x0110, ASCII, 0, b"Fixture Camera 5C1\x00"),
        (0x0112, SHORT, 1, struct.pack("<H", 6)),
        (0x0132, ASCII, 0, b"2026:01:01 12:00:00\x00"),
        (0x8825, LONG, 1, struct.pack("<I", 0)),
    ]
    ifd0_entries = [(t, ty, len(v) if ty == ASCII else c, v) for t, ty, c, v in ifd0_entries]
    ifd0_len = 2 + 12 * len(ifd0_entries) + 4
    ifd0_data_start = 8 + ifd0_len
    ifd0, ifd0_extra = ifd(ifd0_entries, 0, ifd0_data_start)
    gps_start = ifd0_data_start + len(ifd0_extra)
    gps_entries = [
        (0x0000, 1, 4, b"\x02\x03\x00\x00"),
        (0x0001, ASCII, 2, b"N\x00"),
        (0x0002, RATIONAL, 3, rational(51) + rational(30) + rational(0)),
        (0x0003, ASCII, 2, b"W\x00"),
        (0x0004, RATIONAL, 3, rational(0) + rational(7) + rational(0)),
    ]
    gps_len = 2 + 12 * len(gps_entries) + 4
    gps, gps_extra = ifd(gps_entries, 0, gps_start + gps_len)
    ifd1_start = gps_start + gps_len + len(gps_extra)
    ifd1_entries = [
        (0x0103, SHORT, 1, struct.pack("<H", 6)),
        (0x0201, LONG, 1, struct.pack("<I", 0)),
        (0x0202, LONG, 1, struct.pack("<I", len(thumb))),
    ]
    ifd1_len = 2 + 12 * len(ifd1_entries) + 4
    thumb_start = ifd1_start + ifd1_len
    ifd1_entries[1] = (0x0201, LONG, 1, struct.pack("<I", thumb_start))
    ifd1, _ = ifd(ifd1_entries, 0, thumb_start)
    # Patch the GPS pointer and the IFD1 link in IFD0.
    ifd0, ifd0_extra = ifd([e if e[0] != 0x8825 else (0x8825, LONG, 1, struct.pack("<I", gps_start)) for e in ifd0_entries], ifd1_start, ifd0_data_start)
    tiff = header + ifd0 + ifd0_extra + gps + gps_extra + ifd1 + thumb
    payload = b"Exif\x00\x00" + tiff
    return b"\xff\xe1" + struct.pack(">H", len(payload) + 2) + payload


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: make_share_fixture.py <dir with share_base.jpg and base.jpg>")
        return 1
    d = Path(sys.argv[1])
    base = (d / "share_base.jpg").read_bytes()
    thumb = (d / "base.jpg").read_bytes()
    if base[:2] != b"\xff\xd8" or thumb[:2] != b"\xff\xd8":
        print("a source does not start with SOI")
        return 1
    out = base[:2] + exif_segment(thumb) + base[2:]
    (d / "share_4000x3000.jpg").write_bytes(out)
    print(f"share_4000x3000.jpg {len(out)} bytes, APP1 {len(out) - len(base)} bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
