#version 330 core

// Fullscreen pass with no vertex buffer: three vertices from gl_VertexID make one triangle
// that covers the whole screen. Needs only an empty VAO bound.
void main() {
    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
