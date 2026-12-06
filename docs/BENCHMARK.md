# Frame-Time Benchmark Harness

> Reproducible client-side frame-time measurement and a pass/fail comparison gate.
> Companion to `docs/PERFORMANCE.md` — every performance change in this fork is a
> code-path inference until two benchmark reports say otherwise.

## What it measures

`/mtr benchmark start <seconds>` records the interval between consecutive rendered frames
on the client for the given duration, then writes a JSON report to
`<game directory>/mtr-benchmarks/benchmark-<timestamp>.json` containing:

- frame-time percentiles (`min`, `mean`, `p50`, `p95`, `p99`, `max`) in milliseconds;
- dropped-frame counts (over 50 ms and over 100 ms);
- the renderer environment classification (`plain-opengl`, `vulkanmod-java`,
  `vulkanmod-beryl`, `vulkanmod-native`, `radiance-capture`) and the mod version;
- world context: rail count, vehicle count, baked rail cells and baked vertices.

`/mtr benchmark orbit <seconds>` additionally rotates the camera 0.25 degrees per frame —
a slow turntable that keeps frustum culling and chunk loading active without needing a
scripted world or camera path. `/mtr benchmark stop` ends a run early.

The measured interval includes the display refresh wait; for meaningful numbers disable
vsync and remove the FPS limit (Options -> Video Settings), and use the same render
distance, position and time of day for both runs.

## Reproducible protocol

1. Load the same save on both builds (baseline and candidate).
2. Stand (or fly) at the same position with the same render distance, vsync off, FPS
   unlimited, same time of day in-game.
3. Run `/mtr benchmark orbit 60` on each build and keep both reports.
4. Compare them (see below). Keep the reports with the change that produced them.

## Comparing two reports

```bash
python3 tools/benchmark_compare.py baseline.json candidate.json
```

Default gate: the candidate's p95 may not exceed `baseline p95 * 1.10 + 0.5 ms`
(10 % relative plus 0.5 ms absolute tolerance — frame times are noisy; a tighter gate
produces false alarms). Options:

- `--metric p50|p95|p99|mean` — which percentile is gated (default p95);
- `--max-regression <factor>` — relative tolerance (default 1.10);
- `--max-absolute-ms <ms>` — absolute tolerance (default 0.5);
- `--warn-regression <factor>` — warning threshold for the non-gated metrics;
- `--skip-environment-check` — allow comparing reports from different renderer
  environments (not a build comparison; off by default).

Exit codes: `0` pass, `1` gated regression, `2` input/usage error — so the script is
directly usable as a CI step once the two reports are available as artifacts (for
example uploaded from manually triggered benchmark runs; Minecraft itself cannot run in
the mod's CI).

## Reading the debug overlay alongside

The F8 render debug overlay (`key.mtr.toggle_debug_overlay`) shows the same per-frame
counters the report snapshots (drawn vs culled baked cells, bake budget usage, dynamic
fallbacks). When a benchmark shows a regression, the overlay on the same view usually
says which counter moved.
