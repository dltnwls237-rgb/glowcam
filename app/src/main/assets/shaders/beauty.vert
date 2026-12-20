#version 300 es
in vec2 aPos;
in vec2 aUv;
uniform vec2 uScale;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos * uScale, 0.0, 1.0);
}
