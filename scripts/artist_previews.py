"""Offline encoder for catalog maintenance. Ordinary Android builds use committed assets."""
import re
import subprocess


def extension(data: bytes) -> str:
    if data[:2] == b"\xff\xd8":
        return ".jpg"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP" and int.from_bytes(data[4:8], "little") + 8 == len(data):
        return ".webp"
    raise ValueError("Unsupported preview format")


def encode_preview(original: bytes):
    if extension(original) == ".webp":
        return original, None, None
    for quality in (68, 74, 78, 82, 86):
        result = subprocess.run(
            ["cwebp", "-m", "6", "-q", str(quality), "-print_ssim", "-o", "-", "--", "-"],
            input=original, capture_output=True, check=True,
        )
        metric = re.search(rb"SSIM:.*Total:\s*(\d+\.\d+)", result.stderr)
        if not metric or extension(result.stdout) != ".webp":
            raise ValueError("Missing WebP output or SSIM measurement")
        db = float(metric[1])
        if db >= 14.0 and len(result.stdout) < len(original):
            return result.stdout, quality, db
    return original, None, None
