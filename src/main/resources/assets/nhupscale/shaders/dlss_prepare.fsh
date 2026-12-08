#version 330 core

// Phase 4: copies the frame's DLSS inputs into the images shared with Vulkan (render resolution).
//   location 0 -> COLOR  (RGBA8): the finished, tonemapped world image (LDR, 0..1)
//   location 1 -> DEPTH  (R32F):  window depth captured before the hand's depth clear
//   location 2 -> MOTION (RG16F): render pixels to where each surface was last frame, no jitter

uniform sampler2D uColor;
uniform sampler2D uDepth;
uniform sampler2D uMotion;

layout(location = 0) out vec4 outColor;
layout(location = 1) out vec4 outDepth;
layout(location = 2) out vec4 outMotion;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    outColor = vec4(texelFetch(uColor, p, 0).rgb, 1.0);
    outDepth = vec4(texelFetch(uDepth, p, 0).r);
    outMotion = vec4(texelFetch(uMotion, p, 0).rg, 0.0, 0.0);
}
