#version 150

// HiZ depth linearize copy.
// Input : scene depth buffer, EITHER standard (0 near, 1 far) or reversed (1 near,
// 0 far) as selected by DepthReversed. Iris packs write reversed depth (near = 1.0,
// GL_GREATER); vanilla/Sodium world targets are standard.
// Output: linear 0..1 into R32F (max pyramid level 0). Alpha stays 1.0.
//
// The convention normalize runs FIRST: reversed raw is mapped to standard
// (1.0 - raw) so every rule below sees standard depth. NaN/Inf -> 1.0, sky (1.0)
// -> 1.0 (reversed sky 0.0 normalizes to 1.0 first), translucent writes 1.0 only
// when the depth value itself is sky. FP16 colour is irrelevant; only depth is read.
// MSAA must be resolved before this pass (single-sampled depth only).

uniform sampler2D InputSampler;
uniform vec2 NearFar;
uniform float DepthReversed;

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float raw = texture(InputSampler, texCoord).r;
    // Normalize to the standard convention before anything else. Reversed near (~1.0)
    // becomes standard near (~0.0); reversed sky (0.0) becomes standard sky (1.0).
    // NaN stays NaN through the subtract and is caught by the range check below.
    float d = (DepthReversed > 0.5) ? 1.0 - raw : raw;
    // NaN fails every comparison, Inf falls outside [0,1]; both -> far.
    if (!(d >= 0.0 && d <= 1.0)) {
        d = 1.0;
    }
    float linearDepth;
    if (d >= 1.0) {
        linearDepth = 1.0;
    } else {
        float near = max(NearFar.x, 0.001);
        float far = max(NearFar.y, near + 0.001);
        // OpenGL perspective depth 0..1 -> linear 0..1 (0 = near, 1 = far).
        linearDepth = (2.0 * near) / (far + near - (2.0 * d - 1.0) * (far - near));
        linearDepth = clamp(linearDepth, 0.0, 1.0);
    }
    // Alpha must stay 1.0 so blending/state after the pass is unchanged.
    fragColor = vec4(linearDepth, 0.0, 0.0, 1.0);
}
