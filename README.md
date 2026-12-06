# ModernOPT

Render scaling, reconstruction filters and shadow scheduling for **Minecraft 1.21.1 / NeoForge**.

ModernOPT renders the world (and optionally the HUD) into an off-screen target, then reconstructs
the full-resolution image with a selectable filter. It is self-contained, works with or without a
shader pack, and keeps the render path reversible: disabling the mod restores the game's own
rendering.

## Highlights

- **Render scale 25-100 %** with whole-window presentation by default.
- **FSR 1 and MSR2** reconstruction; MSR2 uses an output-resolution temporal history,
  per-entity motion vectors and RCAS.
- **Lanczos-2 / Lanczos-3** spatial base, selectable separately from the temporal pass.
- **MSR2 jitter mode** for packs with TAA disabled: MSR2 owns the R2 sequence and accumulates real
  sub-pixel detail. Measured +4.5-4.7 % SSIM at matched sharpness against the FSR 1 control.
- **Dynamic shadow skip**: a 30-144 updates/s target, converted to a stable frame interval from
  the measured FPS. The manual shadow interval remains available.
- **Frame generation 2x-4x**: in-between frames are interpolated from the previous and current
  real world images, their depth and MSR2 entity motion vectors. The HUD and first-person hand
  stay at the real-frame rate, so they never warp. Follows the active presentation path
  (whole-window or world-only).
- **Scaled first-person hand** by default in whole-window mode, so shader-pack lighting and post
  effects apply to it; enable **Native hand** to keep the viewmodel pixel-sharp. The HUD stays
  native in the MSR2/SMAA split path, and world-only mode keeps both native.
- **MSAA, SSAA, FXAA and SMAA** options, with sensible fallbacks when a shader pack owns the pipeline.
- **Particle render distance** (8-256 blocks, default 64): distant particles are skipped before
  their vertices are built, which cuts the particle pass cost in busy scenes without changing
  server-side spawning or simulation.
- **High-resolution benchmark captures** (`!hires`): save a 2x SSAA world PNG next to the normal
  native screenshot and QA metrics.

## Install

1. Install Minecraft 1.21.1 with NeoForge 21.1.264.
2. Drop `modernopt-<version>.jar` into the `mods` folder.
3. Start the game and open **Options -> ModernOPT**, or press `F10`.

Shader packs and the optional video-settings integration are supported but not required.

## Quick start

- **Balanced:** 67 % scale, MSR2, Lanczos-2, RCAS 50.
- **Quality:** the **Quality 67 %** preset, or 77 % scale with MSR2.
- **Maximum FPS:** 42-50 % scale with FSR 1 or MSR2.
- **MSR2 jitter:** disable TAA in the shader pack, then use **Quality 67 % jitter (TAA off)**.
- **Native HUD:** turn **Whole-window** off and keep **HUD resolution** at 100 %.
- **Shadows:** enable **Dynamic shadow skip** and set the target between 30 and 144 updates/s.
- **Particles:** lower **Particle render distance** on the Upscaling tab if a busy scene is
  particle-bound. 64 blocks is a good default; 32 is noticeably cheaper.
- **Frame generation:** use **Frame generation** on the Frame generation tab. 2x is the quality
  sweet spot; 3x/4x need a base frame rate closer to the monitor refresh rate. The HUD and hand
  stay at the real-frame rate; Bilinear keeps the fast whole-window path, while FSR 1, MSR2,
  Nearest and SMAA use the world-only path so generated frames match the reconstruction filter.
  Turning whole-window off gives a native HUD/hand at extra cost. Generation is forced off below
  35 real FPS and stays
  off when the base rate is too close to the refresh for a full extra frame. Sodium Extra, F3
  and the ModernOPT overlay show the generated rate by default; turn off **Show generated FPS**
  to see the real game rate instead.

## Documentation

- [DOCS.md](DOCS.md) - detailed behaviour, path selection, benchmark tables, compatibility,
  configuration, build instructions and credits.
- [TESTING.md](TESTING.md) - benchmark harness, state suffixes and image-quality methodology.
- [Releases](https://github.com/Cr512-netizen/ModernOPT/releases) - jars and release notes.

## Latest release

**0.9.17** - frame generation minimum lowered to 35 real FPS (setting now honoured instead
of a hardcoded 40) plus conservative quality fixes: depth-dilated silhouette test and fallback
chroma clamp, verified ghost-free at 165.7→331.4 FPS. Also adds experimental HiZ terrain culling
and multi-draw-indirect batching, both default off and measured FPS-neutral: HiZ proven correct
(`culled=11` behind a dirt wall, no holes, 3 real bugs fixed incl. reversed Iris depth) but
Sodium pre-culls the same sections and the shadow pass is uncullable, so no gain in tested
scenes; MDI-1 is engaged (GL43) and pixel-identical with ±0 FPS. Benchmark harness gains
`!yaw`, `!hiz`/`!nohiz`, `!multidi`/`!nomultidi` and `!hizbox`/`!chunkreload` audit suffixes.

All **0.x releases are GitHub pre-releases**. 1.0 will be the first stable release. See the
[release page](https://github.com/Cr512-netizen/ModernOPT/releases/tag/v0.9.17).

## License

Apache-2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
