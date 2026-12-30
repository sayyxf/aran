#!/usr/bin/env python3
"""Generate Aran launcher PNG icons with pure Python (zlib + struct)."""
import math
import os
import struct
import zlib

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")
DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def png_bytes(width, height, rgba):
    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)
        raw.extend(rgba[y * stride:(y + 1) * stride])

    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(raw), 9))
            + chunk(b"IEND", b""))


def clamp(v, lo=0.0, hi=1.0):
    return lo if v < lo else hi if v > hi else v


def mix(a, b, t):
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))


def shade(x, y, size):
    # normalised coordinates in [-1, 1]
    u = (x + 0.5) / size * 2 - 1
    v = (y + 0.5) / size * 2 - 1
    r = math.hypot(u, v)
    ang = math.atan2(v, u)
    # background gradient: deep teal-black centre to near black edge
    bg_in = (8, 28, 34)
    bg_out = (3, 6, 11)
    col = mix(bg_in, bg_out, clamp(r ** 1.4))
    # subtle HUD grid rings
    for ring_r, strength in ((0.52, 0.10), (0.78, 0.06)):
        d = abs(r - ring_r)
        if d < 0.035:
            col = mix(col, (62, 230, 196), strength * (1 - d / 0.035))
    # orbital arc glow (amber) broken into two arcs
    arc_r = 0.62
    d = abs(r - arc_r)
    if d < 0.055 and (math.cos(ang - 0.7) > 0.25 or math.cos(ang + 2.2) > 0.45):
        col = mix(col, (255, 150, 70), 0.55 * (1 - d / 0.055))
    # outer teal ring
    d = abs(r - 0.42)
    if d < 0.075:
        glow = (1 - d / 0.075) ** 1.6
        col = mix(col, (62, 230, 196), 0.95 * glow)
    # soft halo inside ring
    if r < 0.40:
        halo = (1 - r / 0.40) ** 1.5
        col = mix(col, (20, 92, 88), 0.75 * halo)
    # gas cloud / inner core (teal -> amber hot centre)
    if r < 0.24:
        t = clamp(1 - r / 0.24)
        core = mix((38, 190, 170), (255, 196, 120), clamp((1 - r / 0.11)))
        col = mix(col, core, 0.35 + 0.65 * t)
    if r < 0.085:
        col = mix(col, (255, 248, 232), clamp(1 - r / 0.085) ** 0.6)
    # particle dots on shell
    for i in range(14):
        a = i * 2.399963
        rr = 0.30 + 0.05 * ((i * 7) % 5) / 4
        px, pz = rr * math.cos(a), rr * math.sin(a)
        dd = math.hypot(u - px, v - pz)
        if dd < 0.035:
            col = mix(col, (200, 255, 244), (0.8 * (1 - dd / 0.035)))
    return col


def render(size):
    scale = 4
    big = size * scale
    # render big then box-downsample for anti-aliasing
    rows = []
    for y in range(big):
        row = []
        for x in range(big):
            row.append(shade(x, y, big))
        rows.append(row)
    out = bytearray()
    for y in range(size):
        for x in range(size):
            r = g = b = 0.0
            for dy in range(scale):
                for dx in range(scale):
                    c = rows[y * scale + dy][x * scale + dx]
                    r += c[0]; g += c[1]; b += c[2]
            n = scale * scale
            out.extend((int(r / n), int(g / n), int(b / n), 255))
    return png_bytes(size, size, out)


def main():
    for name, size in DENSITIES.items():
        folder = os.path.join(ROOT, "mipmap-" + name)
        os.makedirs(folder, exist_ok=True)
        path = os.path.join(folder, "ic_launcher.png")
        with open(path, "wb") as fh:
            fh.write(render(size))
        print("wrote", path, os.path.getsize(path), "bytes")


if __name__ == "__main__":
    main()
