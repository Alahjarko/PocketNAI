"""Check the actual release archive, including its offline preview payload."""
import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from check_contracts import ROOT, MAIN, require

APK_LIMIT = 10_000_000
PREVIEW_LIMIT = 6_000_000
LAB = "assets/artist-lab/"


def check(apk: Path, root=ROOT):
    lab = root / MAIN / LAB
    size = apk.stat().st_size
    with ZipFile(apk) as archive:
        names = archive.namelist()
        require("classes.dex" in names and "AndroidManifest.xml" in names, "not an APK")
        require(len(names) == len(set(names)), "duplicate APK entries")
        for name in names:
            require(not name.startswith("org/bouncycastle/pqc/crypto/picnic/lowmcL")
                    and name not in (LAB + "live-expansion.json", LAB + "curated-artists.json"),
                    f"unexpected packaged data: {name}")
        shipped = {name for name in names if name.startswith(LAB) and not name.endswith("/")}
        expected = {LAB + p.relative_to(lab).as_posix() for p in lab.rglob("*") if p.is_file()}
        require(shipped == expected, f"unexpected or missing catalog files: {sorted(shipped ^ expected)[:3]}")
        images = [name for name in shipped if name.startswith(LAB + "previews/")]
        require(images, "empty preview catalog")
        for name in shipped:
            require(archive.read(name) == (root / MAIN / name).read_bytes(), f"catalog mismatch: {name}")
        payload = sum(archive.getinfo(name).compress_size for name in images)
        require(payload <= PREVIEW_LIMIT, f"preview payload {payload} exceeds {PREVIEW_LIMIT} bytes")
        require(size <= APK_LIMIT, f"APK {size} exceeds {APK_LIMIT} bytes")
        return {"apk_bytes": size, "preview_bytes": payload, "preview_count": len(images)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    result = check(args.apk)
    if args.baseline:
        previous = args.baseline.stat().st_size
        result.update(previous_bytes=previous, saved_bytes=previous - result["apk_bytes"])
    print(json.dumps(result))
