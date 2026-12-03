# ModernOPT technical documentation

This file keeps the detailed behaviour, benchmark methodology, compatibility notes, build
instructions and credits. The short overview lives in [README.md](README.md).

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
| Shadow map resolution | 512, 1024, 2048, 4096 | Absolute size of the shader pack's shadow map, independent of the render scale. |
| Dynamic shadow skip | On / Off (default off) | Derive the shadow update interval from the measured FPS. The manual interval is ignored while on. |
| Shadow updates target | 30-144 per second (default 60) | Desired shadow-map rebuilds per second; the actual rate cannot exceed the frame rate. |
| Frame generation | On / Off (default off) | Insert in-between frames interpolated from the previous and current real colour, depth and MSR2 vectors. The HUD and hand stay at the real-frame rate. |
| Frames per real frame | 2x / 3x / 4x (default 2x) | Displayed frames per real world render. The effective rate is capped by the monitor refresh and the measured real render cost. |
| Minimum real FPS | 40-120 (default 40) | Force generation off below 40 real FPS. The value can be raised, never lowered. |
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
SSAA turns MSR off. With a shader pack active, ModernOPT disables its own projection
jitter and lets the pack's temporal filter drive sub-pixel jitter; MSR still reprojects the
pack's output and upscales it. MSAA is also forced off in MSR mode and that is logged once.

### MSR2

`MSR2` is the newest upscaler in ModernOPT. It uses camera reconstruction for the static world and
per-entity screen-space motion vectors for moving entities, with an output-resolution history and
an RCAS sharpen pass.

**0.8.5 quality path:** the current frame is reconstructed at output resolution with the same
Lanczos-2 shader FSR 1 uses, then accumulated in an output-resolution history with per-entity
motion vectors and RCAS. With the pack's TAA owning sub-pixel jitter and the control matched on
Lanczos-2 and RCAS 50, MSR2 is statistically tied with FSR 1: SSIM +0.1 %, MAE -0.6 %, sharpness
within 0.1 %, overshoot -2 to -4 %, at about 3 % lower mean FPS. That is the honest TAA-on result:
the temporal pass stabilises the image but does not invent detail. The **Standard Quality 67 %**
preset keeps history 0.60 and RCAS 60; the tables below use the matched RCAS 50 control so the
comparison is like-for-like.

**0.8.3+ jitter mode (TAA off, 67 %):** `msr2.packTaa=false` lets MSR2 own the R2 sub-pixel jitter.
The **Quality 67 % jitter preset** sets MSR2, Lanczos-2, history 0.70, RCAS 80 and 67 % scale.
Disable TAA in the shader pack first; otherwise both stages jitter the same frame. Against the
matched FSR 1 + Lanczos-2 + RCAS 50 control on a 1°/tick pan with the camera held for 10 ticks,
averaged over four R2 phases: SSIM 0.905 vs 0.864 (+4.7 %), MAE 0.0178 vs 0.0215, sharpness ratio
0.886 vs 0.889, overshoot 0.0020 vs 0.0055, 166 vs 171 FPS, 1 % low 129 vs 138 (one phase had a
single 13.9 ms hitch; the other three were 133-136). After a 20-tick settle: SSIM 0.907 vs 0.867
(+4.5 %), MAE 0.0175 vs 0.0212, sharpness 0.885 vs 0.886, 166 vs 171 FPS, 1 % low 136 vs 134.
The 10-tick phase spread is tight (SSIM 0.902-0.908), so the gain is stable across R2 phases. A fixed jitter offset is neutral (SSIM ratio 1.004), so the gain comes
from the animated R2 sequence, not from the Lanczos base. The first frames after an abrupt stop
can still show history lag; the 10-tick and 20-tick measurements are stable. This mode is opt-in.
With pack TAA on, keep `packTaa=true` and use the standard Quality 67 % preset.

**Whole-window note (0.8.0+):** with a shader pack, whole-window uses two layers. The world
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
  takes priority. With whole-window + a shader pack the world keeps the temporal path and the HUD
  is a separate layer; without a shader pack whole-window uses the spatial path.
- FXAA is not applied on the MSR2 path; RCAS is the only post filter. Use FSR 1 or MSR if FXAA is
  required.
- Without a shader pack MSR2 applies an R2 sub-pixel jitter and samples the history on the
  unjittered output grid, so accumulated samples do not drift by the difference between jitter
  phases. With a shader pack the pack's TAA owns jitter and MSR2 starts from a stable, unjittered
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
- Shader-pack integration: shadow viewports are preserved. If the pack does not expose its depth texture,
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

### Frame generation

Frame generation is available as an opt-in feature. It uses the same output-resolution world image
and scene depth that MSR2 already produces, so it works with FSR 1, MSR and MSR2; the MSR2 path is
the best one because its per-entity motion vectors shift moving objects on interpolated frames.

**What happens:** every game frame still renders the world normally, so chunk uploads, shadows and
entity animation keep their normal cadence. Two completed real frames are kept with their colour,
depth and camera pose. At presentation time one or more in-between frames are reconstructed by
reprojecting both real frames into the intermediate camera pose and blending them with the MSR2
entity motion vectors. The HUD and first-person hand are **not** interpolated: generated frames use
the current real frame's interface and hand pixels, identified by comparing the finished frame
with the clean world image. Text, the crosshair and the held item therefore stay sharp and stable.

**Scheduling:** up to N-1 in-between frames are presented per real frame, where N is the configured
multiplier (2-4). Generation is forced off below **40 real FPS**; the setting can raise that floor
but never lower it. It is also skipped when there is no completed history, in menus, when paused,
or when the real frame rate plus the requested multiplier would exceed the monitor refresh rate.
The real frame itself is always presented. The generated frames add latency because the current
real frame waits for them; this is the usual interpolation trade-off, not a zero-latency
reprojection.

Frame generation follows the active presentation path. With whole-window on (the default), it keeps
the scaled main target: generated frames are reconstructed at the internal world resolution and the
HUD and hand are composited from the current real frame at the same scale, so they stay stable
without forcing a native-resolution target. With whole-window off, generated frames use the native
world-only target and the HUD/hand stay native; that path is more expensive below 100 % scale.
It works at 100 % scale too: ModernOPT keeps an off-screen world target when generation is enabled.
MSR2 with an Iris pack keeps the world-only path because its HUD is rendered into a separate
temporal UI layer; FSR 1, MSR, Bilinear, Nearest and Soft use the faster whole-window path.

Limitations are deliberate and documented:

* moving entities are approximate boxes, not per-pixel vectors; particles, translucency and
  animated water fall back to the current frame,
* generated frames add GPU and presentation cost; the feature cannot repair a low base frame
  rate, and below 40 FPS it is disabled,
* generation needs a full extra frame of refresh headroom. At 138 real FPS on a 144 Hz display
  there is only ~4 % headroom, so the mod stays at 138 instead of adding irregular one-off frames.
  Lower the base frame rate or use a higher-refresh display if you want a full 2x,
* 2x is the quality sweet spot. 3x/4x need a high-refresh display and a base rate at or below
  refresh/3 or refresh/4; they cannot push the presented rate above the monitor,
* the benchmark log now reports both the game frame rate (`avgFps`) and the presented frame rate
  (`displayedFps`), because generated frames do not increase Minecraft's own game FPS counter.

Config keys are under `[framegen]`: `enabled`, `multiplier` (2-4), `minBaseFps` (40-120),
`debugOverlay` and `reportDisplayedFps`. The last one is on by default: ModernOPT reports the
presented frame rate through `Minecraft#getFps`, so Sodium Extra, the F3 screen and the ModernOPT
overlay show the generated rate while frame generation is active. Turn it off to keep every FPS
display on the real game frame rate. The benchmark JSON always contains both `avgFps` (game) and
`displayedFps` (presented).

Loading and settings changes are kept cheap: the two frame-generation shaders are only compiled
when the feature is enabled, and the large history/presentation targets are kept across world
loads, shader reloads and option changes instead of being destroyed and reallocated. Closing the
options screen only rebuilds shader programs when they are missing, broken, or when frame
generation was just enabled and its passes have not been compiled. Menus, the pause/save screen and
inactive windows never generate frames.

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
  every consumer (HUD, screens, the shader pack) sees the same small frame.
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

* **Settings integration** - the video settings integration gets a **ModernOPT** page that opens
  the full options screen, plus a native **Settings** page with the common options. The integration
  is a compile-only dependency: its classes are only touched by the optional adapter, so the mod
  still starts normally when the integration is absent.
* **Shader packs** - supported. A pack sizes its gbuffer and depth targets from
  `Minecraft#getMainRenderTarget()`, so both the field swap and the advanced redirect scale the
  whole shader pipeline, not just the vanilla world pass. While a pack is active MSAA is forced off
  (the pack owns its multisampled buffers); render scaling, the upscaler and FXAA still apply. The
  scaled target exposes its own depth version counter through the `Blaze3dRenderTargetExt`
  methods, so depth stays correct when the game switches between the vanilla and the scaled
  target, including after a resize.
  The pack also drives the GL viewport itself for its shadow map and its half-resolution composite
  passes, and vanilla rebinds the world target afterwards without resetting it; the scaled target
  therefore re-applies its own viewport whenever it is bound (and rejects window-sized viewports
  while it is the draw target), otherwise entities and the first-person hand are rasterised for
  the window size and clipped out of view. The scaled target runs the vanilla
  `RenderTarget#bindWrite` first and only then redirects to its multisampled buffers, which keeps
  the pack's gbuffer shaders (including the entity pass) enabled while the world is scaled.
  Pack detection is reflective, so the pack is optional and nothing is compiled against it.
* **Fabulous graphics** - MSAA is skipped (it needs a single-sampled depth buffer); render
  scaling itself still works.

## Limitations (honest list)

* MSAA is disabled while a shader pack is active; the pack brings its own antialiasing.
* SSAA is also disabled while a shader pack is active. A 2x target followed by a switch back can
  leave the pack with stale post-chain targets and silently vanilla-looking output; the setting is
  turned off with one log message. Use SSAA without a pack.
* A shader pack owns its lighting pipeline, so effects it computes at internal resolution
  (shadows, SSAO, reflections) are also at internal resolution. That is the point of the feature,
  but it means very low scales soften those effects too.
* The upscalers are presentation filters. They cannot recover detail that was never rendered,
  which is why FSR 1 looks best at 67-85 % scale.
* MSR uses camera-reconstructed motion vectors only. MSR2 adds per-entity screen-space boxes for
  moving mobs and players; particles, translucent entities and per-vertex deformation still have no
  per-pixel vectors, so their edges can soften. The boxes are depth-gated but approximate; small
  items, arrows and XP orbs are deliberately left to the reactive mask. Frame generation is not
  implemented.
  Under a shader pack, depth is read from the pack's gbuffer when the pack exposes it. MSR falls
  back to rotation-only reprojection for that frame and logs a warning once; MSR2 uses the scaled
  target's depth instead.
* Under a heavy shader pack, MSR and MSR2 cannot make the pack's fixed full-resolution passes
  cheaper. The pack's shadow map, composite and post chain keep the GPU busy even at 25 %
  render scale; the upscaler only scales the gbuffer/world pass. Reaching a much higher frame rate
  can therefore require lowering the pack's shadow or post settings, not just the render scale.
* The status overlay is hidden while the F3 debug screen is open, because both use the top-left
  corner; F3 already reports the frame rate.

## Testing

The methodology and the state suffixes are in [TESTING.md](TESTING.md). `runClient` is a normal dev
client; `runBench` is the explicit benchmark entry point. The numbers below are from the 0.8.3
renderer, which is unchanged in the 0.8.4/0.8.5 cleanup builds apart from screenshot and viewport
state fixes; they were measured on one machine and one scene: RTX 5060 Ti 16 GB / Ryzen 7 7800X3D, 1920x1080, a standard
shader pack, render distance 16, frozen time and weather, static camera, 2048 shadow map. Each
scale runs in its own process so a target resize cannot leak into the next sample. FPS uses a
60-tick warmup and 80-tick sample. Quality uses the same run with world animation frozen, so
cloud and foliage phase do not dominate SSIM; the native reference is the same-run 100 %
screenshot. The core and jitter rows use shadow interval 2; the shadow is held on alternate
frames but stays stable.

### Core scale sweep

| Mode | Mean FPS | 1% low |
| --- | ---: | ---: |
| Native, 100 % | 79 | 73 |
| FSR 1 + Lanczos-2 + RCAS 50, 42 % | 229 | 188 |
| MSR2 + Lanczos-2 + RCAS 50, 42 % | 221 | 191 |
| FSR 1 + Lanczos-2 + RCAS 50, 50 % | 211 | 181 |
| MSR2 + Lanczos-2 + RCAS 50, 50 % | 205 | 177 |
| FSR 1 + Lanczos-2 + RCAS 50, 67 % | 175 | 157 |
| MSR2 + Lanczos-2 + RCAS 50, 67 % | 170 | 154 |
| FSR 1 + Lanczos-2 + RCAS 50, 77 % | 156 | 139 |
| MSR2 + Lanczos-2 + RCAS 50, 77 % | 152 | 140 |

Both upscalers use the same Lanczos-2 base and the same RCAS 50; the shader pack's TAA owns
sub-pixel jitter, so MSR2 does not add its own. At every scale MSR2 is 2.6-3.5 % slower in mean
FPS. At 42 % it wins the 1% low (191 vs 188); at 50 and 67 % it is 2-4 % behind; at 77 % the two
are within 1 %. The 1% low excludes the screenshot frame and pauses while the window is inactive.
The 42 % FPS row comes from an additional normal-scene run; quality was measured at 50/67/77 % on
the frozen scene, and the shared scales matched the normal-scene run within noise. Absolute FPS
depends on GPU state; compare rows from this run, not older releases.

### Upscaler quality

The harness measures every state against a native `BILINEAR-100!shadow2` screenshot from the same
run. The ROI is the central world area (`x = 8..92 %`, `y = 32..82 %`), so HUD, hand and sky do not
dominate. Higher sharpness is not automatically better; SSIM/MAE show whether the detail is real,
and `overshoot` shows how often sharpening invented contrast outside the native neighbourhood.
These rows use the frozen world described above.

| Scale | Mode | SSIM | MAE | Sharpness ratio | Overshoot |
| ---: | --- | ---: | ---: | ---: | ---: |
| 100 | Native | 1.000 | 0.000 | 1.000 | 0.000 |
| 50 | FSR 1 + L2 + RCAS 50 | 0.8588 | 0.0217 | 0.813 | 0.0091 |
| 50 | MSR2 + L2 + RCAS 50 | 0.8599 | 0.0216 | 0.813 | 0.0087 |
| 67 | FSR 1 + L2 + RCAS 50 | 0.9045 | 0.0169 | 0.900 | 0.0032 |
| 67 | MSR2 + L2 + RCAS 50 | 0.9053 | 0.0168 | 0.900 | 0.0031 |
| 77 | FSR 1 + L2 + RCAS 50 | 0.9236 | 0.0147 | 0.939 | 0.0029 |
| 77 | MSR2 + L2 + RCAS 50 | 0.9244 | 0.0146 | 0.938 | 0.0028 |

With the same spatial base and RCAS strength, MSR2 is statistically tied: SSIM +0.1 %, MAE
-0.6 %, sharpness within 0.1 %, overshoot -2 to -4 %. The quality rise with scale is the main
effect: 50 % reaches 0.86 SSIM, 67 % 0.905 and 77 % 0.924. 67 % is the knee; 77 % buys about
2 % more SSIM than 67 % for 11 % less mean FPS. The full JSON ranking is under `quality.ranking`;
see [TESTING.md](TESTING.md#upscaler-quality-metrics).

### Jitter mode

With TAA disabled in the pack and `msr2.packTaa=false`, MSR2 owns the R2 jitter. The control is
FSR 1 + Lanczos-2 + RCAS 50; MSR2 uses Lanczos-2, history 0.70 and RCAS 80 at 67 %. The camera pans
at 1°/tick and is held for 10 or 20 ticks before the end screenshot; the 10-tick row averages four
R2 phases.

| Config | SSIM | MAE | Sharpness ratio | Overshoot | FPS | 1% low |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| FSR 1 + RCAS 50, hold 10 | 0.8645 | 0.0215 | 0.889 | 0.0055 | 171 | 138 |
| MSR2 + RCAS 80, hold 10, 4 phases | 0.9050 | 0.0178 | 0.886 | 0.0020 | 166 | 129 |
| FSR 1 + RCAS 50, hold 20 | 0.8674 | 0.0211 | 0.886 | 0.0050 | 171 | 134 |
| MSR2 + RCAS 80, hold 20 | 0.9068 | 0.0175 | 0.885 | 0.0020 | 166 | 136 |

MSR2 gains +4.5-4.7 % SSIM at matched sharpness, cuts MAE by 17 % and overshoot by 60-64 %, and
costs 2.9 % mean FPS. The 10-tick 1% low is dragged down by one phase's single 13.9 ms hitch
(the other three phases were 133-136); hold 20 is 136 vs 134. The 10-tick phase spread is
0.902-0.908, so the result is stable across R2 phases. A fixed jitter offset is neutral (SSIM ratio
1.004), so the gain comes from the animated sequence, not the base kernel. The mode requires TAA
off in the pack; with pack TAA on, keep `packTaa=true` and use the standard preset.

### Dynamic shadow skip

Target 60 updates/s, 80-tick warmup and sample:

| Scene | FPS | Interval | Actual updates/s | Held |
| --- | ---: | ---: | ---: | ---: |
| Native, 100 % | 75 | 1.25 | 60.0 | 27.8 % |
| FSR 1, 50 % | 233 | 3.75 | 62.1 | 72.4 % |

The interval stayed fixed through both samples. The FSR 1 held share is 72.4 % against a
theoretical 73.3 % for interval 3.75. A 0.25-frame step is adopted only when the current rate is
more than 12 % off target, and small changes reuse the held map instead of forcing a redraw. At
30/s the longest hold is about 33 ms, at 60/s about 17 ms, at 144/s about 7 ms, so the scheduler
does not create long freezes. The actual rate cannot exceed the frame rate, and camera/caster/time
checks can force extra draws.

### Frame cost

`-PbenchProfile` adds about 1 ms of query/readback, so use it for the split, not for throughput.
On this 1080p scene the frame is GPU-bound: the world pass, the shadow map and the pack's
full-resolution composite dominate; the upscaler itself is a small part. Lowering the render scale
cuts the pixel-bound terrain cost but leaves the shadow map and the pack's fixed costs in place,
which is why 50 % does not reach twice the native frame rate.

Correctness checks: correct depth (no holes or LODs over the world), native HUD in world-only mode,
HUD at the internal world resolution in whole-window mode, first-person hand and nearby entities in
place under an active shader pack, no OpenGL errors on resize or pack reload, and MSR2 history
convergence without a moving residual. Motion runs (`!pan2`, `!walk`) are inspected for trails on
mobs, flowers and contraptions.

## Configuration

`config/modernopt-client.toml` (created on first launch), or the in-game screen:

* `Options -> ModernOPT` on NeoForge's mod list, or
* `Video Settings -> ModernOPT` in the settings integration (the full screen or the native `Settings` page), or
* the `F10` keybind (in game).
* `F9` cycles the upscaler in game and shows the new mode in the action bar. Use it when a menu
  pauses the world or to compare filters without leaving the game.

The full screen is split into **Upscaling**, **Anti-aliasing**, **Frame generation** and **Shadows**
tabs. Closing the
screen rebuilds ModernOPT's shader programs from the current resource tree and resets the temporal
histories, so an upscaler or Lanczos change applies without F3+T. A shadow-map resolution change
also reloads the shader pack once. Every effective upscaler change is logged as
`[ModernOPT] upscaler old -> new`; if that line does not appear when switching in a menu, the menu
did not apply the option and `F9` can be used to verify the renderer directly.

`renderScale.dynamicMovingResolution` lowers the configured internal resolution by 15% while the
camera is moving or looking around (for example 70% -> 60%) and restores it after a short
stillness period. The percent is rounded to a whole number.

### Whole-window presentation

Since 0.8.0 whole-window presentation is the default mode. With a shader pack it splits the
frame into two layers:

* **World layer**: the world, hand, weather and the pack's composite render into a small target. MSR2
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

Two implementation details: the shader pack cancels vanilla's hand pass, so the hand is drawn by ModernOPT
into the world target, and the viewport repair also covers the small main target (a window-sized
viewport leaking onto it produced floating geometry fragments).

### Shadow map resolution

Shader packs commonly hardcode their shadow map size (for example a `shadowMapResolution`
constant of 2048), and that size is independent of the render scale: a 50 % world still pays for a
2048x2048 shadow pass. `shadows.shadowMapResolution` overrides it with 512, 1024, 2048 or 4096.

The override is applied in two places so the buffer and the shader math never disagree:

* `ShadowRenderTargets` is constructed with the configured resolution (a shader-pack mixin), which
  sizes the depth texture, the colour buffers and the shadow viewport;
* the `shadowMapResolution` constant in the pack source is rewritten while the pack is
  preprocessed, so texel offsets, PCF taps and blur radii match the real map.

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
sampling the previous map. The shadow lookup matrix stays anchored to the frame that drew the map:
the shader pack rebuilds it from the drawn camera and translates it by the current camera delta
after the shadow-map snap.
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

The pack clears the depth-source framebuffer directly and clears every custom image at the start of
each level frame, before the shadow pass. The depth clear is suppressed through the level-start
window, with the resolved `GlFramebuffer#getId` as a fallback; if neither is available, the hold
disables itself instead of flickering. While the pack compiles the shadow programs, the hold
records which custom images those programs declare (for example a voxel or reflection image). Only
those images are kept on a reused frame; images the shadow pass does not write are still cleared
normally, which avoids stale contents and black patches. The shadow composite chain is re-run on
held frames when at least one such image exists, so packs that derive composite outputs from the
shadow map stay current. If the pack stopped tagging its shadow clear passes, the hold also disables
itself with a single warning.

The full profile line reports both the drawn-frame cost and the amortized value, and the overlay
shows `shadows held N/M (%) i=N`. With interval 1 the pass is still timed and counted as drawn.

### Light update interval

`lighting.updateInterval` (1-8, default 2) and the **Light update interval** slider batch the
client light engine's queued work. Vanilla calls `ClientLevel#pollLightUpdates` and
`LevelLightEngine#runLightUpdates` on every world frame; ModernOPT runs both on one frame out of
every N. This does not reduce the total light work, but it touches the light engine less often and
keeps large block changes from spreading that work across every frame. The queue is drained on the
next due frame, so newly placed or broken blocks can keep their old light for up to N frames.

The 16x16 lightmap texture is a separate path with its own `lighting.lightmapInterval` setting
(1-16 frames, default 2). Vanilla rebuilds the lightmap only when `LightTexture#tick` marks it
dirty, about 20 times a second; the interval adds a frame budget on top of that. A dirty update
that lands on a skipped frame stays pending and is applied on the next due frame, so changes are
delayed rather than lost. 1 lets every dirty update through. The light engine controls block/sky
light propagation and the resulting chunk lighting. Set either interval to 1 to restore vanilla
every-frame behaviour. Very large changes (explosions, mass fill/clear) can still produce a larger
batch on the due frame; raise the interval only if that trade-off is acceptable.

### Particle render distance

`particles.renderDistance` (8-256 blocks, default 64) and the **Particle render distance** slider
skip particles whose position is farther from the camera than the configured distance. The check
runs at the particle submission call, before `Particle#render` builds vertices, so a culled particle
costs only a position read and a squared-distance compare. It uses raw particle coordinates through
an accessor, not `getPos()`, so it does not allocate a `Vec3` per particle.

The setting is client-side only. It does not change server-side particle spawning, simulation,
counts or hit effects; it only stops distant particles from being submitted to the GPU. Particles
that are already outside the view frustum are unaffected. The default of 64 blocks keeps visible
atmosphere and combat effects while cutting the vertex load of large explosions, farms and weather
scenes; lower it to 32 for a noticeable saving in particle-heavy areas, or raise it to 128-256 if
long-range effects matter more than the particle pass cost.

The wrap is applied to both `ParticleEngine.render` overloads and works alongside Sodium and Iris.
It is disabled when the mod's master switch is off, so vanilla behaviour is restored immediately.

## Building

Requires JDK 21.

```bash
gradle build
```

The jar lands in `build/libs/modernopt-<version>.jar`. The optional settings-integration dependency
is downloaded at build time only; the build task unpacks its nested API jar so the adapter can be
compiled against it. The included GitHub Actions workflow does exactly this on every push and
uploads the jar as an artifact.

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

