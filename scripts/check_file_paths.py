import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

SHARES = {
    "updates": ("cache-path", "updates/"),
    "shared_clean": ("cache-path", "shared_clean/"),
    "generations": ("files-path", "generations/"),
}


def check_paths(path: Path) -> None:
    root = ET.parse(path).getroot()
    if root.tag != "paths" or root.attrib or (root.text or "").strip():
        raise ValueError("expected a plain <paths> root")
    missing = SHARES.copy()
    for entry in root:
        name = entry.get("name", "")
        if name not in missing:
            raise ValueError(f"unknown or duplicate share {name!r}")
        tag, directory = missing.pop(name)
        if (entry.tag != tag or entry.attrib != {"name": name, "path": directory}
                or len(entry) or (entry.text or "").strip() or (entry.tail or "").strip()):
            raise ValueError(f"{name}: expected only <{tag} name=\"{name}\" path=\"{directory}\" />")
    if missing:
        raise ValueError(f"missing shares: {', '.join(sorted(missing))}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("path", type=Path)
    args = parser.parse_args()
    try:
        check_paths(args.path)
    except (OSError, ET.ParseError, ValueError, LookupError) as error:
        sys.exit(f"{args.path}: {error}")
