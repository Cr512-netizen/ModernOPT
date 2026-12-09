# Benchmark and validation methodology

Every performance number in the README comes from this document. If a result was produced with a
different scene, resolution, stack or ghosting policy, it is not comparable and does not belong in
the README tables.

## Control stack

### `control` (measured)

| Component | Version |
| --- | --- |
| Minecraft | 1.21.1 |
| NeoForge | 21.1.264 |
| Shader pack | a standard supported pack |
| Settings integration | optional |
| ModernOPT | version under test |

This is the minimum stack in which the render target, shader-pack pipeline and shadow-hold hooks are
actually exercised. Nothing else is installed.

## Scene

* 1920x1080 window, render distance 16, simulation distance 5 unless a state says otherwise.
* World spawn, standing on the ground, fixed yaw/pitch. The harness teleports to spawn at the start
  of every run, so a previous `!walk` state cannot leak its position into the next run; use
  `-PbenchKeepPosition` only for manual inspection.
* Time set to 6000, weather clear, `doDaylightCycle false`, `tick freeze`.
* The camera stays still for throughput states. `!panN` rotates at N degrees per tick and `!walkN`
  moves forward at N/100 blocks per tick for motion states.
* Shadow map size and interval are part of each state's record and are printed next to every result.

## Run

`runClient` is a normal development client: the benchmark harness is disabled unless a `-Pbench*`
option is passed. `runBench` is the explicit benchmark entry point.

```bash
./gradlew runBench -PbenchStates=FSR1-50!shadow2,MSR2-42!shadow2 \
  -PbenchWarmup=60 -PbenchSample=160
```

Throughput runs disable all stage instrumentation by default. GPU timer queries and their
synchronisation, plus the per-entity/per-layer CPU timers, cost a visible amount of FPS; enabling
them for a throughput comparison would understate the renderer. Add `-PbenchProfile` to a separate
run when the per-stage breakdown is needed; do not compare its absolute FPS with a throughput run.

The harness pins the first state's render scale at process start. If a later state changes the
scale, Iris/Complementary can be left in a slow terrain state (75->50 measured ~130 FPS instead
of ~216), so run scale-changing states in separate processes for absolute FPS.

For absolute throughput numbers, run one state per process (or repeat the state as the first state
of a fresh run). A multi-state run is convenient for quality/A-B comparisons, but some drivers keep
a different memory/clock state after an MSR2 target resize, so a later state in the same process can
under-report FPS even though its draw calls, viewport and shader program are identical. The
historical tables in DOCS.md were collected one scale per process for this reason.

Add `-PbenchNoShots` to skip the per-state screenshots when only frame-time numbers are needed;
this avoids the PNG readback/encode on the state boundary and keeps a multi-state run cleaner.

The harness focuses the fullscreen window and disables vsync/frame limiting before sampling. If
Windows refuses the focus request, click the window once; sampling is paused while it is inactive so
OS-capped background frames cannot enter the results. Chunk streaming must be stable for 40 ticks
before the first state starts, and screenshots are taken before/after the sample window, never in
the middle of it.

State suffixes used by the harness:

| Suffix | Meaning |
| --- | --- |
| `!shadowX` | Average shadow update interval X (1.0-8.0, 0.5 steps, e.g. `!shadow1.5`). Without it the benchmark forces interval 1 and disables dynamic skip. |
| `!dynamicshadow` | Keeps the configured FPS-driven shadow interval (`shadows.dynamicSkip` / `targetUpdates`) instead of forcing a manual interval. |
| `!conv` | Saves frames 1, 10 and 60 and computes convergence/detail metrics. |
| `!panN` | Rotates the camera N degrees per tick (default 2). |
| `!yawN` | Sets the start yaw to N degrees (0-360, default 90). |
| `!panholdN` | Stops panning N ticks before the end screenshot and holds the final angle, so every state ends on the same pose. Use with `!panN`. |
| `!walkN` | Walks forward N/100 blocks per tick (default 0.04). |
| `!fixedjitter` | Freezes MSR2's R2 sequence at one sub-pixel offset every frame; the control for the animated-jitter test. |
| `!phaseN` | Offsets the R2 sequence at state start (0-63) so several screenshots sample different jitter phases. |
| `!sunset` | Sets the server time to 13000. |
| `!dawn` | Sets the server time to 2000 (low eastern sun, for in-frame god rays). |
| `!dusk` | Sets the server time to 11000 (low western sun, for in-frame god rays). |
| `!pond` | Builds a 7x7 water sheet ahead of the player for SSR/fresnel proofs; restored on exit. |
| `!dive` | Teleports the eyes into the `!pond` sheet for the underwater-fog path. |
| `!glass` | Builds a red stained-glass wall ahead of the player for coloured-shadow proofs. |
| `!torch` | Builds a stone slab with two torches for night blocklight proofs. |
| `!drain` | One-shot janitor: replaces all water in a 41x9x41 box around the player with air (selective replace, terrain untouched). |
| `!rain` | Rainy storm (server + local level) for wet-surface proofs; `!noanim` keeps it instead of clearing. |
| `!still` | Still life for small-object shadows: fence row + torch + two drops + snow/sand biome pads, facing +X (pair with `!morn` for long backlit shadows). |
| `!morn` | Sets the server time to 3000 (morning golden hour, low eastern sun). |
| `!night` | Sets the server time to 18000 (midnight, for moon/stars/blocklight checks). |
| `!reload` | Closes and rebuilds the mod's shader programs at state start. |
| `!pairs` | Saves four consecutive frames (p40..p43) for flicker inspection and logs the shadow depth-texture hash plus the shadow-fed custom images kept on held frames, so a cleared map or a dropped custom image is visible even when animated foliage or clouds dominate the screenshots. |
| `!mob` | Summons a pig in front of the player for temporal ghosting and flying-entity checks. |
| `!hiz` / `!nohiz` | Enables/disables HiZ section culling for ModernOPT-owned passes (world-only and whole-window); off by default and unless the suffix is present. |
| `!nohizassist` | Audit switch: disables the temporal HiZ assist (forces the exact pre-assist MSR2 path) while leaving the culling pyramid, builds and logging untouched. Composes with `!hiz`; on unless the suffix is present. |
| `!hizbox` | Builds a 33x96x33 dirt occluder 4 blocks ahead of the player (facing yaw 90) at state start and restores the original terrain (via a +64X clone stash) when leaving the state, so HiZ section culling has a reproducible proof scene. Composes with `!noanim` and `!hiz`; off unless the suffix is present. |
| `!chunkreload` | Forces a full chunk rebuild 5 frames after state start (level `allChanged` + Sodium reload), so list-build features (e.g. HiZ culling) re-evaluate settled geometry with valid history. |
| `!multidi` / `!nomultidi` | Enables/disables multi-draw-indirect batching for ModernOPT-owned passes (world-only and whole-window); off by default and unless the suffix is present. |
| `!nomv` | Disables MSR2's per-entity motion vectors for an A/B against camera-only reprojection. |
| `!swapmv` | Toggles MSR2 motion vectors at pair frame 40 for a same-run A/B. |
| `!msaaN` | Audit switch: requests MSAA 2/4/8/16. Ignored while a shader pack is active. |
| `!ssaa` | Audit switch: requests SSAA (2x world target). Works with an Iris pack. |
| `!hires` | Saves an extra 2x SSAA world screenshot (`bench-STATE-phase-hires.png`, pre-SMAA, no HUD) in addition to the normal native screenshot and QA metrics. Requires an SSAA-capable state and a larger internal target; if no larger target exists, a warning is logged and the extra screenshot is skipped. |
| `!fxaa` | Audit switch: enables FXAA for the state. |
| `!smaa` | Audit switch: enables SMAA (depth-aware edge detection) for the state; forces FXAA off. |
| `!nativehand` / `!scaledhand` | Whole-window hand audit: `!nativehand` redraws the first-person hand at native resolution after the upscale; `!scaledhand` keeps it inside the scaled world so shader-pack effects apply. The persisted setting is `nativeHand` (default off = scaled). World-only mode always keeps the native hand. |
| `!noanim` | Freezes the scene for AA/image tests: tick freeze, clear weather, disable vanilla clouds, stop particle ticking and pin Iris' frame-time counter to a fixed non-zero value so shader-pack grass/water/cloud animation cannot perturb screenshots. The FPS overlay is hidden. Use with `!smaa`, `!fxaa` or SSAA. |
| `!nohist` | Audit switch: forces MSR2's history blend to zero and outputs the reconstructed current frame. Isolates spatial reconstruction from temporal history. |
| `!nopacktaa` | Audit switch: tells MSR2 the shader pack has no TAA, so MSR2 supplies its own R2 jitter. `!packtaa` restores the default. |
| `!fg2` / `!fg3` / `!fg4` | Enables frame generation for the state with the given multiplier. Without the suffix frame generation is off, so normal benchmark states stay comparable within the same run. |
| `!lanczos3` | Uses the wider Lanczos-3 kernel for FSR 1 and MSR2. |
| `!nolanczos` | Disables Lanczos for FSR 1 and inside MSR2. |

The harness writes `run/bench-results.json` with an environment fingerprint (GPU, driver/GL
version, Minecraft, NeoForge, mod, shader pack, render distance, window) and, for every state, the
render scale, upscaler, MSAA/SSAA/FXAA/FP16, MSR2 (Lanczos, motion vectors) and shadow settings,
mean FPS, `displayedFps`/`presentedFps` (a presentation count derived from generated presents,
not a monitor scanout measurement), 1% low, p99 and worst frame time, shadow drawn/held counts and
force reasons, per-stage GPU times and CPU stage times when `-PbenchProfile` is set, and image
metrics. Profile JSON also contains `renderGpu`, `world`, `upscale`, `presentGpu`, `worldCpu`,
`upscaleCpu`, `hudCpu`, `presentCpu` and `cpuUnaccountedMs`; `profileMode` identifies runs whose
FPS must not be compared with a throughput run.

Frame composition in profile mode is logged as:
`[BENCH][PROFILE] <state> frame <ms> | CPU world <ms> + upscale <ms> + hud <ms> + present <ms> +
other <ms>`.
The `other` value is the remainder of the real frame interval and includes game logic, GPU waits,
driver/present scheduling and anything not covered by the timers. The GPU tree separately labels
`renderGpu` (the world/render submission inside `RenderFrameEvent.Pre/Post`) and `presentGpu`
(the final buffer swap at the end of `Window.updateDisplay`, after whole-window/FG presentation);
they are different parts of the timeline and must not be added blindly. Whole-window
reconstruction is counted in `upscale`, not in `presentGpu`. Stage totals start when sampling
starts, not at state entry, so shader compilation and warmup do not leak into the profile JSON.

The screenshot frame is excluded from the frame-time statistics: writing a 1080p PNG stalls that
frame for hundreds of milliseconds and would otherwise dominate the 1% low.

## Upscaler quality metrics

Every state's end screenshot (or `f60` for `!conv`) is analysed after the run. In whole-window
mode (default) the screenshot is taken from the native-resolution upscaled output, not from the
small intermediate frame. The default reference is the `BILINEAR-100!shadow2` screenshot from the
same run, then `BILINEAR-100`, then `OFF-100`; `-PbenchReference=<png>` overrides it. For a true
no-mod native reference, start with `OFF-100!noanim!shadow2` and pass its screenshot as
`-PbenchReference` (or rely on the `OFF-100` fallback); `BILINEAR-100` is the mod's own 100%
path, not the disabled mod. Put the reference state first:

```bash
./gradlew runBench -PbenchStates=BILINEAR-100!shadow2,BILINEAR-50!shadow2,\
NEAREST-50!shadow2,FSR1-50!shadow2,\
MSR2-42!shadow2,MSR2-50!shadow2,MSR2-67!shadow2 \
  -PbenchWarmup=30 -PbenchSample=40
```

The metrics are computed on a central world ROI (`x = 8..92 %`, `y = 32..82 %`) so the sky,
status overlay, hotbar and hand do not dominate the result:

| Key | Meaning |
| --- | --- |
| `sharpness` | Mean central-difference luma gradient magnitude, 0..1. |
| `highFrequency` | Mean absolute difference from a 3x3 box blur, 0..1. |
| `laplacian` | Mean absolute 4-neighbour Laplacian, 0..1. |
| `contrast` | Luma standard deviation. |
| `qualityMae`, `qualityRmse` | Error against the native reference, 0..1. |
| `psnr` | PSNR against the reference, dB. |
| `ssim` | Mean 8x8-window SSIM against the reference, 0..1. |
| `chromaMae` | Mean absolute YCoCg chroma error against the reference, 0..1. Lower is better; catches colour fringes that a luma-only SSIM misses. |
| `overshoot` | Fraction of ROI pixels more than 6/255 outside the 3x3 native luma range. Lower is better; catches halos invented by sharpening or Lanczos ringing. |
| `sharpnessRatio`, `highFrequencyRatio` | Relative to the reference. |

The log prints a `[BENCH][QUALITY]` line per state and a ranking by SSIM; `bench-results.json`
contains the same data under `quality.ranking` and each state's `image` object. `qualityComparable`
is false for motion, sunset and third-person states, where the native reference is not a valid
comparison. Whole-window is the default presentation mode; `!wws` turns it on for old state lists
and no longer affects comparability. Use `-PbenchStates=...` without a per-state override to run
whatever `renderScale.scaleWholeWindow` is configured to.

Sharpness alone is not quality: Nearest-neighbour can have a high gradient while looking blocky.
Use SSIM/MAE together with the sharpness ratio: a good upscaler keeps the ratio near 1 without
losing much SSIM. `chromaMae` and `overshoot` separate a genuinely sharper reconstruction from one
that only adds colour fringes and halos.

Two audit-only suffixes isolate the stages when tuning:

* `!sharpN` sets both the FSR RCAS and MSR2 sharpness to `N` (0..100). Use `!sharp0` to compare
  reconstruction filters without the sharpening stage.
* `!histNN` sets the MSR2 history weight to `NN` percent (50..95). It is useful for checking
  temporal convergence separately from the spatial filter.

### Baselines

```bash
./gradlew runBench -PbenchBaseline=bench-baseline.json \
  -PbenchTolerance=0.03 -PbenchStates=...
```

`bench-regression.txt` is written when mean FPS or 1% low falls more than the tolerance below the
baseline. CI should treat a non-empty file as a failure. Baseline files are only valid on the same
GPU, driver, pack and fingerprint; the report prints a warning when they differ.

## Image checks

`!conv` measures:

* `maeFrame1To60`, `maeFrame10To60` - mean absolute luma error between presented frames. A static
  camera with correct jitter/history must converge, so these should be small and dominated by
  animated clouds.
* `detail` - mean horizontal luma gradient. Compare with a native-100 reference of the same scene;
  a large drop means the reconstruction is blurring real detail.
* `referenceMae` and `referenceDetail` when `-PbenchReference=<png>` is supplied.

The standalone comparator can be run on any pair of frames:

```powershell
powershell -File tools/compare-images.ps1 -Reference run/screenshots/native.png `
  -Candidate run/screenshots/upscaled.png
```

It reports luma MAE for the full frame and for the region below the top 35 %, plus mean horizontal
luma gradient and its ratio to the reference. The below-sky figure excludes animated clouds, which
otherwise dominate the error. A detail ratio near or above 1 means the reconstruction did not
throw away high-frequency content.

For motion, `!pan1!panhold10` gives a pose-stable end shot after a pan; run the native state with
the same suffix and pass its end screenshot as `-PbenchReference`. Repeat the MSR2 states with
`!phase0`, `!phase16`, `!phase32` and `!phase48`, then average the SSIM: a single screenshot is
sensitive to which R2 phase it lands on. `!pan2!conv` and `!walk4!conv` expose history rejection
and ghosting directly. Inspect the saved frames for trails on mobs, flowers and contraptions; the
metrics alone cannot prove the absence of ghosting.

## GPU floor

`nvidia-smi --query-gpu=utilization.gpu,clocks.sm,power.draw --format=csv -l 1` is sampled during a
separate run and is not run concurrently with a timing run because the sampler itself adds
hitches. If utilisation stays below 90% while FPS is capped, the render thread is the bottleneck and
further GPU passes will not raise the frame rate.

## Shader validation

```bash
./gradlew validateShaders -PrequireShaderTools=true
```

Runs `glslangValidator` on every `*.vsh`, `*.fsh` and `*.comp`, compiles the compute pass to
OpenGL SPIR-V and runs `spirv-val --target-env opengl4.3` on it. CI installs `glslang-tools` and
`spirv-tools` and sets `requireShaderTools=true`.
