#!/usr/bin/env python3
"""Pack the pinned MuLUT x4 S/D/Y tables as GLES RGBA8 textures."""

import argparse
import ast
from pathlib import Path
import struct

MODES = "sdy"
SIDE = 17 * 17
ENTRIES = SIDE * SIDE


def read_table(directory, stage, mode, channels):
    path = directory / f"LUT_ft_x4_4bit_int8_s{stage}_{mode}.npy"
    data = path.read_bytes()
    assert data[:8] == b"\x93NUMPY\x01\x00", path
    header_size, = struct.unpack_from("<H", data, 8)
    offset = 10 + header_size
    header = ast.literal_eval(data[10:offset].decode("ascii").strip())
    assert header == {"descr": "|i1", "fortran_order": False, "shape": (ENTRIES, channels)}, path
    pixels = data[offset:]
    assert len(pixels) == ENTRIES * channels, path
    return pixels.translate(bytes(i ^ 128 for i in range(256)))


def pack(source, destination):
    first = bytearray(ENTRIES * 4)
    for channel, mode in enumerate(MODES):
        first[channel::4] = read_table(source, 1, mode, 1)

    # A texel contains the four horizontal phases. The four vertical phases
    # are side-by-side, and the three sampling modes are stacked vertically.
    width = SIDE * 4
    second = bytearray(width * SIDE * len(MODES) * 4)
    for index, mode in enumerate(MODES):
        lut = read_table(source, 2, mode, 16)
        for entry in range(ENTRIES):
            row, col = divmod(entry, SIDE)
            for phase in range(4):
                start = ((index * SIDE + row) * width + phase * SIDE + col) * 4
                origin = entry * 16 + phase * 4
                second[start:start + 4] = lut[origin:origin + 4]

    destination.mkdir(parents=True, exist_ok=True)
    for stage, pixels in enumerate((first, second), 1):
        (destination / f"mulut-stage-{stage}.rgba").write_bytes(pixels)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    pack(args.source, args.destination)
