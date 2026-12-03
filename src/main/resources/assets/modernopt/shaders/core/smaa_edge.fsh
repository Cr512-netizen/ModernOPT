#version 150

// SMAA 1x edge detection, with luma and optional depth edges.
//
// Java-facing contract:
//   sampler InputSampler  - colour texture
//   sampler DepthSampler  - scene depth texture
//   InputSize             - colour/output size in pixels
//   DepthSize             - depth texture size in pixels
//   Params.x              - depth threshold (relative)
//   Params.y              - depth valid flag (0 = never sample depth)
//   Params.z              - luma threshold
//   Params.w              - unused
//
// Output (RGBA8):
//   R = horizontal edge flag (the boundary varies along the vertical axis)
//   G = vertical edge flag   (the boundary varies along the horizontal axis)
//   B = internal blend-side data, packed as (sideH + 2 * sideV) / 3
//   A = unused (left at 1.0; render targets commonly mask alpha writes)
//
// sideH: 0 = blend toward north/up,  1 = blend toward south/down
// sideV: 0 = blend toward west/left, 1 = blend toward east/right
//
// Depth may be standard (0 near, 1 far) or reversed (1 near, 0 far). Depth is
// compared as a relative magnitude, and both 0 and 1 are treated as clear /
// background values so a sky pixel cannot produce an edge against itself.

uniform sampler2D InputSampler;
uniform sampler2D DepthSampler;
uniform vec2 InputSize;
uniform vec2 DepthSize;
uniform vec4 Params;

in vec2 texCoord;
out vec4 fragColor;

float luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

bool validDepth(float d) {
    // 0.0 is the clear value for reversed depth, 1.0 for standard depth.
    return d > 1.0e-6 && d < 1.0 - 1.0e-6;
}

// Symmetric relative difference, valid for both depth conventions.
float relativeDepthDelta(float a, float b) {
    if (!validDepth(a) || !validDepth(b)) {
        return 0.0;
    }
    float largest = max(abs(a), abs(b));
    return abs(a - b) / max(largest, 1.0e-5);
}

void main() {
    vec2 uv = texCoord;
    vec2 texel = 1.0 / max(InputSize, vec2(1.0));
    vec2 depthTexel = 1.0 / max(DepthSize, vec2(1.0));

    vec3 cC = texture(InputSampler, uv).rgb;
    vec3 cN = texture(InputSampler, uv + vec2(0.0, -texel.y)).rgb;
    vec3 cS = texture(InputSampler, uv + vec2(0.0,  texel.y)).rgb;
    vec3 cW = texture(InputSampler, uv + vec2(-texel.x, 0.0)).rgb;
    vec3 cE = texture(InputSampler, uv + vec2( texel.x, 0.0)).rgb;

    float lC = luma(cC);
    float lN = luma(cN);
    float lS = luma(cS);
    float lW = luma(cW);
    float lE = luma(cE);

    float deltaN = abs(lC - lN);
    float deltaS = abs(lC - lS);
    float deltaW = abs(lC - lW);
    float deltaE = abs(lC - lE);

    float lumaThreshold = max(Params.z, 0.0);
    bool lumaH = max(deltaN, deltaS) > lumaThreshold;
    bool lumaV = max(deltaW, deltaE) > lumaThreshold;

    // Depth reads are gated by Params.y. Do not touch DepthSampler at all when
    // Java reports that no usable depth texture is bound for this frame.
    float dC = 0.0;
    float dN = 0.0;
    float dS = 0.0;
    float dW = 0.0;
    float dE = 0.0;
    float relN = 0.0;
    float relS = 0.0;
    float relW = 0.0;
    float relE = 0.0;
    bool depthH = false;
    bool depthV = false;

    if (Params.y > 0.5) {
        dC = texture(DepthSampler, uv).r;
        dN = texture(DepthSampler, uv + vec2(0.0, -depthTexel.y)).r;
        dS = texture(DepthSampler, uv + vec2(0.0,  depthTexel.y)).r;
        dW = texture(DepthSampler, uv + vec2(-depthTexel.x, 0.0)).r;
        dE = texture(DepthSampler, uv + vec2( depthTexel.x, 0.0)).r;

        float depthThreshold = max(Params.x, 1.0e-5);

        relN = relativeDepthDelta(dC, dN);
        relS = relativeDepthDelta(dC, dS);
        relW = relativeDepthDelta(dC, dW);
        relE = relativeDepthDelta(dC, dE);

        depthH = relN > depthThreshold || relS > depthThreshold;
        depthV = relW > depthThreshold || relE > depthThreshold;
    }

    bool edgeH = lumaH || depthH;
    bool edgeV = lumaV || depthV;

    // Pick the side with the larger combined luma/depth discontinuity. The
    // blend pass uses this to mix toward the neighbour that differs most.
    float sideH = (deltaS + relS) > (deltaN + relN) ? 1.0 : 0.0;
    float sideV = (deltaE + relE) > (deltaW + relW) ? 1.0 : 0.0;

    float code = sideH + 2.0 * sideV;
    fragColor = vec4(edgeH ? 1.0 : 0.0,
                     edgeV ? 1.0 : 0.0,
                     code * (1.0 / 3.0),
                     1.0);
}
