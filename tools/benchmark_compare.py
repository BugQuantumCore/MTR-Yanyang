#!/usr/bin/env python3
"""Compares two MTR-Yanyang frame-time benchmark reports and exits non-zero on regression.

Usage:
    python3 tools/benchmark_compare.py baseline.json candidate.json [--metric p95] \
        [--max-regression 1.10] [--max-absolute-ms 0.5] [--warn-regression 1.05]

The reports are produced in-game by `/mtr benchmark start <seconds>` (see
docs/BENCHMARK.md). Capture both on the same machine, save, position and render
distance — ideally with vsync off and the FPS limit removed — then run this script.
A metric "regresses" when:

    candidate[metric] > baseline[metric] * max-regression + max-absolute-ms

The default gate is a 10% + 0.5 ms tolerance on p95; the p50/p99/mean metrics are
checked with the same tolerance unless overridden. The environment field of both
reports must match (comparing a plain-OpenGL run against a Radiance run is not a
build comparison). Exit codes: 0 = pass, 1 = regression, 2 = usage/input error.

CI wiring (optional): upload both reports as build artifacts and run this script in
a workflow step; the exit code is the gate. The mod itself cannot run Minecraft in
CI, so the reports come from manually triggered benchmark runs.
"""

import argparse
import json
import sys

METRICS = ("p50", "p95", "p99", "mean")


def load_report(path):
    try:
        with open(path, encoding="utf-8") as handle:
            report = json.load(handle)
    except (OSError, ValueError) as error:
        print(f"error: cannot read report {path}: {error}", file=sys.stderr)
        sys.exit(2)
    frame = report.get("frameMillis")
    if not isinstance(frame, dict) or any(metric not in frame for metric in METRICS):
        print(f"error: {path} is missing frameMillis with {', '.join(METRICS)}", file=sys.stderr)
        sys.exit(2)
    return report


def main():
    parser = argparse.ArgumentParser(description="Compare two MTR benchmark reports.")
    parser.add_argument("baseline", help="report captured on the baseline build")
    parser.add_argument("candidate", help="report captured on the candidate build")
    parser.add_argument("--metric", default="p95", choices=METRICS,
                        help="primary gate metric (default: p95)")
    parser.add_argument("--max-regression", type=float, default=1.10,
                        help="allowed relative regression factor (default: 1.10)")
    parser.add_argument("--max-absolute-ms", type=float, default=0.5,
                        help="allowed absolute regression in milliseconds (default: 0.5)")
    parser.add_argument("--warn-regression", type=float, default=1.05,
                        help="factor above which a non-gated metric prints a warning")
    parser.add_argument("--skip-environment-check", action="store_true",
                        help="allow reports captured in different renderer environments")
    args = parser.parse_args()

    baseline = load_report(args.baseline)
    candidate = load_report(args.candidate)

    env_baseline = baseline.get("environment", "unknown")
    env_candidate = candidate.get("environment", "unknown")
    print(f"baseline  : {args.baseline} ({env_baseline}, {baseline.get('frames', '?')} frames, mod {baseline.get('modVersion', '?')})")
    print(f"candidate : {args.candidate} ({env_candidate}, {candidate.get('frames', '?')} frames, mod {candidate.get('modVersion', '?')})")
    if not args.skip_environment_check and env_baseline != env_candidate:
        print(f"error: environment mismatch ({env_baseline} vs {env_candidate}); "
              "capture both reports on the same renderer environment", file=sys.stderr)
        sys.exit(2)

    print()
    print(f"{'metric':<6} {'baseline':>10} {'candidate':>10} {'factor':>8}  verdict")
    print("-" * 50)
    failed = False
    base_frame = baseline["frameMillis"]
    cand_frame = candidate["frameMillis"]
    for metric in METRICS:
        base_value = float(base_frame[metric])
        cand_value = float(cand_frame[metric])
        allowed = base_value * args.max_regression + args.max_absolute_ms
        factor = cand_value / base_value if base_value > 0 else float("inf")
        if metric == args.metric:
            verdict = "PASS" if cand_value <= allowed else "REGRESSION"
            if cand_value > allowed:
                failed = True
        else:
            verdict = "ok" if factor <= args.warn_regression else "warning"
        print(f"{metric:<6} {base_value:>10.2f} {cand_value:>10.2f} {factor:>8.2f}  {verdict}")

    print()
    base_dropped = baseline.get("droppedFrames", {})
    cand_dropped = candidate.get("droppedFrames", {})
    print(f"frames over 50 ms : {base_dropped.get('over50ms', '?')} -> {cand_dropped.get('over50ms', '?')}")
    print(f"frames over 100 ms: {base_dropped.get('over100ms', '?')} -> {cand_dropped.get('over100ms', '?')}")
    print(f"world: rails {baseline.get('world', {}).get('rails', '?')} -> "
          f"{candidate.get('world', {}).get('rails', '?')}, vehicles "
          f"{baseline.get('world', {}).get('vehicles', '?')} -> "
          f"{candidate.get('world', {}).get('vehicles', '?')}")

    if failed:
        print(f"\nFAIL: {args.metric} regressed beyond {args.max_regression:.2f}x + {args.max_absolute_ms} ms")
        sys.exit(1)
    print("\nPASS: no gated regression")
    sys.exit(0)


if __name__ == "__main__":
    main()
