#version 150

// SMAA 1x blend-weight calculation.
//
// Java-facing contract:
//   sampler InputSampler - edge texture from smaa_edge
//   InputSize            - edge texture size in pixels
//   OutputSize           - destination size in pixels (same as InputSize in
//                          the normal full-resolution chain)
//   Params               - reserved for the Java side
//
// For every detected edge this pass searches along the edge (bounded to 8
// texels per side) to find both line ends. The distance from the centre to
// the ends gives a triangular coverage weight, which is the same shape the
// area look-up table of reference SMAA produces (without requiring a LUT).
// A bounded 3x3 neighbourhood and a short diagonal probe (4 texels) separate
// 45-degree lines from plain corners.
//
// Output (RGBA8):
//   R = 0.5 + 0.5 * horizontal blend weight   (+ = east,  - = west)
//   G = 0.5 + 0.5 * vertical blend weight     (+ = north, - = south)
//   B = total coverage, remapped to 0..1
//   A = unused (left at 1.0; render targets commonly mask alpha writes)
//
// 0.5 is the neutral value. Storing signed weights this way keeps the data in
// RGB and survives an alpha-masked colour write mask.

uniform sampler2D InputSampler;
uniform vec2 InputSize;
uniform vec2 OutputSize;
uniform vec4 Params;

in vec2 texCoord;
out vec4 fragColor;

const int MAX_SEARCH_STEPS = 8;
const int MAX_DIAG_SEARCH_STEPS = 4;

bool hasHorizontalEdge(vec2 uv) {
    return texture(InputSampler, uv).r > 0.5;
}

bool hasVerticalEdge(vec2 uv) {
    return texture(InputSampler, uv).g > 0.5;
}

// Returns true when the end of the run was found within MAX_SEARCH_STEPS.
// "distance" is the number of consecutive edge texels between the centre and
// that end (0 when the immediate neighbour is already outside the run).
bool searchHorizontal(vec2 uv, vec2 texel, float direction, out float distance) {
    distance = 0.0;
    for (int i = 1; i <= MAX_SEARCH_STEPS; ++i) {
        vec2 p = uv + vec2(direction * texel.x * float(i), 0.0);
        if (!hasHorizontalEdge(p)) {
            return true;
        }
        distance = float(i);
    }
    return false;
}

bool searchVertical(vec2 uv, vec2 texel, float direction, out float distance) {
    distance = 0.0;
    for (int i = 1; i <= MAX_SEARCH_STEPS; ++i) {
        vec2 p = uv + vec2(0.0, direction * texel.y * float(i));
        if (!hasVerticalEdge(p)) {
            return true;
        }
        distance = float(i);
    }
    return false;
}

// Length of a diagonal chain of active edge texels. Used only to distinguish
// a diagonal line from an L-shaped corner, so a short probe is sufficient.
float diagonalLength(vec2 uv, vec2 texel, vec2 direction) {
    float result = 0.0;
    for (int i = 1; i <= MAX_DIAG_SEARCH_STEPS; ++i) {
        vec2 p = uv + direction * texel * float(i);
        vec2 e = texture(InputSampler, p).rg;
        if (e.r < 0.5 && e.g < 0.5) {
            break;
        }
        result = float(i);
    }
    return result;
}

void main() {
    vec2 uv = texCoord;
    vec2 texel = 1.0 / max(InputSize, vec2(1.0));

    vec4 centerEdge = texture(InputSampler, uv);
    float edgeH = centerEdge.r;
    float edgeV = centerEdge.g;

    if (edgeH < 0.5 && edgeV < 0.5) {
        fragColor = vec4(0.5, 0.5, 0.0, 1.0);
        return;
    }

    // 3x3 edge neighbourhood. It is used to tell a diagonal line (where the
    // neighbouring diagonal texels are themselves edge texels) from an
    // isolated corner, before spending fetches on the diagonal probe.
    vec4 eN  = texture(InputSampler, uv + vec2(0.0, -texel.y));
    vec4 eS  = texture(InputSampler, uv + vec2(0.0,  texel.y));
    vec4 eW  = texture(InputSampler, uv + vec2(-texel.x, 0.0));
    vec4 eE  = texture(InputSampler, uv + vec2( texel.x, 0.0));
    vec4 eNW = texture(InputSampler, uv + vec2(-texel.x, -texel.y));
    vec4 eNE = texture(InputSampler, uv + vec2( texel.x, -texel.y));
    vec4 eSW = texture(InputSampler, uv + vec2(-texel.x,  texel.y));
    vec4 eSE = texture(InputSampler, uv + vec2( texel.x,  texel.y));

    float localH = centerEdge.r + eN.r + eS.r + eW.r + eE.r
                 + eNW.r + eNE.r + eSW.r + eSE.r;
    float localV = centerEdge.g + eN.g + eS.g + eW.g + eE.g
                 + eNW.g + eNE.g + eSW.g + eSE.g;

    // Unpack sideH / sideV from the blue channel (values 0, 1/3, 2/3, 1).
    float code = floor(clamp(centerEdge.b, 0.0, 1.0) * 3.0 + 0.5);
    float sideH = mod(code, 2.0);
    float sideV = floor(code * 0.5);

    float weightX = 0.0;
    float weightY = 0.0;

    if (edgeH > 0.5) {
        float leftDistance;
        float rightDistance;
        bool leftEnd = searchHorizontal(uv, texel, -1.0, leftDistance);
        bool rightEnd = searchHorizontal(uv, texel, 1.0, rightDistance);

        // Both ends are required. A run that reaches the search limit is a
        // long, essentially axis-aligned edge; leaving it untouched avoids
        // blurring straight pixel-grid boundaries.
        if (leftEnd && rightEnd) {
            float span = leftDistance + rightDistance + 1.0;
            float coverage = 0.5 * (1.0 - abs(leftDistance - rightDistance) / span);
            weightY = sideH > 0.5 ? coverage : -coverage;
        }
    }

    if (edgeV > 0.5) {
        float upDistance;
        float downDistance;
        bool upEnd = searchVertical(uv, texel, -1.0, upDistance);
        bool downEnd = searchVertical(uv, texel, 1.0, downDistance);

        if (upEnd && downEnd) {
            float span = upDistance + downDistance + 1.0;
            float coverage = 0.5 * (1.0 - abs(upDistance - downDistance) / span);
            weightX = sideV > 0.5 ? coverage : -coverage;
        }
    }

    if (edgeH > 0.5 && edgeV > 0.5) {
        // A diagonal needs support on both axes in the 3x3 neighbourhood.
        bool diagonalCandidate = localH > 1.5 && localV > 1.5;
        float diagonal = 0.0;
        if (diagonalCandidate) {
            diagonal = max(max(diagonalLength(uv, texel, vec2(-1.0, -1.0)),
                               diagonalLength(uv, texel, vec2( 1.0, -1.0))),
                           max(diagonalLength(uv, texel, vec2(-1.0,  1.0)),
                               diagonalLength(uv, texel, vec2( 1.0,  1.0))));
        }

        if (diagonal >= 2.0) {
            // A diagonal line crosses both axes. Halving the two axis weights
            // keeps the total coverage at or below 0.5, so the neighbourhood
            // pass mixes with two neighbours without over-blurring.
            weightX *= 0.5;
            weightY *= 0.5;
        } else {
            // Corner: only blend along the axis that has more local support.
            if (localH > localV) {
                weightX = 0.0;
            } else if (localV > localH) {
                weightY = 0.0;
            } else if (abs(weightX) > abs(weightY)) {
                weightY = 0.0;
            } else {
                weightX = 0.0;
            }
        }
    }

    float total = abs(weightX) + abs(weightY);
    float coverage = clamp(total * 2.0, 0.0, 1.0);

    fragColor = vec4(0.5 + 0.5 * weightX,
                     0.5 + 0.5 * weightY,
                     coverage,
                     1.0);
}
