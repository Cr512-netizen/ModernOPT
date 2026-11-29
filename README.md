# ModernOPT

Render scale, upscalers and anti-aliasing for **Minecraft 1.21.1 / NeoForge**.

A small, self-contained render-scaling implementation: the whole frame (world, hand, HUD,
chat and menus) is rendered into an off-screen target at a lower (or higher) internal resolution,
and the selected reconstruction filter brings it back to the window resolution. Whole-window
presentation is the default since 0.7.6; the upscaler is applied to the finished frame, not just to
the world pass. It can be turned off to keep the HUD native and restore MSR2's temporal path.

## Features

| Option | Values | What it does |
| --- | --- | --- |
| Render scale | 25 - 100 % | Internal world resolution. 75 % means roughly 56 % of the pixels. |
| Upscaler | `Bilinear`, `Nearest`, `Soft scale`, `FSR 1`, `MSR`, `MSR2` | Filter used to present the internal image. The selection is authoritative: Bilinear, Nearest and Soft always use their own kernel. `MSR` adds a temporal accumulation pass. `MSR2` is the newest upscaler, built on camera reconstruction plus per-entity motion vectors, with an output-resolution RGBA16F history and a Lanczos-2 base (EASU when the shared toggle is off). |
| Lanczos reconstruction | On / Off | Replaces EASU with Lanczos-2 for FSR 1 and MSR. MSR2 uses Lanczos-2 when this is on (the default) and EASU when it is off. Bilinear, Nearest and Soft keep their own kernel. `Lanczos-3` switches the wider kernel. |
| Entity motion vectors | On / Off | Per-entity screen-space vectors for MSR2. Moving mobs are reprojected with their own motion instead of relying only on the reactive mask. Disable for an A/B against camera-only reprojection. |
| SoftScale softness | 0 - 100 % | Blur radius of the 9-tap tent filter (`Soft scale`). |
| FSR sharpness | 0 - 100 % | RCAS strength applied after the FSR 1 EASU or MSR temporal upscale. |
| MSAA | Off, 2x, 4x, 8x, 16x | Multisampling for the world pass (hardware, resolved before the upscale). |
| SSAA | On / Off | Renders the world at 2x resolution and downsamples with a 2x2 box filter. |
| FXAA | On / Off | Post-process edge smoothing on the final native-resolution image. |
| FP16 world target | On / Off | Render the pre-upscale image into RGBA16F (HDR) instead of RGBA8. |
| Whole-window | On / Off (default on) | Render the world, hand, HUD, chat and menus at the internal resolution, then present the finished frame through the selected upscaler. Off keeps the HUD native and restores MSR2's temporal history path. |
| HUD resolution | 50 - 100 % | World-only mode: the HUD is rendered at this percentage of the window; 100 is native. Ignored in whole-window mode, where the HUD follows the internal world resolution. |
| Shadow map resolution | 512, 1024, 2048, 4096 | Absolute size of the Iris shader pack's shadow map, independent of the render scale. |
| Dynamic shadow skip | On / Off (default off) | Derive the shadow update interval from the measured FPS. The manual interval is ignored while on. |
| Shadow updates target | 30-144 per second (default 60) | Desired shadow-map rebuilds per second; the actual rate cannot exceed the frame rate. |
| Status overlay | On / Off | FPS, internal resolution, active filter, MSAA level, shadow held ratio and interval. |

Anti-aliasing order is always *world -> SSAA downsample -> reconstruction filter -> FXAA*, so the
options compose instead of fighting each other.

### MSR

`MSR` is a temporal upscaler in the same shape as AMD's FSR 2: the world is rendered with a
sub-pixel R2 jitter, EASU brings the current frame to output resolution, a temporal pass
reprojects the previous frame with the camera matrices and accumulates it in an RGBA16F history
buffer, and RCAS sharpens the result (FXAA can follow). A depth test rejects disoccluded pixels,
and a 3x3 YCoCg neighbourhood clamp plus a reactive mask suppress ghosting.

It is not a byte-for-byte port of AMD's FSR 2 shaders. Motion vectors are reconstructed from the
camera only, so moving entities, particles and the hand rely on the clamp/reactive rejection
instead of per-object velocities; fast objects can leave a short trail. The first frame after a
world load (FOV still 0, degenerate projection) is skipped and the history is reset.

MSR runs at 100 % too, where it acts as temporal anti-aliasing. SSAA has priority: enabling
SSAA turns MSR off. With an Iris shader pack active, ModernOPT disables its own projection
jitter and lets the pack's temporal filter drive sub-pixel jitter; MSR still reprojects the
pack's output and upscales it. MSAA is also forced off in MSR mode and that is logged once.

### MSR2

`MSR2` is the newest upscaler in ModernOPT. It uses camera reconstruction for the static world and
per-entity screen-space motion vectors for moving entities, with an output-resolution history and
an RCAS sharpen pass.

**0.8.1 quality path:** the current frame is now reconstructed at output resolution with the same
Lanczos shader FSR 1 uses, before the temporal accumulation pass. With an Iris pack, the pack's TAA
owns sub-pixel jitter; MSR2 no longer adds a second R2 jitter on top. New defaults are history
weight 0.70 and RCAS 50. In the same-run 50 % comparison this moved MSR2 from below FSR 1 to above
it: SSIM 0.702 vs 0.683, sharpness ratio 0.836 vs 0.813, overshoot 0.116 vs 0.127, at 200 vs
207 FPS. Tuned states reach about 0.73 SSIM and 0.845 sharpness. This is a static-scene result;
motion validation is ongoing, and a full FSR 2-style temporal rewrite remains future work. Existing
configs keep their history/sharpness values; new installs get 0.70/50. `msr2.packTaa` (default on)
tells MSR2 that the Iris pack's TAA owns sub-pixel jitter. If TAA is disabled in the pack, turn it
off so MSR2 adds its own R2 jitter instead.

**0.8.2 Quality 67 % preset:** uses the same 1.5x per-axis ratio as FSR 2 Quality and sets MSR2,
Lanczos-2, history weight 0.60 and RCAS 60. At 1920x1080 this renders 1286x724. Measured in the
same run: 171 FPS, SSIM 0.724, MAE 0.0375, sharpness ratio 0.944, overshoot 0.119; FSR 1 at 67 %
is 178 FPS, SSIM 0.704, sharpness 0.892. The 67 % preset is for quality-first use; the 50 %
Performance path remains above FSR 1 at 200 FPS.

**0.8.3 jitter mode (TAA off, 67 %):** `msr2.packTaa=false` lets MSR2 own the R2 sub-pixel jitter. The
**Quality 67% jitter preset** sets MSR2, Lanczos-2, history 0.70, RCAS 80 and 67 % scale. Disable
TAA in the shader pack first; otherwise both stages jitter the same frame. Against the matched
FSR 1 + Lanczos-2 + RCAS 50 control on a 1°/tick pan with the camera held for 10 ticks, averaged
over four R2 phases: SSIM 0.724 vs 0.689 (+5.0 %, median +3.7 %), MAE 0.0392 vs 0.0429, sharpness
ratio 0.914 vs 0.913, overshoot 0.103 vs 0.115, 159 vs 164 FPS, 1 % low 136 vs 138. After a
20-tick settle: SSIM 0.722 vs 0.698 (+3.3 %), MAE 0.0390 vs 0.0410, sharpness 0.901 vs 0.901,
161 vs 165 FPS. A fixed jitter offset is neutral (SSIM ratio 1.004), so the gain comes from the
animated R2 sequence, not from the Lanczos base. Single-frame SSIM depends on the R2 phase and the
fast-pan transient can dip below FSR 1 for a few frames, so this mode is opt-in. With pack TAA on,
keep `packTaa=true` and use the standard Quality 67 % preset.

**Whole-window note (0.8.0+):** with an Iris shader pack, whole-window uses two layers. The world
(including the hand and the pack composite) renders into a small world target and keeps the **full
MSR2 temporal path**; HUD/chat/menus render into a separate transparent UI target at the same
internal size. At the end of the frame MSR2 upscales the world to native resolution and the UI is
composited over it. Without a pack, whole-window uses the simpler whole-frame spatial path.

Key properties:
- History is **RGBA16F colour + R16_UINT depth**, allocated at the **output resolution**. The
  temporal pass therefore keeps the detail it accumulates instead of throwing it away before the
  final upscale. At 1080p the colour pair is about 32 MiB and the depth pair about 8 MiB, so the
  ping-pong history costs roughly 40 MiB.
- The temporal pass runs as a compute shader on GL 4.3+ and dispatches one thread per output
  pixel; the final pass is RCAS, or a plain copy when sharpening is off.
- The temporal path runs when the upscale factor is above 1.11x (below about 90 % scale). At
  90-99 % MSR2 uses the spatial MSR shader (edge-aware + CAS); at 100 % with no SSAA the
  offscreen pipeline is bypassed and the frame is native. Neither path accumulates history.
- Path selection in one line: 100 % + no SSAA = native passthrough; 90-99 % = spatial MSR2;
  below 90 % = temporal if GL 4.3 compute is available, otherwise the spatial fallback. SSAA
  takes priority. With whole-window + Iris the world keeps the temporal path and the HUD is a
  separate layer; without Iris whole-window uses the spatial path.
- FXAA is not applied on the MSR2 path; RCAS is the only post filter. Use FSR 1 or MSR if FXAA is
  required.
- Without a shader pack MSR2 applies an R2 sub-pixel jitter and samples the history on the
  unjittered output grid, so accumulated samples do not drift by the difference between jitter
  phases. With an Iris pack the pack's TAA owns jitter and MSR2 starts from a stable, unjittered
  current frame; adding a second jitter made both stages compensate the same offset and cost
  visible static sharpness. History that moves more than 15 % of the screen in one frame is
  rejected.
- **Per-entity motion vectors** are collected during the world pass: the projection of each
  entity's bounding box and screen centre is recorded, and a source-resolution RGBA16F target
  stores `previousUv - currentUv` plus a coverage mask. The temporal shader uses the entity vector
  where the coverage and depth test pass and camera reprojection everywhere else. The vector pass
  is skipped entirely when no tracked entity has moved in world space: a world-static entity is
  already reprojected exactly by the camera matrices. The vector lookup is dilated by one source
  texel with a depth check, so the outermost silhouette sample of a moving entity does not fall
  back to the camera vector. Small items, arrows, XP orbs and particles are deliberately left to
  the reactive mask instead of applying a box-sized velocity to the ground behind them.
- The current frame is reconstructed at **output resolution** with the shared Lanczos shader
  FSR 1 uses when the Lanczos toggle is on (the default), or with **EASU** when it is off. The
  temporal compute pass then consumes that image; it no longer runs a second, table-based Lanczos
  kernel of its own. This keeps MSR2's spatial base identical to FSR 1 and was the largest quality
  win in 0.8.1. Luma uses the signed Lanczos kernel and chroma uses a bilinear fetch, which removes
  coloured fringes on high-contrast edges. Lanczos-3 adds depth guidance: taps from a different
  surface are rejected at silhouettes, and a cheap four-neighbour depth check skips the per-tap
  weights on flat terrain. The jittered variant of the pass shifts its source sampling by the
  frame's sub-pixel jitter, so its output is aligned to the unjittered history grid.
- **History rectification**: the history colour is reconstructed from the four texels of the
  reprojection footprint and each tap is weighted by its depth agreement with the current
  surface. This keeps a foreground/background bilinear blend from passing the depth test as a
  mixed surface, which used to leave a dark or doubled fringe on silhouettes.
- **Adaptive history**: the base history weight is raised slightly at rest, then reduced smoothly
  by the reactive mask, depth confidence and screen-space speed. The reactive mask compares the
  *unclamped* history luma/chroma against the current sample, so a lighting or object change is
  rejected before the variance clamp can hide it.
- The temporal acceptance box is a tight 3x3 neighbourhood of the current sample for both
  reconstruction paths. It intentionally does **not** use the wide Lanczos footprint: that box
  grew with the upscale ratio (twelve output pixels at 50 %) and let a moving entity keep its old
  colour for many frames, which showed up as a second, flying copy of the mob.
- Moving entities and particles are handled with per-entity vectors where available and a
  reactive history mask everywhere else: when the unclamped history luma/chroma differs from the
  current sample, or its depth is close to the disocclusion threshold, the history contribution
  drops smoothly. This rejects the old colour before it can remain behind as a second, flying
  copy of a mob or the player's body.
- Negative values and NaNs are clamped before `imageStore`, so one bad frame cannot poison the
  ping-pong history.
- `msr2.lanczos3` switches to the wider Lanczos-3 kernel: sharper texture response and more
  ringing on very high-contrast edges.
- GPUs without a usable GL 4.3 compute program fall back to the spatial MSR2 shader; there is no
  temporal accumulation on that path.
- Iris integration: shadow viewports are preserved. If Iris does not expose its depth texture,
  MSR2 uses the scaled target's depth for reprojection instead of disabling temporal history.
- Falls back to FSR 1 / MSR automatically if the shaders fail to compile or the GPU errors.
- Dynamic resolution scaling (DRS) is available: render scale is lowered when FPS drops below
  the configured threshold and raised again when stable.

### Temporal 42 % preset

The Upscaling tab has a one-click **Temporal 42 %** preset: it selects MSR2 and sets the internal
resolution to 42 %. It is **experimental and not recommended as a default yet**. In the controlled
run below its mean was about 8 % above FSR 1 + Lanczos-2 at 50 %, but its 1% low was lower
(122.2 vs 129.0 fps) and the image is softer; the output-resolution temporal pass costs most of
what the lower world resolution saves. The preset only writes the existing `renderScale.percent`
and `upscaler` values, so it is easy to A/B in your own scene.

### FP16 world target

`renderScale.fp16ColorTarget` (default off) allocates the pre-upscale colour attachment as
`RGBA16F` instead of `RGBA8`. Shader packs produce HDR values and tonemap at the end of their own
chain, so with an 8-bit buffer the image is quantised *before* the upscaler sees it - visible as
banding in sky gradients and dark scenes, and as slightly harsher sharpening in the FSR/MSR upscalers.

The target doubles the bandwidth of the pre-upscale colour buffer. The buffer is the small, scaled
one, so the cost is usually small, but it is scene- and GPU-dependent; measure it with the harness
rather than assuming it is free. The win is image quality: the upscaler reads the same HDR range
the pack rendered.

## How it works

```
GameRenderer#renderLevel (HEAD)
  whole-window mode -> resize the real main target to the internal size, bind it, and let
                       Window#getWidth/Height report that size
   world, entities, particles, hand, HUD, chat and menus -> drawn into the small frame
Window#updateDisplay (HEAD)
  -> run the selected upscaler from the small frame into a native output target
  -> blit that target to the default framebuffer, just before the swap
```

At 100 % (and when SSAA needs a larger target) the old world-only path is still used so native
rendering and SSAA keep working. The whole-window code is the default for every scale below 100 %.

Key points:

* Plain modes do not redirect `Minecraft#getMainRenderTarget()` in the world-only fallback: the
  field already points at the small target. Whole-window mode resizes the real field instead, so
  every consumer (HUD, screens, Iris, Sodium) sees the same small frame.
* The fast target is a minimal `TextureTarget` (colour + depth), with no multisampling, HDR
  attachment or history buffers. Advanced modes keep the existing `ScaledRenderTarget`.
* The world target is a real `RenderTarget` (colour + depth texture), so anything that samples
  the depth buffer still finds one.
* MSAA uses a separate multisampled framebuffer and resolves only the colour buffer; the depth
  buffer of the single-sampled target is what other code reads.
* The spatial upscaler shaders are ordinary Minecraft core shaders
  (`assets/modernopt/shaders/core/*.json`) created through `ShaderInstance`, so they are
  reloaded with F3+T like any resource-pack shader. The MSR2 temporal pass is a raw compute
  program compiled once from the same resource tree, not a `ShaderInstance`.

## Compatibility

* **Sodium** - no rendering conflict by design (plain modes swap the main target field, advanced
  modes redirect `getMainRenderTarget()`). The Sodium video settings get a **ModernOPT** page that
  opens the full options screen, plus a native **Settings** page with the common options. This uses
  Sodium 0.8.13's config API and its `sodium:config_api_user` mod property, the same mechanism Iris
  uses. Sodium is a compile-only dependency: its classes are only touched by
  `ModernOptSodiumConfig`, which Sodium itself loads, so the mod still starts normally when Sodium
  is absent.
* **Iris** - supported. Iris sizes its gbuffer and depth targets from
  `Minecraft#getMainRenderTarget()`, so both the field swap and the advanced redirect scale the
  whole shader pipeline, not just the vanilla world pass. While a shader pack is active MSAA is forced off (the pack owns
  its multisampled buffers); render scaling, the upscaler and FXAA still apply. Iris caches the
  depth texture it attaches to its framebuffers behind a version counter, so the scaled target
  exposes its own counter through the `Blaze3dRenderTargetExt` methods. That keeps depth correct
  when the game switches between the vanilla and the scaled target, including after a resize.
  Iris also drives the GL viewport itself for its shadow map and its half resolution composite
  passes, and vanilla rebinds the world target afterwards without resetting it; the scaled target
  therefore re-applies its own viewport whenever it is bound (and rejects window sized viewports
  while it is the draw target), otherwise entities and the first person hand are rasterised for
  the window size and clipped out of view. Iris tracks whether the main target is bound by
  injecting at the end of `RenderTarget#bindWrite`; the scaled target therefore runs the vanilla
  bind first and only then redirects to its multisampled buffers. That keeps Iris' gbuffer shaders
  (including `gbuffers_entities`) enabled while the world is scaled - without it, entities were
  drawn with vanilla shaders and then overwritten by the composite, so they disappeared or looked
  transparent. Pack detection is reflective and tries both
  `isShaderPackInUse()` and `isPackInUseQuick()`, so Iris is optional and nothing is compiled
  against it.
* **Fabulous graphics** - MSAA is skipped (it needs a single-sampled depth buffer); render
  scaling itself still works.

## Limitations (honest list)

* MSAA is disabled while an Iris shader pack is active; the pack brings its own antialiasing.
* SSAA is also disabled while an Iris shader pack is active. A 2x target followed by a switch
  back can leave Iris 1.8.14 with stale post-chain targets and silently vanilla-looking output;
  the setting is turned off with one log message. Use SSAA without a pack.
* A shader pack owns its lighting pipeline, so effects it computes at internal resolution
  (shadows, SSAO, reflections) are also at internal resolution. That is the point of the feature,
  but it means very low scales soften those effects too.
* The upscalers are presentation filters. They cannot recover detail that was never rendered,
  which is why FSR 1 looks best at 67-85 % scale.
* MSR uses camera-reconstructed motion vectors only. MSR2 adds per-entity screen-space boxes for
  moving mobs and players; particles, translucent entities and per-vertex deformation still have no
  per-pixel vectors, so their edges can soften. The boxes are depth-gated but approximate; small
  items, arrows and XP orbs are deliberately left to the reactive mask. FSR 3 frame generation is
  not implemented.
  Under an Iris shader pack, depth is read from the pack's gbuffer when Iris exposes it. MSR falls
  back to rotation-only reprojection for that frame and logs a warning once; MSR2 uses the scaled
  target's depth instead.
* Under a heavy shader pack, MSR and MSR2 cannot make the pack's fixed full-resolution passes
  cheaper. Complementary's shadow map, composite and post chain keep the GPU busy even at 25 %
  render scale; the upscaler only scales the gbuffer/world pass. Reaching a much higher frame rate
  can therefore require lowering the pack's shadow or post settings, not just the render scale.
* The status overlay is hidden while the F3 debug screen is open, because both use the top-left
  corner; F3 already reports the frame rate.

## Testing

The methodology and the state suffixes are in [TESTING.md](TESTING.md). `runClient` is a normal dev
client; `runBench` is the explicit benchmark entry point. All README numbers below come from the
same scene and the same harness:
RTX 5060 Ti 16 GB / Ryzen 7 7800X3D, 1920x1080, Complementary Unbound r5.9.3, render distance 16,
frozen time and weather, static camera, 512 shadow map, 60-tick warmup and 160-tick sample. The
control stack is Minecraft 1.21.1, NeoForge 21.1.264, Sodium 0.8.13 and Iris 1.8.14-beta.1.

| Mode | Mean FPS | 1% low | Shadow interval | Held share |
| --- | ---: | ---: | ---: | ---: |
| Native Iris (mod disabled, 100 %) | 130.6 | 119.8 | - | - |
| FSR 1 + Lanczos-2, 50 % | 138.8 | 125.4 | 2 | 50 % |
| MSR2, 25 % | 199.6 | 177.8 | 2 | 50 % |
| MSR2, 42 % | 151.4 | 138.4 | 2 | 50 % |
| MSR2, 50 % | 136.1 | 113.6 | 2 | 50 % |
| MSR2, 67 % | 113.2 | 106.4 | 2 | 50 % |
| MSR2, 75 % | 103.5 | 97.8 | 2 | 50 % |

Throughput runs disable the GPU stage timers, because their queries and readback add about
1.2-1.5 ms per frame (10-20 %) on this driver. `-PbenchProfile` enables the timers for a separate
breakdown and must not be compared with these totals.

The MSR2 rows above are **true temporal runs**. The compute program is compiled when MSR2 is
selected at runtime; before 0.7.0 a runtime switch could silently keep the spatial fallback, which
made the old 42 % figure look faster but did not accumulate history.

`Held share` is `held / (drawn + held)` for the same measurement window as the frame times; the
interval is printed next to it because 50 % is the correct value for interval 2, not a defect.
The 1% low is the mean of the slowest 1 % of frames after excluding the screenshot frame. Sampling
pauses while the window is inactive; screenshots are taken outside the sample window, so OS focus
drops and PNG writes cannot enter the numbers. The player is teleported to the same spawn pose at
the start of every run. Absolute FPS depends on GPU state; compare rows from this one run, not
numbers from older releases.

MSR2 50 % is within 2 % of FSR 1 + Lanczos-2 at the same scale. MSR2 42 % is 11 % above MSR2 50 %
and 9 % above FSR 1 at 50 %, with a higher 1% low (138.4 vs 113.6); the image is softer, so it
remains an optional experimental preset, not the default. The 25 % row is the throughput limit;
67 and 75 % trade frame rate for internal detail. The shadow interval change from 1 to 2 is worth
about 13 % mean FPS here with the block-boundary rebuild rule.

### Upscaler quality

The harness measures every state against a native `BILINEAR-100!shadow2` screenshot from the same
run. The ROI is the central world area (`x = 8..92 %`, `y = 32..82 %`), so HUD, hand and sky do not
dominate. Higher sharpness is not automatically better; SSIM/MAE show whether the detail is real,
`chromaMae` shows coloured fringes, and `overshoot` shows how often sharpening invented contrast
outside the native 3x3 neighbourhood.

| Mode | Sharpness | SSIM | MAE | Sharpness ratio | Chroma MAE | Overshoot |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Native reference, 100 % | 0.0233 | 1.000 | 0.000 | 1.000 | 0.000 | 0.000 |
| Bilinear, 50 % | 0.0156 | 0.801 | 0.0189 | 0.669 | 0.0104 | 0.0110 |
| FSR 1 EASU, 50 % | 0.0174 | 0.774 | 0.0201 | 0.751 | 0.0109 | 0.0172 |
| FSR 1 + Lanczos-2, 50 % | 0.0188 | 0.806 | 0.0189 | 0.807 | 0.0106 | 0.0108 |
| FSR 1 + Lanczos-3, 50 % | 0.0205 | 0.803 | 0.0199 | 0.880 | 0.0106 | 0.0151 |
| MSR2 EASU, 50 % | 0.0175 | 0.774 | 0.0206 | 0.751 | 0.0112 | 0.0173 |
| MSR2 + Lanczos-2, 50 % | 0.0189 | 0.806 | 0.0198 | 0.811 | 0.0107 | 0.0109 |
| MSR2 + Lanczos-3, 50 % | 0.0205 | 0.803 | 0.0205 | 0.882 | 0.0107 | 0.0151 |
| MSR2 + Lanczos-2, 67 % | 0.0209 | 0.862 | 0.0160 | 0.896 | 0.0086 | 0.0041 |
| MSR2 + Lanczos-3, 67 % | 0.0223 | 0.859 | 0.0167 | 0.960 | 0.0086 | 0.0075 |
| MSR2 + Lanczos-2, 77 % | 0.0215 | 0.885 | 0.0143 | 0.923 | 0.0075 | 0.0027 |
| MSR2 + Lanczos-3, 77 % | 0.0228 | 0.882 | 0.0149 | 0.978 | 0.0075 | 0.0057 |

EASU is clearly softer now: at 50 % it keeps only 75 % of the native gradient, while Lanczos-2
reaches 81 % and Lanczos-3 reaches 88 %. Lanczos-3 gets to 96 % at 67 % and 98 % at 77 %, with a
slightly lower SSIM and a small frame-rate cost. Its `overshoot` is lower than EASU's at 50 % and
67 % and essentially tied at 77 %, so the extra sharpness is not coming from larger halos.
Lanczos-2 is the best SSIM/MAE choice and the default; Lanczos-3 is the sharper choice.

These numbers are measured in whole-window mode without a shader pack. FSR 1 and MSR2 with the
same Lanczos radius share the same spatial reconstruction there, so their rows are nearly tied.
With an Iris pack, MSR2 whole-window switches to the split world/UI path and runs its temporal
history: SSIM/MAE generally improve and sharpness is slightly lower than the spatial rows below.
The full JSON ranking is under `quality.ranking`; see
[TESTING.md](TESTING.md#upscaler-quality-metrics).

The table is meant for within-run comparisons: use the native reference from the same run. Older
world-only numbers are not directly comparable because the frame composition changes when whole-window
is on. The `!pan2` and moving-mob checks remain the way to inspect motion; a static screenshot cannot
show ghosting or temporal stability.

### Frame cost

The table below is measured with `-PbenchProfile` and scaled proportionally to the throughput
frame time, because the timers themselves add about 1 ms. The split, not the absolute number, is
the useful part.

| Stage per frame (ms) | FSR 1, 50 % | MSR2, 50 % | MSR2, 42 % |
| --- | ---: | ---: | ---: |
| Iris/Sodium world pass | 6.71 | 6.89 | 6.16 |
| – terrain | 3.58 | 3.51 | 3.00 |
| – shadow map, amortised | 1.15 | 1.21 | 1.20 |
| – Iris composite, final and sky | 0.63 | 0.66 | 0.55 |
| – entities, translucency and other world work | 1.34 | 1.51 | 1.41 |
| Upscale (FSR 1 or MSR2 temporal + RCAS) | 0.18 | 0.31 | 0.31 |
| Present and CPU overhead | 0.07 | 0.14 | 0.13 |
| **Total** | **6.96** | **7.34** | **6.60** |

MSR2's temporal compute plus RCAS is 0.31 ms, about 5 % of the 42 % frame; FSR 1's spatial pass is
0.18 ms. The motion-vector pass is skipped when no tracked entity moves in world space, so static
scenes pay only for the temporal+RCAS chain. The EASU path (Lanczos off) measured about 153.4 FPS
against 151.7 FPS for Lanczos-2 at 42 % in the same run, roughly a 1 % difference. The frame is
still the world pass. Lowering the scale from 50 to 42 % cuts terrain from
3.51 to 3.00 ms, but the shadow map and the non-pixel part of the world stay nearly constant, which
is why the frame falls by 10 % rather than the 29 % fewer pixels.

A spot check with `nvidia-smi` during these runs reported 100 % GPU utilisation at 2.7 GHz and
about 110 W, so the 1080p scene is GPU-bound. CPU-side draw submission is not the limiter at this
resolution; internal pixels, the shadow map and the pack's full-resolution passes are. The sampler
itself adds hitches, so it is never run during a timing run.

Correctness checks that accompany these numbers: render scale 50-75 % with bilinear, FSR 1 and
MSR2, correct depth (no holes or LODs over the world), HUD at native resolution in world-only mode
and at the internal world resolution in whole-window mode, first-person hand
and nearby entities in place under an active shader pack, no OpenGL errors on resize or pack
reload, and a static-camera MSR2 run whose frame-10 to frame-60 MAE is 0.009-0.012. The residual is
the 15 % current-frame term of the fixed 0.85 history blend, not divergence: it drops from frame 1
to frame 10 and then stays flat, and the difference image shows per-pixel grass noise rather than a
moving image. Against a native-100 reference of the same frozen scene, MSR2 42 % measured MAE 0.051
below the sky (the full-frame number includes moving clouds) and a detail ratio of 0.71, i.e. the
expected loss of high-frequency detail at a 42 % internal resolution. Motion runs (`!pan2`,
`!walk`) are inspected for trails on mobs, flowers and contraptions.

## Configuration

`config/modernopt-client.toml` (created on first launch), or the in-game screen:

* `Options -> ModernOPT` on NeoForge's mod list, or
* `Video Settings -> ModernOPT` in Sodium (the full screen or the native `Settings` page), or
* the `F10` keybind (in game).
* `F9` cycles the upscaler in game and shows the new mode in the action bar. Use it when a menu
  pauses the world or to compare filters without leaving the game.

The full screen is split into **Upscaling**, **Anti-aliasing** and **Shadows** tabs. Closing the
screen rebuilds ModernOPT's shader programs from the current resource tree and resets the temporal
histories, so an upscaler or Lanczos change applies without F3+T. A shadow-map resolution change
also reloads the Iris pack once. Every effective upscaler change is logged as
`[ModernOPT] upscaler old -> new`; if that line does not appear when switching in a menu, the menu
did not apply the option and `F9` can be used to verify the renderer directly.

`renderScale.dynamicMovingResolution` lowers the configured internal resolution by 15% while the
camera is moving or looking around (for example 70% -> 60%) and restores it after a short
stillness period. The percent is rounded to a whole number.

### Whole-window presentation

Since 0.8.0 whole-window presentation is the default mode. With an Iris shader pack it splits the
frame into two layers:

* **World layer**: the world, hand, weather and Iris' composite render into a small target. MSR2
  runs its full temporal history and per-entity motion-vector path from this target into a
  native-resolution world output.
* **UI layer**: HUD, chat, menus and the status overlay render into a separate target at the same
  internal size. It is composited over the native world output with alpha, so the interface scales
  with the world but never enters the temporal history.

Without a shader pack the simpler whole-frame spatial path is used: one small target, the selected
upscaler, one present. That keeps the no-pack case cheap and avoids the extra UI layer.

`renderScale.scaleWholeWindow` is on by default; turn it off for the classic world-only layout where
the HUD stays pixel-sharp and is not composited.

If the world reconstruction fails, ModernOPT falls back to spatial Lanczos and still composites the
UI; if the UI target cannot be created, the world is presented without it and a warning is logged.

Two implementation details: Iris cancels vanilla's hand pass, so the hand is drawn by ModernOPT
into the world target, and the viewport repair also covers the small main target (a window-sized
viewport leaking onto it produced floating geometry fragments).

### Shadow map resolution

Iris shader packs hardcode their shadow map size (`const int shadowMapResolution = 2048;` in
Complementary), and that size is independent of the render scale: a 50 % world still pays for a
2048x2048 shadow pass. `shadows.shadowMapResolution` overrides it with 512, 1024, 2048 or 4096.

The override is applied in two places so the buffer and the shader math never disagree:

* `ShadowRenderTargets` is constructed with the configured resolution (`@Pseudo` Iris mixin), which
  sizes the depth texture, the colour buffers and the shadow viewport;
* the `shadowMapResolution` constant in the pack source is rewritten while Iris preprocesses it,
  so texel offsets, PCF taps and blur radii match the real map.

Both run once per pack load. Changing the value reloads the shader pack once (in the options screen
or by editing the config); nothing is ever recreated per frame. Packs that derive the size from
`textureSize(shadowtex0, 0)` need no rewrite and are left untouched.

Lower resolutions reduce VRAM (a 2048 depth map is 16 MB, 512 is 1 MB) and shadow quality, but on
this GPU the shadow pass is draw-call bound, so expect ~0.1-0.4 ms rather than a large frame-time
win - see the benchmark notes below.

### Shadow update interval

`shadows.updateInterval` (1.0-8.0 in 0.5 steps, default 2.0) rebuilds the shadow map every N frames
on average instead of every frame. Fractional values alternate the gaps: 1.5 produces two draws and
one skip (draw, draw, skip), while 2.5 alternates a two-frame and a one-frame gap. Use 1.5 when the
two-frame cadence is visible: it keeps the longest gap at one held frame while still skipping one
shadow pass in three. The frames in between skip the whole second world pass from the sun and keep
sampling the previous map. The shadow lookup matrix stays anchored to the frame that drew the map: Iris rebuilds
it from the drawn camera and translates it by the current camera delta after the shadow-map snap.
The drawn frame's sun angle is kept for the lookup as well, so a moving sun cannot rotate the
shadow pattern between rebuilds. A camera leaving the integer block it occupied when the map was
drawn forces an immediate rebuild.
That is the only extra redraw, so a held sequence keeps a regular N-frame cadence; normal daylight
motion and moving entities do not insert extra redraws between them. The first-person player is not
drawn into the shadow map.

`shadows.dynamicSkip` (default off) and `shadows.targetUpdates` (30-144 per second, default 60)
choose the interval from the measured FPS instead. The mod computes `fps / targetUpdates`, rounds
to 0.25 frames and clamps the result to 1-20 frames, then feeds it to the same fractional scheduler.
A 0.25-frame step is adopted only when the current interval is more than 12 % away from the
requested rate, so small FPS noise does not flap the cadence; an interval change inside the held
mode reuses the existing map instead of forcing a redraw. The actual rate cannot exceed the frame
rate: at 60 FPS a 144/s target still updates every frame, while a 30/s target at 160 FPS holds the
map for about five frames. The manual interval slider is ignored while dynamic skip is on. Updates are skipped only for the shadow pass; the held matrix,
camera and caster checks described above still force an immediate rebuild when they need one.

Iris clears the depth-source framebuffer directly and clears every custom image at the start of
each level frame, before the shadow pass. The depth clear is suppressed through the level-start
window, with the resolved `GlFramebuffer#getId` as a fallback; if neither is available, the hold
disables itself instead of flickering. While Iris compiles the shadow programs, the hold records
which custom images those programs declare (for example a voxel or reflection image). Only those
images are kept on a reused frame; images the shadow pass does not write are still cleared
normally, which avoids stale contents and black patches. The shadow composite chain is re-run on
held frames when at least one such image exists, so packs that derive composite outputs from the
shadow map stay current. If Iris stopped tagging its shadow clear passes, the hold also disables
itself with a single warning.

Measured in the same scene as the table above (FSR 1, 50 %, 512 shadow map):

| Interval | Mean FPS | 1% low | Held | Shadow amortized |
| ---: | ---: | ---: | ---: | ---: |
| 1 (every frame) | 130.2 | 115.5 | 0 % | 2.44 ms |
| 2 | 143.3 | 129.0 | 50 % | 1.20 ms |

The full profile line reports both the drawn-frame cost and the amortized value, and the overlay
shows `shadows held N/M (%) i=N`. With interval 1 the pass is still timed and counted as drawn.

Screenshots at interval 1 and 2 show the same shadow placement; the remaining pixel differences
come from the pack's animated cloud shadows.

## Building

Requires JDK 21.

```bash
gradle build
```

The jar lands in `build/libs/modernopt-<version>.jar`. Sodium 0.8.13 is downloaded from Modrinth's
Maven repository at build time only; the `extractSodiumInnerJar` task unpacks Sodium's nested mod
jar so the optional config API can be compiled against. The included GitHub Actions workflow does
exactly this on every push and uploads the jar as an artifact.

## Credits

* FSR 1 EASU and RCAS are a port of AMD's
  [FidelityFX Super Resolution 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR) reference
  implementation (MIT). The reference fetches 2x2 quads with `gather4`; this port fetches each tap
  individually, which is equivalent on any GL 3.2+ driver.
* The MSR temporal upscaler is an original implementation inspired by AMD's
  [FidelityFX Super Resolution 2](https://github.com/GPUOpen-Effects/FidelityFX-FSR2) design
  (jitter, reprojection, history clamping, RCAS). It shares no code with the FSR 2 reference.
* FXAA follows Timothy Lottes' original luma-based algorithm.

## License

ModernOPT is licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE), [NOTICE](NOTICE) and
[THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt) (also shipped in the jar under `META-INF`).
MSR2 is part of the same Apache-2.0 codebase: there is no separate grant to revoke later. That is a
deliberate choice while the project is building adoption; a paid/closed split would have to start
from a future, separately written component, not from code already released here.

