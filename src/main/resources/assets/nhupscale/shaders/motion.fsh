#version 330 core

// Phase 3: per-pixel motion vectors from depth + camera matrices (after Amplio's motion.fsh, MIT).
// Output (render resolution, RGBA16F):
//   rg = render pixels from THIS pixel to where the same surface was LAST frame (no jitter),
//   b  = 1 for the first-person hand (it moves with the camera, so its motion is 0),
//        0.25 for Distant Horizons LOD terrain (self-test marker), 0 otherwise,
//   a  = 1 for sky (infinitely far: only camera rotation moves it), otherwise half the DLSS depth.
// Distant Horizons draws its LODs into its own depth texture with its own near/far planes; where the
// world depth is empty (sky) and the LOD depth is not, the LOD surface is used instead.

uniform sampler2D uDepth;
uniform mat4 uInvJitteredProj; // inverse of the projection the frame was really drawn with
uniform mat4 uInvModelView;    // camera rotation/bobbing -> camera-relative world
uniform mat4 uViewProj;        // this frame, no jitter
uniform mat4 uPrevViewProj;    // last frame, no jitter
uniform vec3 uCameraDelta;     // camera position now minus last frame (blocks)
uniform vec2 uRenderSize;
uniform float uHandDistance;   // anything closer than this (blocks) is the hand
uniform int uHandOnly;         // 1 = second pass after the vanilla hand: mark drawn pixels as hand, keep the rest

uniform int uDhOn;                // 1 = Distant Horizons drew LODs this frame
uniform sampler2D uDhDepth;       // DH's depth texture
uniform mat4 uInvDhJitteredProj;  // inverse of DH's projection as it was drawn
uniform int uDhReverseZ;          // DH cleared to 0 and draws near = 1
uniform vec2 uDhNearFar;          // near plane of the matrix that drew the LODs, DH far plane
uniform int uCombinedOn;          // 1 = DH installed: DLSS depth always uses the combined projection (stable encoding)

layout(location = 0) out vec4 outMotion;
layout(location = 1) out vec4 outDepth; // depth for DLSS (the scene depth is cleared before the hand)

// DLSS depth with DH installed: an infinite-far projection with near 0.2 (depth = 1 - 0.2 / distance). Fixed
// for the whole session, so neither DH's render distance nor DH support turning off changes the encoding.
float combinedDepth(vec3 view) {
    float zv = min(view.z, -1e-4);
    return clamp(1.0 - 0.2 / -zv, 0.0, 1.0);
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float z = texelFetch(uDepth, pixel, 0).r;
    vec2 ndc = gl_FragCoord.xy / uRenderSize * 2.0 - 1.0;
    vec4 view = uInvJitteredProj * vec4(ndc, z * 2.0 - 1.0, 1.0);
    view /= view.w;
    bool sky = z >= 1.0;
    outDepth = vec4(uCombinedOn == 1 && !sky ? combinedDepth(view.xyz) : z);

    if (uHandOnly == 1) {
        // Depth was cleared before the vanilla hand was drawn, so anything with depth now is the hand.
        if (z < 1.0) {
            outMotion = vec4(0.0, 0.0, 1.0, 0.0);
        } else discard;
        return;
    }

    bool lod = false;
    if (sky && uDhOn == 1) {
        // DH draws with the current viewport (render size, from the origin): its texture maps 1:1 when it is
        // at least that big (it may be bigger, e.g. created at another render scale); otherwise scale.
        ivec2 dsize = textureSize(uDhDepth, 0);
        ivec2 rsize = ivec2(uRenderSize);
        ivec2 dp = (dsize.x >= rsize.x && dsize.y >= rsize.y) ? pixel
            : ivec2(gl_FragCoord.xy / uRenderSize * vec2(dsize));
        float d = texelFetch(uDhDepth, clamp(dp, ivec2(0), dsize - 1), 0).r;
        bool drawn = uDhReverseZ == 1 ? d > 0.0 : d < 1.0;
        if (drawn) {
            vec4 v = uInvDhJitteredProj * vec4(ndc, d * 2.0 - 1.0, 1.0);
            v /= v.w;
            float dist = -v.z;
            if (dist > uDhNearFar.x * 0.5 && dist < uDhNearFar.y * 1.5) {
                view = v;
                sky = false;
                lod = true;
                outDepth = vec4(combinedDepth(view.xyz));
            }
        }
    }

    if (!sky && !lod && length(view.xyz) < uHandDistance) {
        outMotion = vec4(0.0, 0.0, 1.0, 0.0);
        return;
    }

    vec4 current;
    vec4 previous;
    if (sky) {
        vec4 dir = uInvModelView * vec4(normalize(view.xyz), 0.0);
        current = uViewProj * dir;
        previous = uPrevViewProj * dir;
    } else {
        // x/y of the world projection and DH's are the same; only the depth terms differ.
        vec4 world = uInvModelView * vec4(view.xyz, 1.0);
        current = uViewProj * world;
        previous = uPrevViewProj * vec4(world.xyz + uCameraDelta, 1.0);
    }
    vec2 motion = (previous.xy / previous.w - current.xy / current.w) * 0.5 * uRenderSize;
    outMotion = vec4(motion, lod ? 0.25 : 0.0, sky ? 1.0 : 0.5 * min(outDepth.r, 0.999));
}
