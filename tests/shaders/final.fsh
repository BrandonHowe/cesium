#version 120
uniform sampler2D colortex0;
varying vec2 uv;
void main() {
    // Swap red and blue so that missing the shader is visible in the sky.
    gl_FragColor = texture2D(colortex0, uv).bgra;
}
