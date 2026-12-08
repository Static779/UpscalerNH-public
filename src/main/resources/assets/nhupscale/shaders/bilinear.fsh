#version 330 core

// Plain bilinear stretch of the small world image to full size. Only here so you can
// compare it against FSR1 with the "Switch upscaler" key.

uniform sampler2D uSource;
// input size / output size
uniform vec2 uScale;
// Input size minus one, for edge clamping.
uniform ivec2 uInputMax;

out vec4 fragColor;

vec3 tap(ivec2 p) {
    return texelFetch(uSource, clamp(p, ivec2(0), uInputMax), 0).rgb;
}

void main() {
    // Pixel-center mapping from output pixel to input texel space.
    vec2 src = gl_FragCoord.xy * uScale - 0.5;
    vec2 f = fract(src);
    ivec2 i = ivec2(floor(src));
    vec3 a = mix(tap(i), tap(i + ivec2(1, 0)), f.x);
    vec3 b = mix(tap(i + ivec2(0, 1)), tap(i + ivec2(1, 1)), f.x);
    fragColor = vec4(mix(a, b, f.y), 1.0);
}
