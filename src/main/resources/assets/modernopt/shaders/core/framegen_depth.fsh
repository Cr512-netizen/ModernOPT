#version 150

// Copies the scene depth buffer into a filterable colour target. The frame
// generator needs the previous frame's depth for disocclusion rejection and
// the main depth texture cannot be sampled after the hand/HUD passes clear it.

uniform sampler2D InputSampler;

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float depth = texture(InputSampler, texCoord).r;
    fragColor = vec4(depth, 0.0, 0.0, 1.0);
}
