"""Compile the original-resolution window texture for the PICO GPU.

Requires FFmpeg and astc-encoder-py. The photograph and the derived texture are
CC BY-SA 4.0. See app/src/main/assets/credits/VictoriaPeak.txt for attribution.
"""
import argparse
import math
import os
from pathlib import Path
import struct
import subprocess

ROOT = Path(__file__).resolve().parents[2]
SOURCE = Path(__file__).resolve().parent / "assets/victoria_peak_night_12k.jpg"
OUTPUT = ROOT / "app/src/main/assets/environments/victoria_peak.ktx"
SIZE = 12288, 4752
BLOCK = 5
ASTC_SRGB = 0x93D2  # GL_COMPRESSED_SRGB8_ALPHA8_ASTC_5x5_KHR
KTX = b"\xabKTX 11\xbb\r\n\x1a\n"
LEVELS = max(SIZE).bit_length()


def dimensions():
    for mip in range(LEVELS):
        yield tuple(max(n >> mip, 1) for n in SIZE)


def frame_size(w, h):
    return 16 * ((w + BLOCK - 1) // BLOCK) * ((h + BLOCK - 1) // BLOCK)


def tag(name, value):
    data = (name + "\0" + value + "\0").encode("utf-8")
    return struct.pack("<I", len(data)) + data + b"\0" * (-len(data) % 4)


def header():
    info = tag("KTXorientation", "S=r,T=d") + tag(
        "KTXwriter", "FNTV / Hong Kong from Victoria peak, Dschwen / CC BY-SA 4.0"
    )
    return KTX + struct.pack("<13I", 0x04030201, 0, 1, 0, ASTC_SRGB, 0x1908,
                             *SIZE, 0, 0, 1, LEVELS, len(info)) + info


def verify(path):
    with path.open("rb") as f:
        if f.read(len(header())) != header():
            raise ValueError("Invalid ASTC skyline header")
        for w, h in dimensions():
            length, = struct.unpack("<I", f.read(4))
            if length != frame_size(w, h):
                raise ValueError(f"Invalid ASTC level {w}x{h}")
            f.seek(length, 1)
        if f.tell() != path.stat().st_size:
            raise ValueError("Truncated or trailing image data")


def source_pixels(threads):
    """Use the same linear-light filter for packing and independent ASTC readback."""
    raw = None
    old_w, old_h = SIZE
    for w, h in dimensions():
        if raw is None:
            source = ["-i", str(SOURCE)]
        else:
            source = ["-f", "rawvideo", "-pixel_format", "rgba",
                      "-video_size", f"{old_w}x{old_h}", "-i", "pipe:0"]
        # Small illuminated windows must still contribute their energy at oblique angles.
        raw = subprocess.check_output([
            "ffmpeg", "-v", "error", *source,
            "-filter_threads", str(min(threads, max(1, h // 32))),
            "-vf", f"scale={w}:{h}:flags=lanczos+accurate_rnd:gamma=1,format=rgba",
            "-frames:v", "1", "-threads", "1", "-f", "rawvideo", "-pix_fmt", "rgba", "-",
        ], input=raw)
        old_w, old_h = w, h
        if len(raw) != w*h*4:
            raise ValueError("Unexpected image size")
        yield w, h, raw


def check_pixels(path, threads):
    """Detect stale content, bad block data and wrong mip orientation without repacking."""
    import numpy as np
    from astc_encoder import ASTCConfig, ASTCContext, ASTCImage, ASTCProfile, ASTCSwizzle, ASTCType
    ctx = ASTCContext(ASTCConfig(ASTCProfile.LDR_SRGB, BLOCK, BLOCK, quality=60.), threads=threads)
    with path.open("rb") as f:
        f.seek(len(header()))
        for w, h, raw in source_pixels(threads):
            length, = struct.unpack("<I", f.read(4))
            image = ctx.decompress(f.read(length), ASTCImage(ASTCType.U8, w, h), ASTCSwizzle())
            src = np.frombuffer(raw, np.uint8).reshape(h, w, 4)
            dst = np.frombuffer(image.data, np.uint8).reshape(h, w, 4)
            # Bound working memory at 12K and count each sRGB channel equally.
            hist = np.zeros(256, np.int64)
            for y in range(0, h, 96):
                delta = np.abs(src[y:y+96, :, :3].astype(np.int16) - dst[y:y+96, :, :3])
                hist += np.bincount(delta.ravel(), minlength=256)
            weights = np.arange(256, dtype=np.float64)
            mae = hist @ weights / (w*h*3)
            mse = hist @ (weights**2) / (w*h*3)
            psnr = 10 * math.log10(255**2 / mse) if mse else math.inf
            print(f"{w} x {h}  mean absolute RGB error {mae:.3f}/255  PSNR {psnr:.2f} dB")
            # Baseline is 37.62 dB at 12K and >=35 dB on the coarsest levels.
            if psnr < (36. if w >= 384 else 32.):
                raise ValueError(f"Night skyline quality regression at {w} x {h}")
            del image, src, dst


def compile_texture(threads, quality):
    from astc_encoder import ASTCConfig, ASTCContext, ASTCImage, ASTCProfile, ASTCSwizzle, ASTCType
    config = ASTCConfig(ASTCProfile.LDR_SRGB, BLOCK, BLOCK, quality=quality)
    ctx = ASTCContext(config, threads=threads)
    tmp = OUTPUT.with_suffix(".ktx.building")
    tmp.parent.mkdir(parents=True, exist_ok=True)
    try:
        with tmp.open("wb") as out:
            out.write(header())
            for w, h, raw in source_pixels(threads):
                print(f"[KTX] {w} x {h}  {frame_size(w,h):,} bytes", flush=True)
                pixels = ASTCImage(ASTCType.U8, w, h, data=raw)
                blocks = ctx.compress(pixels, ASTCSwizzle())
                out.write(struct.pack("<I", len(blocks)))
                out.write(blocks)
                del blocks, pixels
        verify(tmp)
        tmp.replace(OUTPUT)
    finally:
        tmp.unlink(missing_ok=True)


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--threads", type=int, default=min(12, os.cpu_count() or 1))
    cli.add_argument("--quality", type=float, default=60.)
    cli.add_argument("--check", action="store_true")
    cli.add_argument("--check-pixels", action="store_true",
                     help="Also decode and compare all levels against the source (read-only)")
    args = cli.parse_args()
    if not (args.check or args.check_pixels):
        compile_texture(args.threads, args.quality)
    verify(OUTPUT)
    if args.check_pixels:
        check_pixels(OUTPUT, args.threads)
    print(OUTPUT, OUTPUT.stat().st_size, "bytes")

