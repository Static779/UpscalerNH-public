#version 330 core

// DH depth prefill (perf.dhDepthPrefill). Runs on Distant Horizons' LOD framebuffer (colour writes masked off,
// depth test ALWAYS) with the world's own depth texture bound: every pixel already covered by real (vanilla) opaque
// terrain gets uValue written into the LOD depth buffer, every other pixel is left alone.
//   before the opaque LOD pass: uValue = 0.0 -> LOD fragments hidden behind real terrain fail the depth test early and
//                               are never shaded (they were overwritten by the real terrain anyway);
//   after it:                   uValue = 1.0 -> those pixels read "no LOD" again (DH depth is in FORWARD_Z with a
//                               shader pack), so the pack's min(world, LOD) distance math sees the same values as before.

uniform sampler2D uDepth;
uniform float uValue;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(uDepth, 0);
    if (p.x >= size.x || p.y >= size.y) discard;
    if (texelFetch(uDepth, p, 0).r >= 1.0) discard;
    gl_FragDepth = uValue;
}
