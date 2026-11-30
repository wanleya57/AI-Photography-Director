# S05 — Offline anchor-relative pose verification

Run from the repository root with an extracted UTF-8 JSONL file (one
AnchorLogger JSON object per line) or a SpatialAnchor-only logcat file in
raw, brief or threadtime format:

```powershell
D:/MINICONDA/envs/spatiallab/python.exe -m experiments.demos.spatial.s05_anchor.demo_anchor_audit path/to/anchor.jsonl
```

Each input must contain a single AR session, map epoch and anchor. Preserve
the original row order and the null poses emitted during tracking loss.
Mixed recordings, malformed rows and logger session/time regression errors
are rejected. Raw logcat lifecycle markers are checked when present.

The report checks sample indices and within-domain timestamps, tracking
states, and the same-frame relation
`T_anchor_from_camera = inverse(T_world_from_anchor) @ T_world_from_camera`.
Translation error is in meters and rotation error in radians. The defaults
are both 1e-4 for numerical agreement, adjustable via
`--translation-atol-m` and `--rotation-atol-rad`. Error summaries refer to
paired pose calculations; availability and verification ratios use logged
rows. Segments contain zero-based input row positions.

Exit codes: 0 = offline checks pass with at least one verified pose;
1 = sequence/math failure or no available pose; 2 = input/argument error.
A normal tracking interruption or terminal anchor STOPPED is reported
without automatically failing the offline math check. Such intervals are
unavailable and break segments.

This is a probe verification, not a sensor-accuracy or relocalization
acceptance test. Sampling is throttled and state transitions are logged
immediately, so row ratios are not frame-level or time-weighted availability.
The two timestamp domains are never subtracted from each other. Real-device
static/known-motion measurements, drift, loss/recovery and physical
ground truth remain required by PoC-02.
