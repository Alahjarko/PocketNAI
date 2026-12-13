"""Run offline repository checks, optionally build and verify on an explicit device."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]


def run(*args, capture=False):
    return subprocess.run(args, cwd=ROOT, check=True, stdout=subprocess.PIPE if capture else None,
                          env={**os.environ, "MSYS_NO_PATHCONV": "1"}).stdout


def verify_device(serial: str, screenshot):
    adb = ("adb", "-s", serial)
    if run(*adb, "get-state", capture=True).strip() != b"device":
        raise RuntimeError(f"{serial} is not ready")
    for name in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
        run(*adb, "install", "-r", "app/build/outputs/apk/" + name)
    report = run(*adb, "shell", "am", "instrument", "-w",
                 "net.pocketnai.test/androidx.test.runner.AndroidJUnitRunner", capture=True)
    sys.stdout.buffer.write(report)
    if not re.search(rb"(?m)^OK \([1-9]\d* tests?\)\s*$", report):
        raise RuntimeError("Android tests failed or interrupted")
    if screenshot:
        data = run(*adb, "exec-out", "screencap", "-p", capture=True)
        if not data.startswith(b"\x89PNG\r\n\x1a\n"):
            raise RuntimeError("screencap did not return PNG data")
        with screenshot.open("xb") as output:
            output.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android", action="store_true", help="also test and build offline with Gradle")
    parser.add_argument("--serial", help="also install with -r and run instrumentation on this device")
    parser.add_argument("--screenshot", type=Path, help="capture current screen after tests to a new PNG")
    args = parser.parse_args()
    if args.screenshot and not args.serial:
        parser.error("--screenshot requires --serial")
    python = (sys.executable, "-B")
    run(*python, "scripts/check_contracts.py")
    run(*python, "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py")
    verifier = "scripts/verify-share-manifest.py"
    run(*python, verifier, "app/src/main/AndroidManifest.xml")
    if args.android or args.serial:
        gradle = ("gradlew.bat" if os.name == "nt" else "./gradlew", "--offline")
        run(*gradle, ":app:testDebugUnitTest")
        run(*gradle, ":app:assembleDebug", ":app:assembleDebugAndroidTest")
        run(*python, verifier, "app/build/outputs/apk/debug/app-debug.apk")
    if args.serial:
        verify_device(args.serial, args.screenshot)


if __name__ == "__main__":
    main()
