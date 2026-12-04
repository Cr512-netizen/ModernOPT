#version 150

// SMAA 1x neighbourhood blending.
//
// Java-facing contract:
//   sampler InputSampler - colour texture
//   sampler BlendSampler - blend weights from smaa_blend
//   InputSize           - colour texture size in pixels
//   OutputSize          - destination size in pixels (same as InputSize in
//                         the normal full-resolution chain)
//   Params              - reserved for the Java side
//
// Reads the signed axis weights written by smaa_blend and mixes the centre
// with at most two orthogonal neighbours (one per axis). The total blend is
// capped at 0.5 so a detected edge can never wash out more than half of the
// original pixel. Output alpha is 1.0; the caller's colour mask may drop it.

uniform sampler2D InputSampler;
uniform sampler2D BlendSampler;
uniform vec2 InputSize;
uniform vec2 OutputSize;
uniform vec4 Params;

in vec2 texCoord;
out vec4 fragColor;

void main() {
    vec2 uv = texCoord;
    vec2 texel = 1.0 / max(InputSize, vec2(1.0));

    vec3 center = texture(InputSampler, uv).rgb;

    // Decode the signed axis weights. 0.5 is neutral.
    vec2 encoded = texture(BlendSampler, uv).rg;
    float weightX = (encoded.r - 0.5) * 2.0;
    float weightY = (encoded.g - 0.5) * 2.0;

    // RGBA8 stores 128/255 for the neutral value, so discard the quantisation
    // residue. Anything below this threshold would produce invisible work.
    if (abs(weightX) < 0.01) {
        weightX = 0.0;
    }
    if (abs(weightY) < 0.01) {
        weightY = 0.0;
    }

    float xAmount = abs(weightX);
    float yAmount = abs(weightY);
    float total = xAmount + yAmount;

    if (total > 0.35) {
        float scale = 0.35 / total;
        xAmount *= scale;
        yAmount *= scale;
        total = 0.35;
    }

    vec3 result = center * (1.0 - total);

    if (xAmount > 0.0) {
        vec2 offset = vec2(sign(weightX) * texel.x, 0.0);
        result += xAmount * texture(InputSampler, uv + offset).rgb;
    }
    if (yAmount > 0.0) {
        vec2 offset = vec2(0.0, sign(weightY) * texel.y);
        result += yAmount * texture(InputSampler, uv + offset).rgb;
    }

    fragColor = vec4(result, 1.0);
}
