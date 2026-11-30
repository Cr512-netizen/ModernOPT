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
- **Native HUD** when whole-window is off; whole-window mode scales the HUD with the world.
- **MSAA, SSAA and FXAA** options, with sensible fallbacks when a shader pack owns the pipeline.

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

## Documentation

- [DOCS.md](DOCS.md) - detailed behaviour, path selection, benchmark tables, compatibility,
  configuration, build instructions and credits.
- [TESTING.md](TESTING.md) - benchmark harness, state suffixes and image-quality methodology.
- [Releases](https://github.com/Cr512-netizen/ModernOPT/releases) - jars and release notes.

## Latest release

**0.8.5** - documentation split into a short README and a technical DOCS guide, cleaned release
notes, consolidated branches, and user-facing text free of third-party mod names. Includes the
0.8.4 screenshot/viewport fixes and the 0.8.3 MSR2 jitter preset and dynamic shadow skip. See the
[release page](https://github.com/Cr512-netizen/ModernOPT/releases/tag/v0.8.5).

## License

Apache-2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
