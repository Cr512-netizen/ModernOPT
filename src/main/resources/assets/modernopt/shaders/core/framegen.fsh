#version 150

// Frame generation shader.
//
// Two modes:
//   0 - composite the finished world frame with the native HUD and hand layers.
//   1 - reconstruct a world frame from the last two real frames and the current
//       camera pose (extrapolation). The output is world only; the native UI and
//       hand are composited by mode 0 after the hand/HUD passes have run.
//
// The world is reconstructed from the source depth buffer, projected through the
// target view-projection, and sampled from the source colour. The newest source
// wins; the older frame fills areas the newest one cannot see (disocclusion).
// MSR2 entity motion vectors shift the entity samples in the direction of their
// last real motion.

uniform sampler2D PrevColor;
uniform sampler2D CurColor;
uniform sampler2D PrevDepth;
uniform sampler2D CurDepth;
uniform sampler2D Motion;
uniform sampler2D Ui;
uniform sampler2D Viewmodel;

uniform mat4 PrevInvVP;
uniform mat4 CurInvVP;
uniform mat4 MidVP;
uniform vec4 Params; // x = mode, y = depth threshold, z = hand lock, w = motion scale
uniform vec4 Valid;  // x = motion, y = ui, z = viewmodel, w = depth

in vec2 texCoord;
out vec4 fragColor;

vec3 withUi(vec3 color, vec2 uv) {
    // The HUD and hand layers are rendered with the game's normal
    // SRC_ALPHA/ONE_MINUS_SRC_ALPHA blend into a transparent target, so their
    // stored RGB is already premultiplied. Use an over-composite, not a second
    // multiplication by alpha.
    vec4 ui = texture(Ui, uv);
    float uiAlpha = clamp(ui.a * Valid.y, 0.0, 1.0);
    color = color * (1.0 - uiAlpha) + ui.rgb;
    vec4 viewmodel = texture(Viewmodel, uv);
    float viewmodelAlpha = clamp(viewmodel.a * Valid.z, 0.0, 1.0);
    color = color * (1.0 - viewmodelAlpha) + viewmodel.rgb;
    return color;
}

// Minimum of a 2x2 depth neighbourhood. Depth is 0 at the near plane and 1
// at the far plane/sky, so the minimum favours the foreground. A single tap on
// a silhouette edge may land on the background while the pixel is mostly
// foreground (or vice versa), smearing the wrong layer across the edge;
// dilation confines the error to a ~1px foreground dilation instead. Sky
// (~1.0, the maximum) is naturally ignored unless every tap is sky, in which
// case the caller's validity check still rejects it. No new uniforms: the
// texel size comes from textureSize().
float dilatedDepth(sampler2D depthSource, vec2 uv) {
    vec2 texel = 1.0 / vec2(textureSize(depthSource, 0));
    float d0 = texture(depthSource, uv).r;
    float d1 = texture(depthSource, clamp(uv + vec2(texel.x, 0.0), 0.0, 1.0)).r;
    float d2 = texture(depthSource, clamp(uv + vec2(0.0, texel.y), 0.0, 1.0)).r;
    float d3 = texture(depthSource, clamp(uv + texel, 0.0, 1.0)).r;
    return min(min(d0, d1), min(d2, d3));
}

// Projects a source pixel into the target camera and returns the colour. The
// source depth at the same screen position is an approximation of the target
// depth; it is exact for rotation and close enough for the small translation
// between two real frames.
vec4 reproject(sampler2D colorSource, sampler2D depthSource, mat4 sourceInverseVP,
        vec2 uv, vec2 motion, float motionScale, float depthThreshold, out float confidence) {
    float depth = dilatedDepth(depthSource, uv);
    confidence = 0.0;
    if (depth <= 0.000001 || depth >= 0.999999) {
        return vec4(0.0);
    }

    vec4 sourceClip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 worldH = sourceInverseVP * sourceClip;
    vec3 world = worldH.xyz / worldH.w;

    vec4 targetClip = MidVP * vec4(world, 1.0);
    if (abs(targetClip.w) < 1.0e-6) {
        return vec4(0.0);
    }
    vec2 targetUv = targetClip.xy / targetClip.w * 0.5 + 0.5;
    targetUv += motion * motionScale;

    if (targetUv.x < 0.0 || targetUv.x > 1.0 || targetUv.y < 0.0 || targetUv.y > 1.0) {
        return vec4(0.0);
    }

    // Dilated target tap: a lone background texel inside a mostly-foreground
    // footprint must not veto an otherwise consistent reprojection.
    float targetDepth = dilatedDepth(depthSource, clamp(targetUv, 0.0, 1.0));
    float tolerance = max(0.002, depthThreshold * max(depth * depth, 0.01));
    if (targetDepth <= 0.000001 || targetDepth >= 0.999999
            || abs(targetDepth - depth) > tolerance * 4.0) {
        // The reprojected pixel crossed a silhouette; let the other source or
        // the fallback handle it instead of stretching the foreground.
        confidence = 0.25;
    } else {
        confidence = 1.0;
    }
    return texture(colorSource, targetUv);
}

void main() {
    vec2 uv = texCoord;
    int mode = int(Params.x + 0.5);

    if (mode == 0) {
        // Presentation pass: the main colour already contains the real or the
        // generated world. Add the native HUD and hand layers without warping.
        vec3 color = texture(CurColor, uv).rgb;
        fragColor = vec4(withUi(color, uv), 1.0);
        return;
    }

    // Interpolation between the two real source frames.
    float t = clamp(Params.z, 0.0, 1.0);
    vec4 motionSample = texture(Motion, uv);
    vec2 motion = motionSample.xy * Valid.x * step(0.5, motionSample.z);
    vec3 prevRgb = texture(PrevColor, uv).rgb;
    vec3 curRgb = texture(CurColor, uv).rgb;
    vec3 fallback = mix(prevRgb, curRgb, t);
    // Clamp chroma excursion on the disocclusion fallback: blending two
    // unrelated hues (e.g. red foreground over blue background) invents a
    // fringe colour present in neither source. Limit the blend's chroma to the
    // stronger of the two sources' chroma; luma still interpolates normally.
    // When the sources agree this is a no-op.
    {
        vec3 lumaWeights = vec3(0.299, 0.587, 0.114);
        vec3 chromaM = fallback - dot(fallback, lumaWeights);
        float chromaLen = length(chromaM);
        float chromaMax = max(length(prevRgb - dot(prevRgb, lumaWeights)),
                length(curRgb - dot(curRgb, lumaWeights)));
        if (chromaLen > chromaMax && chromaLen > 1.0e-6) {
            fallback = dot(fallback, lumaWeights) + chromaM * (chromaMax / chromaLen);
        }
    }
    float scale = max(Params.w, 1.0);

    float currentConfidence;
    vec4 currentSample = reproject(CurColor, CurDepth, CurInvVP, uv,
            motion * (1.0 - t), scale, Params.y, currentConfidence);
    float previousConfidence;
    vec4 previousSample = reproject(PrevColor, PrevDepth, PrevInvVP, uv,
            -motion * t, scale, Params.y, previousConfidence);

    vec3 world;
    if (currentConfidence > 0.75 && previousConfidence > 0.75) {
        world = mix(previousSample.rgb, currentSample.rgb, t);
    } else if (currentConfidence > 0.75) {
        world = currentSample.rgb;
    } else if (previousConfidence > 0.75) {
        world = previousSample.rgb;
    } else {
        world = fallback;
    }

    // The current real frame is a complete vanilla frame (world + hand + HUD).
    // Compare it with the clean world: pixels that differ are the interface and
    // the hand, and those are kept at the current real-frame rate rather than
    // being interpolated. This avoids ghosted text and a warped viewmodel.
    // NOTE: no temporal hysteresis on uiMask on purpose -- this is a single
    // pass with no previous-mask history, so hysteresis would need a new
    // target/uniform; the smoothstep band above already debounces flicker.
    vec3 finalFrame = texture(Ui, uv).rgb;
    vec3 cleanWorld = texture(Viewmodel, uv).rgb;
    float uiDifference = max(max(abs(finalFrame.r - cleanWorld.r),
            abs(finalFrame.g - cleanWorld.g)), abs(finalFrame.b - cleanWorld.b));
    float uiMask = smoothstep(0.006, 0.030, uiDifference);
    fragColor = vec4(mix(world, finalFrame, uiMask), 1.0);
}
