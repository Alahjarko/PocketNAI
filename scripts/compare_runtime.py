"""Compare raw AndroidJUnitRunner (-w -r) reports for RuntimeBenchmarkTest."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re
from statistics import median

WORKLOADS = ("gallery10", "favorite200", "safety1200", "chatAppend1000", "history1000")


def parse(text):
    completed = re.findall(r"^OK \(([1-9]\d*) tests?\)\s*$", text, re.M)
    if len(completed) != 1 or not text.rstrip().endswith("INSTRUMENTATION_CODE: -1"):
        raise ValueError("incomplete or failed instrumentation")
    samples = {}
    for key, values in re.findall(r"^INSTRUMENTATION_STATUS: runtime_us=(\w+)=(.*)$", text, re.M):
        times = [int(value) for value in values.split(",")]
        if key in samples or len(times) != 5 or min(times) <= 0:
            raise ValueError(f"unexpected samples: {key}")
        samples[key] = times
    if set(samples) != set(WORKLOADS):
        raise ValueError("workload mismatch")
    return int(completed[0]), samples


def summary(before, after):
    old, new = median(before), median(after)
    return dict(before_us=before, after_us=after, before_median_us=old, after_median_us=new,
                time_saved_percent=round(100 * (old - new) / old, 2))


def apk(path):
    data = path.read_bytes()
    return dict(bytes=len(data), sha256=sha256(data).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for side in ("before", "after"):
        parser.add_argument(side, type=Path)
        parser.add_argument("--" + side + "-apk", required=True, type=Path)
        parser.add_argument("--" + side + "-revision", required=True)
    parser.add_argument("--baseline-fixture-revision", required=True)
    parser.add_argument("--environment", required=True)
    parser.add_argument("--repeat", type=Path, help="independent rerun of the same final suite")
    args = parser.parse_args()
    b_count, before = parse(args.before.read_text())
    a_count, after = parse(args.after.read_text())
    report = {
        "environment": args.environment,
        "baseline_fixture_revision": args.baseline_fixture_revision,
        "warmup_runs": 1,
        "measured_runs": 5,
        "before": dict(production_revision=args.before_revision, device_tests=b_count, unsigned_release=apk(args.before_apk)),
        "after": dict(production_revision=args.after_revision, device_tests=a_count, unsigned_release=apk(args.after_apk)),
        "workloads": {key: summary(before[key], after[key]) for key in WORKLOADS},
        "fixtures": {
            "gallery10": "10 successive 120-image windows, 1200 images",
            "favorite200": "toggle favorites for 200 images",
            "safety1200": "change export URI then read and classify 1200 unchanged prompts",
            "chatAppend1000": "append and save one entry, starting with 1000",
            "history1000": "query image history for 1006 text-only messages",
        },
    }
    if args.repeat:
        tests, repeated = parse(args.repeat.read_text())
        if tests != a_count:
            raise ValueError("repeat suite size mismatch")
        report["confirmation"] = {
            "device_tests": tests,
            "workloads": {key: dict(samples_us=times, median_us=median(times))
                          for key, times in repeated.items()},
        }
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
