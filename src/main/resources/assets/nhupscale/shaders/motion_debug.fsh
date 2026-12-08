#version 330 core

// Phase 3 debug view: red = horizontal motion, green = vertical motion, blue tint = hand.
// Standing still must be black; turning gives a smooth gradient; the hand stays (dark) blue.

uniform sampler2D uMotion;
uniform vec2 uOutputSize;
uniform vec2 uRenderSize;
uniform float uGain; // brightness per render pixel of motion

out vec4 fragColor;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy / uOutputSize * uRenderSize);
    p = clamp(p, ivec2(0), ivec2(uRenderSize) - 1);
    vec4 m = texelFetch(uMotion, p, 0);
    vec3 c = vec3(abs(m.r), abs(m.g), 0.0) * uGain;
    c.b = m.b * 0.35;
    fragColor = vec4(min(c, vec3(1.0)), 1.0);
}
