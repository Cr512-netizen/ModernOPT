# ModernOPT

Render scaling, reconstruction filters and shadow scheduling for **Minecraft 1.21.1 / NeoForge**.

ModernOPT renders the world (and optionally the HUD) into an off-screen target, then reconstructs
the full-resolution image with a selectable filter. It is self-contained, works with or without a
shader pack, and keeps the render path reversible: disabling the mod restores the game's own
rendering.

## Highlights

- **Render scale 25-100 %** with whole-window presentation by default.
- **FSR 1, MSR and MSR2** reconstruction; MSR2 uses an output-resolution temporal history,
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
- **Native HUD** when whole-window is off; whole-window mode scales the HUD with the world.
- **MSAA, SSAA and FXAA** options, with sensible fallbacks when a shader pack owns the pipeline.
- **Particle render distance** (8-256 blocks, default 64): distant particles are skipped before
  their vertices are built, which cuts the particle pass cost in busy scenes without changing
  server-side spawning or simulation.
- **Light update interval** (1-8 frames, default 2) and **Lightmap update interval** (1-16 frames,
  default 2): batch the client light engine's block/sky work and the 16x16 lightmap upload,
  like the shadow scheduler batches shadow draws. 1 restores vanilla for either one.

## Install

1. Install Minecraft 1.21.1 with NeoForge 21.1.264.
2. Drop `ModernOPT-<version>.jar` into the `mods` folder.
3. Start the game and open **Options -> ModernOPT**, or press `F10`.

Shader packs and the optional video-settings integration are supported but not required.

## Quick start

- **Balanced:** 67 % scale, MSR2, Lanczos-2, RCAS 50.
- **Quality:** the **Quality 67 %** preset, or 77 % scale with MSR2.
- **Maximum FPS:** 42-50 % scale with FSR 1 or MSR2.
- **MSR2 jitter:** disable TAA in the shader pack, then use **Quality 67 % jitter (TAA off)**.
- **Native HUD:** turn **Whole-window** off and keep **HUD resolution** at 100 %.
- **Shadows:** enable **Dynamic shadow skip** and set the target between 30 and 144 updates/s.
- **Light:** keep **Light update interval** and **Lightmap update interval** at 2 for less
  per-frame light work; use 1 if light changes must appear on the very next frame.
- **Particles:** lower **Particle render distance** on the Upscaling tab if a busy scene is
  particle-bound. 64 blocks is a good default; 32 is noticeably cheaper.
- **Frame generation:** use **Frame generation** on the Frame generation tab. 2x is the quality
  sweet spot; 3x/4x need a base frame rate closer to the monitor refresh rate. The HUD and hand
  stay at the real-frame rate; whole-window keeps its fast scaled path (FSR 1/MSR/Bilinear;
  MSR2 + Iris uses world-only for its split HUD layer), while turning it off gives a native
  HUD/hand at extra cost. Generation is forced off below 40 real FPS and stays
  off when the base rate is too close to the refresh for a full extra frame. Sodium Extra, F3
  and the ModernOPT overlay show the generated rate by default; turn off **Show generated FPS**
  to see the real game rate instead.

## Documentation

- [DOCS.md](DOCS.md) - detailed behaviour, path selection, benchmark tables, compatibility,
  configuration, build instructions and credits.
- [TESTING.md](TESTING.md) - benchmark harness, state suffixes and image-quality methodology.
- [Releases](https://github.com/Cr512-netizen/ModernOPT/releases) - jars and release notes.

## Latest release

**0.9.7** - light and lightmap intervals. `lighting.updateInterval` (1-8 frames, default 2)
batches the client light engine's queued block/sky work, and the new `lighting.lightmapInterval`
(1-16 frames, default 2) puts a frame budget on the 16x16 lightmap rebuild/upload. Both have
sliders on the Shadows tab and both use 1 for vanilla. The 0.9.5 frame-generation presentation
fixes, 0.9.4 particle distance and generated-FPS reporting are included. See the
[release page](https://github.com/Cr512-netizen/ModernOPT/releases/tag/v0.9.7).

## License

Apache-2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
